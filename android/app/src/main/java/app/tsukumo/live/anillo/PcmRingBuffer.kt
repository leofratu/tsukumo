package app.tsukumo.live.anillo

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Last N bytes of raw little-endian PCM16. [append] and [writeWav] share one
 * lock so the audio thread can record while a dump copies a stable snapshot.
 * The snapshot array is allocated before that lock is taken.
 *
 * Samples stay paired from the start of the stream. A trailing odd byte is
 * dropped. Once the ring is full, an odd number of appended bytes leaves the
 * oldest byte as a high byte whose low byte was overwritten; that orphan and
 * the newest incomplete low byte are both dropped.
 */
class PcmRingBuffer(capacityBytes: Int) {
    private val data: ByteArray
    private val lock = Any()
    private var writePos = 0
    private var stored = 0
    private var totalAppended = 0L

    /**
     * Cursor que protege su audio no leido: mientras exista, el escritor no
     * puede pasar de `lectura + [capacity]`. Los avances de
     * [DrainCursor.poll], [DrainCursor.pollUpTo] y [DrainCursor.dropOldest]
     * liberan espacio. Abrir otro cursor desde la palabra clave reemplaza la
     * proteccion; [DrainCursor.releaseProtection] la quita solo si sigue siendo
     * el cursor activo.
     */
    private var protectingCursor: DrainCursor? = null
    private var writerDropped = 0L

    val capacity: Int

    val size: Int get() = synchronized(lock) { stored }

    /** Bytes que el escritor descarto en esta sesion por no pisar el cursor activo. */
    val writerDroppedBytes: Long get() = synchronized(lock) { writerDropped }

    init {
        require(capacityBytes > 0 && capacityBytes % 2 == 0) {
            "capacity must be a positive even number of bytes, was $capacityBytes"
        }
        capacity = capacityBytes
        data = ByteArray(capacityBytes)
    }

    fun append(pcm: ByteArray, offset: Int, length: Int) {
        if (length <= 0) return
        require(offset >= 0 && offset <= pcm.size - length) {
            "range [$offset, ${offset + length}) does not fit in ${pcm.size} bytes"
        }
        synchronized(lock) {
            var toWrite = length
            val protector = protectingCursor
            if (protector != null) {
                // El limite es la lectura actual del cursor: lo que el vaciado
                // ya consumio se puede reutilizar sin pisar la orden pendiente.
                val untilLimit = protector.readAbsoluteLocked() + capacity - totalAppended
                if (untilLimit <= 0L) {
                    writerDropped += length
                    return
                }
                if (toWrite > untilLimit) {
                    toWrite = untilLimit.toInt()
                    writerDropped += length - toWrite
                }
            }
            var remaining = toWrite
            var src = offset
            while (remaining > 0) {
                val n = minOf(remaining, capacity - writePos)
                System.arraycopy(pcm, src, data, writePos, n)
                writePos += n
                if (writePos == capacity) writePos = 0
                src += n
                remaining -= n
            }
            val grown = stored.toLong() + toWrite
            stored = if (grown >= capacity) capacity else grown.toInt()
            totalAppended += toWrite
        }
    }

    /**
     * Cursor over the bytes stored now plus anything appended later. The ring
     * itself is not consumed: [copyPcm] still returns the newest window.
     * If the writer laps the cursor, [DrainCursor.overrunBytes] grows and the
     * cursor jumps to the oldest byte still stored.
     */
    fun openDrainCursor(): DrainCursor = synchronized(lock) {
        DrainCursor(oldestValidAbsoluteLocked())
    }

    /**
     * Cursor starting up to [maxPreRollBytes] before the current write head
     * (rounded down to whole samples), plus everything appended afterward.
     * Used at the instant of wake-word detection so the drain starts [WAKE_PRE_ROLL_MS]
     * before the end of the wake word and keeps receiving the user's command
     * while WebRTC connects.
     */
    fun openDrainCursorFromTail(maxPreRollBytes: Int): DrainCursor {
        require(maxPreRollBytes >= 0) { "maxPreRollBytes must not be negative" }
        val preRoll = maxPreRollBytes and 1.inv()
        return synchronized(lock) {
            val oldest = oldestValidAbsoluteLocked()
            val end = oldest + alignedSpan().second
            val start = maxOf(oldest, end - preRoll)
            // Desde la palabra clave el escritor no pasa de lo que este cursor
            // no leyo + capacidad. Un cursor anterior deja de proteger y el
            // contador de descartes arranca de cero para esta sesion.
            val cursor = DrainCursor(start)
            protectingCursor = cursor
            writerDropped = 0L
            cursor
        }
    }

