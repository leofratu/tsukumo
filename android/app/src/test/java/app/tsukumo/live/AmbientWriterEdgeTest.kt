package app.tsukumo.live

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files

class AmbientWriterEdgeTest {
    private val dirs = ArrayList<File>()

    @After
    fun cleanUp() {
        for (dir in dirs) dir.deleteRecursively()
        dirs.clear()
    }

    private fun tempDir(): File = Files.createTempDirectory("ambient-edge").toFile().also { dirs += it }

    @Test
    fun `header write failure discards the temp file and finishes the writer`() {
        val dir = tempDir()
        val epoch = 3_000L
        val messages = mutableListOf<String>()
        val writer = AmbientWriter(
            dir = dir,
            chunkBytes = 16,
            totalBytes = 1_000,
            clock = { epoch },
            logger = { messages += it },
            openFile = { file ->
                object : RandomAccessFile(file, "rw") {
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        throw IOException("no space for header")
                    }
                }
            },
        )
        assertTrue(writer.start())
        writer.offer(ByteArray(8) { 1 }, 8)
        writer.stop("stop")
        writer.join(2_000)
        assertTrue(writer.isFinished)
        assertTrue(messages.any { it.contains("no space for header") })
        assertFalse(File(dir, AmbientCapture.fileName(epoch, 0) + ".tmp").exists())
    }

    @Test
    fun `payload write failure discards the open chunk and reports the error`() {
        val dir = tempDir()
        val epoch = 4_000L
        val messages = mutableListOf<String>()
        val writer = AmbientWriter(
            dir = dir,
            chunkBytes = 16,
            totalBytes = 1_000,
            clock = { epoch },
            logger = { messages += it },
            openFile = { file ->
                object : RandomAccessFile(file, "rw") {
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        if (len != WavWriter.HEADER_BYTES) throw IOException("disk full")
                        super.write(b, off, len)
                    }
                }
            },
        )
        assertTrue(writer.start())
        writer.offer(ByteArray(8) { 1 }, 8)
        writer.stop("stop")
        writer.join(2_000)
        assertTrue(writer.isFinished)
        assertTrue(messages.any { it.contains("disk full") })
        assertFalse(File(dir, AmbientCapture.fileName(epoch, 0) + ".tmp").exists())
        assertTrue(dir.listFiles { f -> f.name.endsWith(".wav") }.orEmpty().isEmpty())
    }

    @Test
    fun `a stopped writer ignores further offers and a second stop`() {
        val dir = tempDir()
        val writer = AmbientWriter(dir, 8, 1_000, logger = {}, onFinished = {})
        assertTrue(writer.start())
        writer.offer(ByteArray(4) { 1 }, 4)
        writer.stop("first")
        writer.join(2_000)
        assertTrue(writer.isFinished)
        val before = snapshot(dir)

        writer.offer(ByteArray(4) { 2 }, 4)
        writer.stop("second")

        assertTrue(writer.isFinished)
        assertEquals(before, snapshot(dir))
    }

    private fun snapshot(dir: File): Map<String, List<Byte>> =
        dir.listFiles().orEmpty()
            .filter { it.isFile }
            .sortedBy { it.name }
            .associate { it.name to it.readBytes().toList() }

    @Test
    fun `stopAll returns only after the writer has closed its file`() {
        val dir = tempDir()
        val epoch = 5_000L
        val writer = AmbientWriter(
            dir = dir,
            chunkBytes = 16,
            totalBytes = 1_000,
            clock = { epoch },
            logger = {},
            openFile = { file ->
                // Disco lento: sin la espera, stopAll vuelve antes de que exista nada.
                Thread.sleep(300)
                RandomAccessFile(file, "rw")
            },
        )
        assertTrue(writer.start())
        writer.offer(ByteArray(8) { 1 }, 8)

        AmbientWriter.stopAll("test", 5_000)

        assertEquals(listOf(AmbientCapture.fileName(epoch, 0)), dir.list().orEmpty().toList())
    }

}
