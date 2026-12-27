package app.tsukumo.live

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileFilter
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files

class AmbientWriterGapTest {
    private val dirs = ArrayList<File>()

    @After
    fun cleanUp() {
        for (dir in dirs) {
            runCatching { dir.setWritable(true) }
            runCatching { dir.setReadable(true) }
            runCatching { dir.setExecutable(true) }
            dir.deleteRecursively()
        }
        dirs.clear()
    }

    private fun tempDir(): File = Files.createTempDirectory("ambient-gap").toFile().also { dirs += it }

    private fun writer(
        dir: File,
        chunkBytes: Int = 16,
        totalBytes: Long = 1_000,
        logger: (String) -> Unit = {},
    ) = AmbientWriter(dir, chunkBytes, totalBytes, logger = logger, onFinished = {})

    @Test
    fun `stop-time rename failure discards the open chunk`() {
        val dir = tempDir()
        val epoch = 9_000L
        val blocker = File(dir, AmbientCapture.fileName(epoch, 0))
        assertTrue(blocker.mkdirs())
        val messages = mutableListOf<String>()
        val w = AmbientWriter(dir, 16, 1_000, clock = { epoch }, logger = { messages += it })
        assertTrue(w.start())
        w.offer(ByteArray(8) { 3 }, 8)
        val deadline = System.currentTimeMillis() + 2_000
        val temp = File(dir, blocker.name + ".tmp")
        while (!temp.exists() && System.currentTimeMillis() < deadline) Thread.sleep(5)
        assertTrue(temp.exists())
        w.stop("stop")
        w.join(2_000)
        assertTrue(w.isFinished)
        assertFalse(temp.exists())
        assertTrue(blocker.isDirectory)
        assertTrue(messages.any { it.contains("stopped: stop") })
    }

    @Test
    fun `prune ignores malformed ambient names foreign files and temp files`() {
        val dir = tempDir()
        val w = writer(dir, chunkBytes = 8, totalBytes = 1_000)
        assertTrue(w.start())
        val note = File(dir, "note.txt").apply { writeText("x") }
        val bad = File(dir, "amb-bad-0.wav").apply { writeText("bad") }
        val temp = File(dir, AmbientCapture.PREFIX + "1-0.wav.tmp").apply { writeText("x") }
        w.offer(ByteArray(8) { 1 }, 8)
        w.stop("stop")
        w.join(2_000)
        assertTrue(w.isFinished)
        assertTrue(note.exists())
        assertTrue(bad.exists())
        assertTrue(temp.exists())
    }

    @Test
    fun `a directory whose listing is null is tolerated`() {
        val base = tempDir()
        val real = File(base, "listing-null").apply { mkdirs() }
        val dir = object : File(real.absolutePath) {
            override fun listFiles(filter: FileFilter?): Array<File>? = null
        }
        val messages = mutableListOf<String>()
        val w = writer(dir, chunkBytes = 8, totalBytes = 1_000, logger = { messages += it })
        assertTrue(w.start())
        w.offer(ByteArray(8) { 1 }, 8)
        w.stop("stop")
        w.join(2_000)
        assertTrue(w.isFinished)
        assertTrue(real.listFiles { f -> f.name.endsWith(".wav") }.orEmpty().isNotEmpty())
        assertFalse("no deberia registrar fallos: $messages", messages.any { it.contains("failed") })
    }

    @Test
    fun `a logger that throws on failure still discards the chunk and finishes`() {
        val dir = tempDir()
        val epoch = 7_000L
        val blocker = File(dir, AmbientCapture.fileName(epoch, 0))
        assertTrue(blocker.mkdirs())
        val messages = mutableListOf<String>()
        val w = AmbientWriter(
            dir,
            8,
            100,
            clock = { epoch },
            logger = { message ->
                messages += message
                if (message.contains("ambient capture failed")) {
                    throw IllegalStateException("logger failed")
                }
            },
        )
        assertTrue(w.start())
        w.offer(ByteArray(8) { 1 }, 8)
        w.join(2_000)
        assertTrue(w.isFinished)
        assertFalse(File(dir, blocker.name + ".tmp").exists())
        assertTrue(messages.any { it.contains("ambient capture failed") })
    }