    inner class DrainCursor internal constructor(startAbsolute: Long) {
        private var readAbsolute = startAbsolute
        private var overrun = 0L

        /** Llamar solo con [lock] tomado. */
        internal fun readAbsoluteLocked(): Long = readAbsolute

        /**
         * Quita la proteccion de este cursor si todavia es el activo. Si ya se
         * abrio otro cursor desde la palabra clave no lo desprotege. Es
         * idempotente. Tras liberar, el anillo vuelve a sobrescribir como antes.
         */
        fun releaseProtection() = synchronized(lock) {
            if (protectingCursor === this) protectingCursor = null
        }

        fun bufferedBytes(): Int = synchronized(lock) { bufferedBytesLocked() }

        fun overrunBytes(): Long = synchronized(lock) {
            syncToValidLocked()
            overrun
        }

        /** Drops the oldest [bytes], rounded down to a whole sample. */
        fun dropOldest(bytes: Int): Int = synchronized(lock) {
            val available = bufferedBytesLocked()
            val n = minOf(bytes.coerceAtLeast(0) and 1.inv(), available and 1.inv())
            readAbsolute += n
            n
        }

        /** Copies [dest] exactly, or returns false if fewer bytes are buffered. */
        fun poll(dest: ByteArray): Boolean = synchronized(lock) {
            if (dest.isEmpty() || dest.size % 2 != 0) return false
            if (bufferedBytesLocked() < dest.size) return false
            copyFromAbsoluteLocked(readAbsolute, dest, dest.size)
            readAbsolute += dest.size
            true
        }

        /** Copies up to [maxBytes] whole samples and advances the cursor. */
        fun pollUpTo(dest: ByteArray, maxBytes: Int): Int = synchronized(lock) {
            if (dest.isEmpty() || maxBytes <= 0) return 0
            val want = minOf(maxBytes, dest.size) and 1.inv()
            if (want <= 0) return 0
            val available = bufferedBytesLocked() and 1.inv()
            val n = minOf(want, available)
            if (n <= 0) return 0
            copyFromAbsoluteLocked(readAbsolute, dest, n)
            readAbsolute += n
            n
        }

        private fun bufferedBytesLocked(): Int {
            syncToValidLocked()
            val length = alignedSpan().second
            if (length == 0) return 0
            val end = oldestValidAbsoluteLocked() + length
            return if (readAbsolute >= end) 0 else (end - readAbsolute).toInt()
        }

        private fun syncToValidLocked() {
            val oldest = oldestValidAbsoluteLocked()
            if (readAbsolute < oldest) {
                overrun += oldest - readAbsolute
                readAbsolute = oldest
            }
        }
    }

    /** Oldest aligned sample first. Even length. */
    fun copyPcm(): ByteArray {
        val snapshot = ByteArray(capacity)
        val length = copyAligned(snapshot)
        return if (length == snapshot.size) snapshot else snapshot.copyOf(length)
    }

    /**
     * The newest [maxBytes] of aligned PCM, allocated before the lock so the
     * audio thread never pays for the full ring. Even length, at most
     * [capacity].
     */
    fun copyTailPcm(maxBytes: Int): ByteArray {
        require(maxBytes >= 0) { "maxBytes must not be negative" }
        val wanted = minOf(maxBytes, capacity) and 1.inv()
        val dest = ByteArray(wanted)
        if (wanted == 0) return dest
        val copyLen = copyTailPcm(wanted, dest)
        return if (copyLen == wanted) dest else dest.copyOf(copyLen)
    }

    /**
     * Copies the newest aligned PCM into [dest] without moving any cursor.
     * Returns how many bytes were copied (even, at most [maxBytes] and
     * [dest].size). The destination is allocated by the caller so the audio
     * loop can reuse one buffer across activations.
     */
    fun copyTailPcm(maxBytes: Int, dest: ByteArray): Int {
        require(maxBytes >= 0) { "maxBytes must not be negative" }
        val wanted = minOf(maxBytes, capacity) and 1.inv()
        if (wanted == 0) return 0
        require(dest.size >= wanted) {
            "destination holds ${dest.size} bytes, need $wanted"
        }
        synchronized(lock) {
            val (start, length) = alignedSpan()
            val copyLen = minOf(length, wanted)
            if (copyLen <= 0) return 0
            val from = (start + (length - copyLen)) % capacity
            val first = minOf(copyLen, capacity - from)
            System.arraycopy(data, from, dest, 0, first)
            if (first < copyLen) System.arraycopy(data, 0, dest, first, copyLen - first)
            return copyLen
        }
    }

