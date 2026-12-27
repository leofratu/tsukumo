package app.tsukumo.live

import android.util.Log
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Debug-only sink for the ambient capture. The audio thread only offers short
 * PCM copies to a bounded queue; a dedicated thread writes one WAV chunk at a
 * time into [dir], using a `.tmp` file and renaming it when the chunk closes.
 *
 * [logger] and [onFinished] are injected so this class can be exercised by JVM
 * tests without the Android [Log] shadow. [onFinished] runs once on the writer
 * thread after the last chunk is closed, so the service can clear its
 * reference to a writer that ended on its own (time limit or error).
 */
class AmbientWriter(
    private val dir: File,
    private val chunkBytes: Int,
    private val totalBytes: Long,
    private val clock: () -> Long = System::currentTimeMillis,
    private val logger: (String) -> Unit = { message -> Log.i(WakeWordService.TAG, message) },
    private val onFinished: (AmbientWriter) -> Unit = {},
    private val openFile: (File) -> RandomAccessFile = { RandomAccessFile(it, "rw") },
) {
    private val queue = ArrayBlockingQueue<Pcm>(QUEUE_DEPTH)
    private val stopReason = AtomicReference<String?>(null)
    @Volatile private var stopped = false
    private var thread: Thread? = null

    /** True once the writer thread has finished closing its last chunk. */
    val isFinished: Boolean get() = stopped

    /** Offers a PCM copy without ever blocking the audio thread. */
    fun offer(pcm: ByteArray, length: Int) {
        if (stopped || length <= 0) return
        val copy = pcm.copyOf(length)
        val start = DebugRecordings.audioStartNanos(length.toLong())
        if (!queue.offer(Pcm(copy, start))) {
            logger("ambient queue full; dropped ${copy.size} bytes")
        }
    }

    fun start(): Boolean {
        if (!dir.isDirectory && !dir.mkdirs()) {
            logger("ambient directory unavailable: $dir")
            return false
        }
        purgeTemps()
        val worker = Thread({ runWriter() }, "ambient")
        thread = worker
        live.add(this)
        worker.start()
        return true
    }

    /** Wakes the writer thread; the chunk in progress is closed properly. */
    fun stop(reason: String) {
        if (stopped) return
        stopped = true
        stopReason.compareAndSet(null, reason)
        // Never exit before the sentinel is enqueued; otherwise a writer that
        // drains the queue and blocks in take() would wait forever.
        while (!queue.offer(SENTINEL)) {
            queue.poll()
        }
    }

    fun join(timeoutMillis: Long) {
        val worker = thread ?: return
        if (worker !== Thread.currentThread()) worker.join(timeoutMillis)
    }

    private fun runWriter() {
        val rotator = AmbientRotator(chunkBytes.toLong(), totalBytes)
        var chunkIndex = 0
        var open: OpenChunk? = null
        var endReason = "limit"
        var failed = false
        try {
            while (true) {
                val pcm = queue.take()
                val data = pcm.data
                if (data.isEmpty()) {
                    endReason = stopReason.get() ?: "stop"
                    break
                }
                val allowed = minOf(data.size.toLong(), rotator.remainingTotal).toInt()
                if (allowed <= 0) {
                    endReason = "limit"
                    break
                }
                val chunk = open ?: openChunk(chunkIndex, pcm.startNanos).also { open = it }
                chunk.write(data, allowed)
                when (rotator.accept(allowed)) {
                    AmbientRotator.Rotation.NONE -> {}
                    AmbientRotator.Rotation.ROTATE -> {
                        closeChunk(chunk)
                        open = null
                        chunkIndex++
                        pruneAmbient()
                    }
                    AmbientRotator.Rotation.STOP -> {
                        closeChunk(chunk)
                        open = null
                        endReason = "limit"
                        break
                    }
                }
            }
        } catch (e: Throwable) {
            failed = true
            endReason = "error: ${e.message}"
            logger("ambient capture failed: ${e.message}")
        } finally {
            val chunk = open
            if (chunk != null) {
                if (!failed && chunk.dataBytes > 0) {
                    // A normal stop for any reason keeps the audio captured so
                    // far; only a real write error discards the chunk.
                    runCatching { closeChunk(chunk) }
                        .onFailure { chunk.temp.delete() }
                } else {
                    runCatching { chunk.raf.close() }
                    chunk.temp.delete()
                }
            }
            runCatching { pruneAmbient() }
            stopped = true
            queue.clear()
            live.remove(this)
            runCatching { onFinished(this) }
            logger("ambient capture stopped: $endReason")
        }
    }

    private inner class OpenChunk(
        val file: File,
        val temp: File,
        val raf: RandomAccessFile,
        /** Cuándo empezó su primer audio, no cuándo se abrió el archivo. */
        val audioStartNanos: Long,
    ) {
        var dataBytes = 0

        fun write(data: ByteArray, length: Int) {
            raf.write(data, 0, length)
            dataBytes += length
        }

        fun close() {
            try {
                raf.seek(0)
                raf.write(WavWriter.header(dataBytes))
                raf.close()
                if (!temp.renameTo(file)) {
                    throw IOException("could not rename ${temp.name} to ${file.name}")
                }
            } catch (e: IOException) {
                runCatching { raf.close() }
                temp.delete()
                throw e
            }
        }
    }

    private fun openChunk(index: Int, audioStartNanos: Long): OpenChunk {
        val epoch = clock()
        val name = AmbientCapture.fileName(epoch, index)
        val file = File(dir, name)
        val temp = File(dir, "$name.tmp")
        val raf = openFile(temp)
        try {
            raf.setLength(0)
            raf.write(ByteArray(WavWriter.HEADER_BYTES))
        } catch (e: IOException) {
            runCatching { raf.close() }
            temp.delete()
            throw e
        }
        return OpenChunk(file, temp, raf, audioStartNanos)
    }

    private fun closeChunk(chunk: OpenChunk) {
        chunk.close()
        if (DebugRecordings.dropIfDeleted(chunk.file, chunk.audioStartNanos, logger)) return
        logger("ambient chunk ${chunk.file.absolutePath} bytes=${chunk.dataBytes}")
    }

    private fun purgeTemps() {
        dir.listFiles { candidate ->
            candidate.isFile && candidate.name.startsWith(AmbientCapture.PREFIX) &&
                candidate.name.endsWith(".wav.tmp")
        }?.forEach { it.delete() }
    }

    private fun pruneAmbient() {
        val files = dir.listFiles { candidate ->
            candidate.isFile && candidate.name.startsWith(AmbientCapture.PREFIX) &&
                candidate.name.endsWith(".wav")
        } ?: return
        val stored = files.mapNotNull { file ->
            val epoch = AmbientCapture.epochMillisOf(file.name) ?: return@mapNotNull null
            FileRetention.StoredFile(file.name, file.length(), epoch)
        }
        for (old in FileRetention.byBytes(stored, AmbientCapture.MAX_BYTES)) {
            val file = File(dir, old.name)
            if (!file.delete()) logger("could not delete old ambient ${old.name}")
        }
    }

    private class Pcm(val data: ByteArray, val startNanos: Long)

    companion object {
        /** Los escritores que aún pueden tener un trozo abierto. */
        private val live = ConcurrentHashMap.newKeySet<AmbientWriter>()

        /** Detiene las capturas en curso y espera a que cierren su archivo. */
        fun stopAll(reason: String, timeoutMillis: Long) {
            for (writer in live.toList()) {
                writer.stop(reason)
                writer.join(timeoutMillis)
            }
        }

        private const val QUEUE_DEPTH = 64
        private val SENTINEL = Pcm(ByteArray(0), 0L)
    }
}
