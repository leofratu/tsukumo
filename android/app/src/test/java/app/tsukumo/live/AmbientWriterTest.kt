package app.tsukumo.live

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

class AmbientWriterTest {
    private val dirs = ArrayList<File>()

    @After
    fun cleanUp() {
        for (dir in dirs) dir.deleteRecursively()
        dirs.clear()
    }

    private fun tempDir(): File {
        val dir = Files.createTempDirectory("ambient-writer").toFile()
        dirs.add(dir)
        return dir
    }

    private fun wavs(dir: File): List<File> =
        dir.listFiles { file -> file.isFile && file.name.endsWith(".wav") }
            ?.sortedBy { it.name }
            ?: emptyList()

    private fun temps(dir: File): List<File> =
        dir.listFiles { file -> file.name.endsWith(".wav.tmp") }?.toList() ?: emptyList()

    private fun writer(
        dir: File,
        chunkBytes: Int = 16,
        totalBytes: Long = 1_000,
        clock: () -> Long = { 1_000L },
        onFinished: (AmbientWriter) -> Unit = {},
    ) = AmbientWriter(
        dir = dir,
        chunkBytes = chunkBytes,
        totalBytes = totalBytes,
        clock = clock,
        logger = {},
        onFinished = onFinished,
    )

    @Test
    fun `a normal stop for any reason keeps the in-progress chunk`() {
        for (reason in listOf("stop broadcast", "listening stopped", "service destroyed")) {
            val dir = tempDir()
            val writer = writer(dir)
            assertTrue(writer.start())
            writer.offer(ByteArray(8) { 7 }, 8)
            writer.stop(reason)
            writer.join(2_000)

            val files = wavs(dir)
            assertEquals("reason=$reason", 1, files.size)
            assertEquals(44 + 8, files[0].length())
            assertTrue("reason=$reason", temps(dir).isEmpty())
        }
    }

    @Test
    fun `time-limit auto-stop clears state and ignores later audio`() {
        val dir = tempDir()
        var finishedWith: AmbientWriter? = null
        val writer = writer(
            dir,
            chunkBytes = 8,
            totalBytes = 8,
            clock = { 2_000L },
            onFinished = { finishedWith = it },
        )
        assertTrue(writer.start())
        writer.offer(ByteArray(8) { 3 }, 8)
        writer.join(2_000)

        assertTrue(writer.isFinished)
        assertTrue(finishedWith === writer)
        assertEquals(1, wavs(dir).size)

        // The audio thread keeps calling offer() until it notices; nothing is
        // enqueued or written once the writer has finished.
        writer.offer(ByteArray(8) { 9 }, 8)
        assertEquals(1, wavs(dir).size)

        // A fresh START on the same directory works (temp/purge does not trip).
        val second = writer(dir, chunkBytes = 8, totalBytes = 8, clock = { 3_000L })
        assertTrue(second.start())
        second.offer(ByteArray(8) { 4 }, 8)
        second.stop("stop")
        second.join(2_000)
        assertEquals(2, wavs(dir).size)
    }

    @Test
    fun `stop with a full queue still delivers the sentinel`() {
        val dir = tempDir()
        val writer = writer(dir, chunkBytes = 16, totalBytes = 100_000)
        repeat(200) { writer.offer(ByteArray(4) { 1 }, 4) }

        val startedAt = System.currentTimeMillis()
        writer.stop("stop")
        assertTrue(System.currentTimeMillis() - startedAt < 2_000)

        assertTrue(writer.start())
        writer.join(2_000)
        assertTrue("writer must not stay blocked in take()", writer.isFinished)
        assertFalse(wavs(dir).isEmpty())
    }

    @Test
    fun `a write error removes the temp file`() {
        val dir = tempDir()
        val epoch = 4_000L
        val writer = writer(dir, clock = { epoch })
        assertTrue(writer.start())
        // A directory in place of the final name makes the rename fail after
        // the PCM was written, exercising close()'s error cleanup.
        val blocker = File(dir, AmbientCapture.fileName(epoch, 0))
        assertTrue(blocker.mkdirs())

        writer.offer(ByteArray(8) { 5 }, 8)
        writer.stop("stop")
        writer.join(2_000)

        assertTrue(temps(dir).isEmpty())
        assertTrue(blocker.isDirectory)
    }

    @Test
    fun `rotation closes chunks at the chunk size on disk`() {
        val dir = tempDir()
        val writer = writer(dir, chunkBytes = 8, totalBytes = 1_000, clock = { 5_000L })
        assertTrue(writer.start())
        writer.offer(ByteArray(8) { 1 }, 8)
        writer.offer(ByteArray(8) { 2 }, 8)
        writer.stop("stop")
        writer.join(2_000)

        val files = wavs(dir)
        assertEquals(2, files.size)
        assertEquals(listOf("amb-5000-0.wav", "amb-5000-1.wav"), files.map { it.name })
        for (file in files) assertEquals(44 + 8, file.length())
    }