    /** 16 kHz mono 16-bit PCM WAV. */
    fun writeWav(out: OutputStream) {
        val snapshot = ByteArray(capacity)
        val length = copyAligned(snapshot)
        val header = ByteBuffer.allocate(WAV_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        header.put(RIFF)
        header.putInt(36 + length)
        header.put(WAVE)
        header.put(FMT)
        header.putInt(16)
        header.putShort(1)
        header.putShort(1)
        header.putInt(SAMPLE_RATE)
        header.putInt(SAMPLE_RATE * BYTES_PER_SAMPLE)
        header.putShort(BYTES_PER_SAMPLE.toShort())
        header.putShort(BITS_PER_SAMPLE)
        header.put(DATA)
        header.putInt(length)
        out.write(header.array())
        out.write(snapshot, 0, length)
    }

    /**
     * Copies the oldest aligned PCM into [dest], which must hold [capacity]
     * bytes. [dest] is filled only while the lock is held.
     */
    private fun copyAligned(dest: ByteArray): Int {
        require(dest.size >= capacity)
        synchronized(lock) {
            val (start, length) = alignedSpan()
            if (length == 0) return 0
            if (stored < capacity) {
                System.arraycopy(data, 0, dest, 0, length)
            } else {
                val tail = capacity - start
                val first = minOf(tail, length)
                System.arraycopy(data, start, dest, 0, first)
                if (first < length) System.arraycopy(data, 0, dest, first, length - first)
            }
            return length
        }
    }

    /** Call only while holding [lock]. Absolute index of the oldest aligned byte. */
    private fun oldestValidAbsoluteLocked(): Long {
        val length = alignedSpan().second
        if (length == 0) return totalAppended
        return if (stored < capacity) {
            totalAppended - stored
        } else if ((writePos and 1) != 0) {
            totalAppended - capacity + 1
        } else {
            totalAppended - capacity
        }
    }

    /** Call only while holding [lock]. */
    private fun copyFromAbsoluteLocked(absolute: Long, dest: ByteArray, length: Int) {
        var phys = (absolute % capacity).toInt()
        if (phys < 0) phys += capacity
        var copied = 0
        while (copied < length) {
            val n = minOf(length - copied, capacity - phys)
            System.arraycopy(data, phys, dest, copied, n)
            copied += n
            phys = 0
        }
    }

    /** Call only while holding [lock]. */
    private fun alignedSpan(): Pair<Int, Int> {
        if (stored < capacity) return 0 to (stored and 1.inv())
        return if ((writePos and 1) != 0) {
            (writePos + 1) % capacity to (capacity - 2)
        } else {
            writePos to capacity
        }
    }

    companion object {
        const val SAMPLE_RATE = 16000
        const val BYTES_PER_SAMPLE = 2
        const val CAPTURE_SECONDS = 30
        /**
         * Ring capacity for wake-word handover: 30 s design cap plus 2 s
         * headroom so the writer does not lap the stored command while
         * WebRTC connects and `interaction.connected` arrives.
         */
        const val LIVE_BUFFER_SECONDS = 32

        /** Segundos que guarda el anillo de escucha, y que escribe un volcado. */
        val RING_SECONDS = maxOf(CAPTURE_SECONDS, LIVE_BUFFER_SECONDS)

        /** 1500 ms before the end of the wake word (48000 bytes at 16 kHz PCM16). */
        const val WAKE_PRE_ROLL_MS = 1_500
        const val WAKE_PRE_ROLL_BYTES = (SAMPLE_RATE * BYTES_PER_SAMPLE * WAKE_PRE_ROLL_MS) / 1000
        private const val WAV_HEADER_BYTES = 44
        private const val BITS_PER_SAMPLE: Short = 16

        private val RIFF = byteArrayOf(0x52, 0x49, 0x46, 0x46)
        private val WAVE = byteArrayOf(0x57, 0x41, 0x56, 0x45)
        private val FMT = byteArrayOf(0x66, 0x6D, 0x74, 0x20)
        private val DATA = byteArrayOf(0x64, 0x61, 0x74, 0x61)

        fun capacityFor(seconds: Int): Int = SAMPLE_RATE * BYTES_PER_SAMPLE * seconds
    }
}
