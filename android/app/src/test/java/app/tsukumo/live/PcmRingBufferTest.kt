package app.tsukumo.live

import app.tsukumo.live.anillo.PcmRingBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

class PcmRingBufferTest {
    @Test
    fun `thirty seconds of 16 kHz pcm16 is 960000 bytes`() {
        assertEquals(960_000, PcmRingBuffer.capacityFor(PcmRingBuffer.CAPTURE_SECONDS))
    }

    @Test
    fun `the handover ring holds thirty seconds plus headroom`() {
        assertTrue(
            "el anillo del traspaso debe guardar al menos 30 s",
            PcmRingBuffer.LIVE_BUFFER_SECONDS >= PcmRingBuffer.CAPTURE_SECONDS,
        )
        assertTrue(
            "debe quedar margen para que el escritor no adelante a la orden guardada",
            PcmRingBuffer.LIVE_BUFFER_SECONDS > PcmRingBuffer.CAPTURE_SECONDS,
        )
    }

    @Test
    fun `bytes shorter than the ring stay in order`() {
        val ring = PcmRingBuffer(8)
        ring.append(byteArrayOf(1, 2, 3, 4), 0, 4)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), ring.copyPcm())
        assertEquals(4, ring.size)
    }

    @Test
    fun `the ring keeps only the newest bytes across the wrap`() {
        val ring = PcmRingBuffer(6)
        ring.append(byteArrayOf(0, 1, 2, 3), 0, 4)
        ring.append(byteArrayOf(4, 5, 6, 7), 0, 4)
        assertArrayEquals(byteArrayOf(2, 3, 4, 5, 6, 7), ring.copyPcm())
    }

    @Test
    fun `one append larger than the ring keeps the tail`() {
        val ring = PcmRingBuffer(4)
        ring.append(byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9), 0, 10)
        assertArrayEquals(byteArrayOf(6, 7, 8, 9), ring.copyPcm())
    }

    @Test
    fun `wav is 16 kHz mono 16-bit and round trips the pcm`() {
        val ring = PcmRingBuffer(16)
        val pcm = ByteArray(8)
        val samples = intArrayOf(0, -1, 32767, -32768)
        for ((index, sample) in samples.withIndex()) {
            pcm[index * 2] = (sample and 0xFF).toByte()
            pcm[index * 2 + 1] = ((sample shr 8) and 0xFF).toByte()
        }
        ring.append(pcm, 0, pcm.size)
        val wav = ByteArrayOutputStream()
        ring.writeWav(wav)
        val bytes = wav.toByteArray()
        assertEquals(44 + pcm.size, bytes.size)
        val header = ByteBuffer.wrap(bytes, 0, 44).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", bytes.decodeToString(0, 4))
        assertEquals(36 + pcm.size, header.getInt(4))
        assertEquals("WAVE", bytes.decodeToString(8, 12))
        assertEquals("fmt ", bytes.decodeToString(12, 16))
        assertEquals(16, header.getInt(16))
        assertEquals(1, header.getShort(20).toInt())
        assertEquals(1, header.getShort(22).toInt())
        assertEquals(16000, header.getInt(24))
        assertEquals(32000, header.getInt(28))
        assertEquals(2, header.getShort(32).toInt())
        assertEquals(16, header.getShort(34).toInt())
        assertEquals("data", bytes.decodeToString(36, 40))
        assertEquals(pcm.size, header.getInt(40))
        assertArrayEquals(pcm, bytes.copyOfRange(44, bytes.size))
    }

    @Test
    fun `an empty ring still writes a valid header`() {
        val wav = ByteArrayOutputStream()
        PcmRingBuffer(8).writeWav(wav)
        val bytes = wav.toByteArray()
        assertEquals(44, bytes.size)
        val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36, header.getInt(4))
        assertEquals(0, header.getInt(40))
    }

    @Test
    fun `wrapped audio is written oldest first`() {
        val ring = PcmRingBuffer(4)
        ring.append(byteArrayOf(9, 8, 7, 6, 5, 4), 0, 6)
        val wav = ByteArrayOutputStream()
        ring.writeWav(wav)
        assertArrayEquals(byteArrayOf(7, 6, 5, 4), wav.toByteArray().copyOfRange(44, 48))
    }

    @Test
    fun `a short odd append drops the trailing byte`() {
        val ring = PcmRingBuffer(8)
        ring.append(byteArrayOf(1, 2, 3), 0, 3)
        assertArrayEquals(byteArrayOf(1, 2), ring.copyPcm())
    }

    @Test
    fun `an odd wrap drops the orphaned high byte and the incomplete low byte`() {
        val ring = PcmRingBuffer(4)
        ring.append(byteArrayOf(1, 2, 3, 4, 5), 0, 5)
        assertArrayEquals(byteArrayOf(3, 4), ring.copyPcm())
    }

    @Test
    fun `three bytes then two stay aligned after the ring fills`() {
        val ring = PcmRingBuffer(4)
        ring.append(byteArrayOf(1, 2, 3), 0, 3)
        assertArrayEquals(byteArrayOf(1, 2), ring.copyPcm())
        ring.append(byteArrayOf(4, 5), 0, 2)
        assertArrayEquals(byteArrayOf(3, 4), ring.copyPcm())
    }

    @Test
    fun `an odd wrap that crosses the seam keeps the later aligned samples`() {
        val ring = PcmRingBuffer(6)
        ring.append(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9), 0, 9)
        assertArrayEquals(byteArrayOf(5, 6, 7, 8), ring.copyPcm())
        val wav = ByteArrayOutputStream()
        ring.writeWav(wav)
        assertArrayEquals(byteArrayOf(5, 6, 7, 8), wav.toByteArray().copyOfRange(44, 48))
    }

    @Test
    fun `a two byte ring with an odd wrap keeps no complete sample`() {
        val ring = PcmRingBuffer(2)
        ring.append(byteArrayOf(1, 2, 3), 0, 3)
        assertArrayEquals(byteArrayOf(), ring.copyPcm())
    }

    @Test
    fun `append and writeWav can run together`() {
        val ring = PcmRingBuffer(32)
        val failure = AtomicReference<Throwable>()
        val start = CountDownLatch(1)
        val writer = Thread {
            try {
                start.await()
                repeat(100) {
                    val wav = ByteArrayOutputStream()
                    ring.writeWav(wav)
                    val bytes = wav.toByteArray()
                    if (bytes.size < 44 || (bytes.size - 44) % 2 != 0) {
                        throw AssertionError("wav size ${bytes.size}")
                    }
                    val declared = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(40)
                    if (declared != bytes.size - 44) {
                        throw AssertionError("declared $declared vs ${bytes.size - 44}")
                    }
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }
        writer.start()
        start.countDown()
        val chunk = byteArrayOf(1, 2, 3, 4, 5)
        repeat(100) { ring.append(chunk, 0, chunk.size) }
        writer.join(5_000)
        assertFalse(writer.isAlive)
        failure.get()?.let { throw it }
        assertEquals(0, ring.copyPcm().size % 2)
    }

    @Test
    fun `copyTailPcm returns only the newest aligned bytes`() {
        val ring = PcmRingBuffer(8)
        ring.append(byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9), 0, 10)
        assertArrayEquals(byteArrayOf(6, 7, 8, 9), ring.copyTailPcm(4))
    }

    @Test
    fun `copyTailPcm never exceeds what is stored`() {
        val ring = PcmRingBuffer(8)
        ring.append(byteArrayOf(1, 2, 3, 4), 0, 4)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), ring.copyTailPcm(8))
        assertEquals(0, ring.copyTailPcm(0).size)
    }

    @Test
    fun `copyTailPcm into a reusable buffer returns the copied length without moving cursors`() {
        val ring = PcmRingBuffer(8)
        ring.append(byteArrayOf(1, 2, 3, 4, 5, 6), 0, 6)
        val cursor = ring.openDrainCursor()
        val dest = ByteArray(8)
        assertEquals(6, ring.copyTailPcm(8, dest))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 0, 0), dest)
        assertEquals(6, cursor.bufferedBytes())
        assertEquals(0, ring.copyTailPcm(0, dest))
    }

    @Test
    fun `drain cursor reads oldest bytes then new appends`() {
        val ring = PcmRingBuffer(8)
        ring.append(byteArrayOf(1, 2, 3, 4), 0, 4)
        val cursor = ring.openDrainCursor()
        val dest = ByteArray(4)
        assertTrue(cursor.poll(dest))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), dest)
        ring.append(byteArrayOf(5, 6), 0, 2)
        val tail = ByteArray(2)
        assertTrue(cursor.poll(tail))
        assertArrayEquals(byteArrayOf(5, 6), tail)
        assertFalse(cursor.poll(tail))
    }

    @Test
    fun `drain cursor reports bytes overwritten before they are read`() {
        val ring = PcmRingBuffer(4)
        val cursor = ring.openDrainCursor()
        ring.append(byteArrayOf(1, 2, 3, 4), 0, 4)
        ring.append(byteArrayOf(5, 6, 7, 8), 0, 4)
        assertEquals(4L, cursor.overrunBytes())
        val dest = ByteArray(4)
        assertTrue(cursor.poll(dest))
        assertArrayEquals(byteArrayOf(5, 6, 7, 8), dest)
    }

    @Test
    fun `dropOldest discards whole samples from the cursor`() {
        val ring = PcmRingBuffer(8)
        ring.append(byteArrayOf(1, 2, 3, 4, 5, 6), 0, 6)
        val cursor = ring.openDrainCursor()
        assertEquals(2, cursor.dropOldest(3))
        val dest = ByteArray(4)
        assertTrue(cursor.poll(dest))
        assertArrayEquals(byteArrayOf(3, 4, 5, 6), dest)
    }

    @Test
    fun `openDrainCursorFromTail starts at preRoll and receives later appends`() {
        val ring = PcmRingBuffer(16)
        ring.append(byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9), 0, 10)
        // Solo quiere los ultimos 4 bytes (2 muestras) antes del disparo.
        val cursor = ring.openDrainCursorFromTail(4)
        assertEquals(4, cursor.bufferedBytes())
        // Simula habla nueva llegando mientras WebRTC negocia.
        ring.append(byteArrayOf(10, 11, 12, 13), 0, 4)
        assertEquals(8, cursor.bufferedBytes())
        val out = ByteArray(8)
        assertTrue(cursor.poll(out))
        assertArrayEquals(byteArrayOf(6, 7, 8, 9, 10, 11, 12, 13), out)
    }

    @Test
    fun `openDrainCursorFromTail clamps to stored bytes and rounds odd preRoll down`() {
        val ring = PcmRingBuffer(16)
        ring.append(byteArrayOf(1, 2, 3, 4), 0, 4)
        val clamped = ring.openDrainCursorFromTail(10)
        assertEquals(4, clamped.bufferedBytes())

        val odd = ring.openDrainCursorFromTail(3)
        assertEquals(2, odd.bufferedBytes())
        val dest = ByteArray(2)
        assertTrue(odd.poll(dest))
        assertArrayEquals(byteArrayOf(3, 4), dest)
    }

    @Test
    fun `the full pre roll never reads before the ring start`() {
        val ring = PcmRingBuffer(PcmRingBuffer.capacityFor(PcmRingBuffer.LIVE_BUFFER_SECONDS))
        val stored = ByteArray(PcmRingBuffer.WAKE_PRE_ROLL_BYTES / 4) { 0x5a }
        ring.append(stored, 0, stored.size)
        val cursor = ring.openDrainCursorFromTail(PcmRingBuffer.WAKE_PRE_ROLL_BYTES)
        assertEquals(stored.size, cursor.bufferedBytes())
        val out = ByteArray(stored.size)
        assertTrue(cursor.poll(out))
        assertArrayEquals(stored, out)
    }

    @Test
    fun `openDrainCursorFromTail works across wrap`() {
        val ring = PcmRingBuffer(8)
        ring.append(byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11), 0, 12)
        val cursor = ring.openDrainCursorFromTail(4)
        val dest = ByteArray(4)
        assertTrue(cursor.poll(dest))
        assertArrayEquals(byteArrayOf(8, 9, 10, 11), dest)
    }

    @Test
    fun `the wake cursor is never lapped when the wait exceeds the ring`() {
        val frame = 320
        val capacity = PcmRingBuffer.capacityFor(PcmRingBuffer.LIVE_BUFFER_SECONDS)
        val ring = PcmRingBuffer(capacity)
        // El anillo queda lleno, como en escucha continua, antes de la palabra clave.
        ring.append(ByteArray(capacity) { 0x11 }, 0, capacity)

        val cursor = ring.openDrainCursorFromTail(PcmRingBuffer.WAKE_PRE_ROLL_BYTES)

        // La orden (2 s) llega justo despues de la palabra clave y luego 33 s
        // mas de audio mientras WebRTC conecta (20 s) y llega
        // interaction.connected (15 s mas). Sin proteccion el escritor pisa el
        // principio del cursor, o sea la orden.
        val order = ByteArray(frame * 200) { 0x22 }
        ring.append(order, 0, order.size)
        val later = ByteArray(frame * 3_300) { 0x33 }
        ring.append(later, 0, later.size)

        assertEquals("el cursor no debe pisarse", 0L, cursor.overrunBytes())
        val out = ByteArray(cursor.bufferedBytes())
        assertTrue(cursor.poll(out))
        val start = PcmRingBuffer.WAKE_PRE_ROLL_BYTES
        assertArrayEquals(
            "la orden que sigue a la palabra clave sale completa",
            order,
            out.copyOfRange(start, start + order.size),
        )
        assertTrue("se descarto audio posterior, no el principio", out.size >= start + order.size)
        assertEquals(
            "solo se descarta el audio que ya no cabe",
            (PcmRingBuffer.WAKE_PRE_ROLL_BYTES + order.size + later.size - capacity).toLong(),
            ring.writerDroppedBytes,
        )
    }

    @Test
    fun `releasing the cursor lets the ring overwrite and copy the newest audio`() {
        val ring = PcmRingBuffer(16)
        ring.append(ByteArray(16) { 0x11 }, 0, 16)
        val cursor = ring.openDrainCursorFromTail(0)

        // Con proteccion, lo que no cabe se descarta y copyTailPcm queda congelado.
        ring.append(ByteArray(16) { 0x22 }, 0, 16)
        ring.append(ByteArray(16) { 0x33 }, 0, 16)
        assertEquals(16L, ring.writerDroppedBytes)
        assertArrayEquals(ByteArray(16) { 0x22 }, ring.copyTailPcm(16))

        cursor.releaseProtection()

        // Sin proteccion el anillo vuelve a sobrescribir como antes del PR.
        ring.append(ByteArray(16) { 0x33 }, 0, 16)
        assertArrayEquals(ByteArray(16) { 0x33 }, ring.copyTailPcm(16))
    }

    @Test
    fun `draining frees ring space so audio in the middle is not dropped`() {
        val chunk = 4
        val ring = PcmRingBuffer(40)
        val pre = ByteArray(8) { (it + 1).toByte() }
        ring.append(pre, 0, pre.size)
        val cursor = ring.openDrainCursorFromTail(chunk)

        val output = ByteArrayOutputStream()
        val produced = ByteArrayOutputStream()
        var next = 100
        val first = ByteArray(chunk) { (next++).toByte() }
        ring.append(first, 0, first.size)
        produced.write(first)
        val buf = ByteArray(chunk)
        while (cursor.poll(buf)) output.write(buf)
        repeat(20) {
            val more = ByteArray(chunk) { (next++).toByte() }
            ring.append(more, 0, more.size)
            produced.write(more)
            while (cursor.poll(buf)) output.write(buf)
        }
        while (cursor.poll(buf)) output.write(buf)

        val expected = pre.copyOfRange(pre.size - chunk, pre.size) + produced.toByteArray()
        assertEquals("no se descarta audio con el vaciado al dia", 0L, ring.writerDroppedBytes)
        assertArrayEquals(expected, output.toByteArray())
    }

    @Test
    fun `releasing an old cursor does not unprotect the new one`() {
        val ring = PcmRingBuffer(16)
        ring.append(ByteArray(16) { 0x11 }, 0, 16)
        val old = ring.openDrainCursorFromTail(0)
        val fresh = ring.openDrainCursorFromTail(0)

        old.releaseProtection()

        ring.append(ByteArray(16) { 0x22 }, 0, 16)
        ring.append(ByteArray(8) { 0x33 }, 0, 8)
        assertEquals("el cursor nuevo sigue protegiendo", 8L, ring.writerDroppedBytes)
        assertEquals(0L, fresh.overrunBytes())
    }

    @Test
    fun `validation rejects bad capacities append ranges pre roll and tail sizes`() {
        for (capacity in listOf(0, -2, 3, 1)) {
            assertThrows(IllegalArgumentException::class.java) { PcmRingBuffer(capacity) }
        }
        val ring = PcmRingBuffer(4)
        ring.append(byteArrayOf(1, 2), 0, 0)
        ring.append(byteArrayOf(1, 2), -1, -5)
        assertThrows(IllegalArgumentException::class.java) { ring.append(byteArrayOf(1, 2), -1, 1) }
        assertThrows(IllegalArgumentException::class.java) { ring.append(byteArrayOf(1, 2), 1, 2) }
        assertThrows(IllegalArgumentException::class.java) { ring.openDrainCursorFromTail(-1) }
        assertThrows(IllegalArgumentException::class.java) { ring.copyTailPcm(-1) }
        assertArrayEquals(ByteArray(0), ring.copyTailPcm(0))
        assertArrayEquals(ByteArray(0), ring.copyTailPcm(3))
    }

    @Test
    fun `poll and pollUpTo reject invalid sizes and honor partial reads`() {
        val ring = PcmRingBuffer(8)
        ring.append(byteArrayOf(1, 2, 3, 4, 5), 0, 5)
        val cursor = ring.openDrainCursor()
        assertFalse(cursor.poll(ByteArray(0)))
        assertFalse(cursor.poll(ByteArray(3)))
        assertFalse(cursor.poll(ByteArray(6)))
        assertEquals(0, cursor.pollUpTo(ByteArray(0), 4))
        assertEquals(0, cursor.pollUpTo(ByteArray(4), 0))
        assertEquals(0, cursor.pollUpTo(ByteArray(4), -2))
        assertEquals(0, cursor.pollUpTo(ByteArray(1), 1))
        val oddDest = ByteArray(5)
        assertEquals(4, cursor.pollUpTo(oddDest, 99))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 0), oddDest)
        assertEquals(0, cursor.pollUpTo(ByteArray(4), 4))

        ring.append(byteArrayOf(6, 7, 8, 9), 0, 4)
        val before = ring.openDrainCursor()
        assertEquals(4, ring.copyTailPcm(4).size)
        assertEquals(4, before.pollUpTo(ByteArray(4), 100))
        assertEquals(2, before.pollUpTo(ByteArray(4), 100))
        assertEquals(0, before.pollUpTo(ByteArray(4), 100))
    }

    @Test
    fun `dropOldest ignores non positive and more than available`() {
        val ring = PcmRingBuffer(8)
        ring.append(byteArrayOf(1, 2, 3, 4), 0, 4)
        val cursor = ring.openDrainCursor()
        assertEquals(0, cursor.dropOldest(-2))
        assertEquals(0, cursor.dropOldest(0))
        assertEquals(4, cursor.dropOldest(99))
        assertEquals(0, cursor.bufferedBytes())
        assertEquals(0, cursor.dropOldest(1))
    }

    @Test
    fun `odd full ring cursor starts at the aligned oldest byte and protection truncates writes`() {
        val odd = PcmRingBuffer(4)
        odd.append(byteArrayOf(1, 2, 3, 4, 5), 0, 5)
        val tail = odd.openDrainCursorFromTail(4)
        assertEquals(2, tail.bufferedBytes())
        val out = ByteArray(2)
        assertTrue(tail.poll(out))
        assertArrayEquals(byteArrayOf(3, 4), out)
        assertEquals(0, tail.dropOldest(1))
        tail.releaseProtection()
        tail.releaseProtection()
        odd.append(byteArrayOf(6, 7, 8, 9), 0, 4)
        assertArrayEquals(byteArrayOf(7, 8), odd.copyPcm())

        val protectedRing = PcmRingBuffer(8)
        protectedRing.append(byteArrayOf(1, 2, 3, 4), 0, 4)
        val cursor = protectedRing.openDrainCursorFromTail(4)
        protectedRing.append(byteArrayOf(5, 6, 7, 8, 9, 10, 11, 12), 0, 8)
        assertEquals(4L, protectedRing.writerDroppedBytes)
        assertEquals(8, cursor.bufferedBytes())
        val kept = ByteArray(8)
        assertTrue(cursor.poll(kept))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), kept)
    }

    @Test
    fun `an odd protected truncation drops whole bytes and clamps the writer`() {
        val ring = PcmRingBuffer(6)
        ring.append(byteArrayOf(1, 2, 3), 0, 3)
        val cursor = ring.openDrainCursorFromTail(3)
        ring.append(byteArrayOf(4, 5, 6, 7, 8), 0, 5)
        assertEquals(2L, ring.writerDroppedBytes)
        assertEquals(6, cursor.bufferedBytes())
        val dest = ByteArray(6)
        assertTrue(cursor.poll(dest))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6), dest)
    }

}