    @Test
    fun `retention prunes the oldest ambient file on disk`() {
        val dir = tempDir()
        val old = File(dir, AmbientCapture.fileName(1L, 0))
        RandomAccessFile(old, "rw").use { it.setLength(AmbientCapture.MAX_BYTES) }

        val writer = writer(dir, clock = { 6_000L })
        assertTrue(writer.start())
        writer.offer(ByteArray(8) { 1 }, 8)
        writer.stop("stop")
        writer.join(2_000)

        assertFalse("old file over the byte budget must be pruned", old.exists())
        assertEquals(1, wavs(dir).size)
    }

    @Test
    fun `offer rejects empty or negative lengths and join before start is a no-op`() {
        val dir = tempDir()
        val writer = writer(dir)
        writer.offer(ByteArray(8), 0)
        writer.offer(ByteArray(8), -1)
        writer.join(50)
        assertFalse(writer.isFinished)
        assertTrue(writer.start())
        writer.stop("stop")
        writer.join(2_000)
        writer.stop("second stop is ignored")
    }

    @Test
    fun `an unavailable directory refuses to start and reports it`() {
        val file = File(tempDir(), "not-a-dir")
        file.writeText("x")
        assertTrue(file.isFile)
        val messages = mutableListOf<String>()
        val writer = AmbientWriter(file, 16, 100, logger = { messages += it })
        assertFalse(writer.start())
        assertTrue(messages.any { it.contains("directory unavailable") })
    }

    @Test
    fun `starting purges only stale ambient temp files`() {
        val dir = tempDir()
        val stale = File(dir, AmbientCapture.fileName(1L, 0) + ".tmp")
        val otherTemp = File(dir, "other.wav.tmp")
        val notTemp = File(dir, "amb-1-0.wav")
        stale.writeText("stale")
        otherTemp.writeText("other")
        notTemp.writeText("keep")
        val writer = writer(dir)
        assertTrue(writer.start())
        writer.stop("stop")
        writer.join(2_000)
        assertFalse(stale.exists())
        assertTrue(otherTemp.exists())
        assertTrue(notTemp.exists())
    }

    @Test
    fun `a rotation write error is logged and discards the partial chunk`() {
        val dir = tempDir()
        val epoch = 7_000L
        val messages = mutableListOf<String>()
        val writer = AmbientWriter(
            dir = dir,
            chunkBytes = 8,
            totalBytes = 1_000,
            clock = { epoch },
            logger = { messages += it },
            onFinished = { it.join(100) },
        )
        val blocker = File(dir, AmbientCapture.fileName(epoch, 0))
        assertTrue(blocker.mkdirs())
        assertTrue(writer.start())
        writer.offer(ByteArray(8) { 1 }, 8)
        val deadline = System.currentTimeMillis() + 2_000
        while (!writer.isFinished && System.currentTimeMillis() < deadline) Thread.sleep(10)
        writer.stop("stop")
        writer.join(2_000)
        assertTrue(writer.isFinished)
        assertTrue(temps(dir).isEmpty())
        assertTrue(messages.any { it.contains("ambient capture failed") })
        assertTrue(messages.any { it.contains("ambient capture stopped: error") })
    }

    @Test
    fun `an unreadable output directory fails the writer without leaving state open`() {
        val dir = tempDir()
        val messages = mutableListOf<String>()
        val writer = AmbientWriter(
            dir = dir,
            chunkBytes = 16,
            totalBytes = 1_000,
            clock = { 8_000L },
            logger = { messages += it },
        )
        assertTrue(dir.setWritable(false))
        try {
            assertTrue(writer.start())
            writer.offer(ByteArray(8) { 2 }, 8)
            writer.stop("stop")
            writer.join(2_000)
        } finally {
            dir.setWritable(true)
        }
        assertTrue(writer.isFinished)
        assertTrue(messages.isNotEmpty())
        assertTrue(temps(dir).isEmpty())
    }

    @Test
    fun `a default-configured writer writes and finishes without an injected logger`() {
        val dir = tempDir()
        val writer = AmbientWriter(dir, chunkBytes = 16, totalBytes = 1_000)
        assertTrue(writer.start())
        writer.offer(ByteArray(8) { 5 }, 8)
        writer.stop("stop")
        writer.join(2_000)
        assertTrue(writer.isFinished)
        assertEquals(1, wavs(dir).size)
    }
}