    @Test
    fun `a write failure while opening a chunk discards the temp and logs it`() {
        val dir = tempDir()
        val epoch = 8_000L
        val messages = mutableListOf<String>()
        val w = AmbientWriter(
            dir,
            8,
            1_000,
            clock = { epoch },
            logger = { messages += it },
            openFile = { file ->
                object : RandomAccessFile(file, "rw") {
                    override fun setLength(newLength: Long) {
                        throw IOException("disk full")
                    }
                }
            },
        )
        assertTrue(w.start())
        w.offer(ByteArray(8) { 1 }, 8)
        w.stop("stop")
        w.join(2_000)
        assertTrue(w.isFinished)
        assertTrue(messages.any { it.contains("ambient capture failed: disk full") })
        assertFalse(File(dir, AmbientCapture.fileName(epoch, 0) + ".tmp").exists())
    }

    @Test
    fun `a failed prune deletion of a huge sparse file is logged and cleaned up`() {
        val dir = tempDir()
        val old = File(dir, AmbientCapture.fileName(1L, 0))
        RandomAccessFile(old, "rw").use { it.setLength(AmbientCapture.MAX_BYTES + 1) }
        val messages = mutableListOf<String>()
        val w = writer(dir, chunkBytes = 8, totalBytes = 1_000, logger = { messages += it })
        assertTrue(dir.setWritable(false))
        try {
            assertTrue(w.start())
            w.stop("stop")
            w.join(2_000)
            assertTrue(w.isFinished)
            assertTrue(old.exists())
            assertTrue(messages.any { it.contains("could not delete old ambient") })
        } finally {
            dir.setWritable(true)
            old.delete()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `start fails when the target exists as a file`() {
        val parent = tempDir()
        val blocked = File(parent, "blocked")
        blocked.writeText("x")
        val messages = mutableListOf<String>()
        val w = writer(blocked, logger = { messages += it })
        assertFalse(w.start())
        assertTrue(messages.any { it.contains("ambient directory unavailable") })
    }

    @Test
    fun `reaching the total byte limit closes the chunk and stops at limit`() {
        val dir = tempDir()
        val w = writer(dir, chunkBytes = 8, totalBytes = 8)
        assertTrue(w.start())
        w.offer(ByteArray(16) { 7 }, 16)
        w.stop("stop")
        w.join(2_000)
        assertTrue(w.isFinished)
        val files = dir.listFiles { f -> f.name.endsWith(".wav") }.orEmpty()
        assertTrue(files.isNotEmpty())
    }

    @Test
    fun `an open chunk failure is logged and the writer still finishes`() {
        val dir = tempDir()
        val epoch = 4_000L
        val temp = File(dir, AmbientCapture.fileName(epoch, 0) + ".tmp")
        assertTrue(temp.mkdirs())
        val messages = mutableListOf<String>()
        val w = AmbientWriter(dir, 8, 1_000, clock = { epoch }, logger = { messages += it })
        assertTrue(w.start())
        w.offer(ByteArray(8) { 1 }, 8)
        w.stop("stop")
        w.join(2_000)
        assertTrue(w.isFinished)
        assertTrue(messages.any { it.contains("ambient capture failed") })
    }

    @Test
    fun `start purges stale temp files and a throwing finish callback is contained`() {
        val dir = tempDir()
        val stale = File(dir, AmbientCapture.PREFIX + "1-0.wav.tmp")
        stale.writeText("stale")
        val w = AmbientWriter(dir, 8, 1_000, logger = {}, onFinished = { throw IllegalStateException("finish") })
        assertTrue(w.start())
        w.stop("stop")
        w.join(2_000)
        assertTrue(w.isFinished)
        assertFalse(stale.exists())
    }

    @Test
    fun `start creates a missing nested directory`() {
        val parent = tempDir()
        val nested = File(parent, "a/b")
        val w = writer(nested)
        assertTrue(w.start())
        w.stop("stop")
        w.join(2_000)
        assertTrue(nested.isDirectory)
    }

    @Test
    fun `a failing rotation rename marks the writer failed and removes the temp`() {
        val dir = tempDir()
        val epoch = 6_000L
        val blocker = File(dir, AmbientCapture.fileName(epoch, 0))
        assertTrue(blocker.mkdirs())
        val messages = mutableListOf<String>()
        val w = AmbientWriter(dir, 8, 100, clock = { epoch }, logger = { messages += it })
        assertTrue(w.start())
        w.offer(ByteArray(8) { 1 }, 8)
        w.join(2_000)
        assertTrue(w.isFinished)
        assertTrue(messages.any { it.contains("ambient capture failed") })
        assertFalse(File(dir, blocker.name + ".tmp").exists())
    }
}
