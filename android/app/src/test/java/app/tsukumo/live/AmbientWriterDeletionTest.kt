package app.tsukumo.live

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** «Borrar grabaciones» frente a un escritor ambiente trabado. */
class AmbientWriterDeletionTest {
    private val filesDir: File = Files.createTempDirectory("ambient-delete").toFile()
    private val dir = File(filesDir, "ambient")
    private val entered = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val opened = AtomicInteger()
    private val writers = ArrayList<AmbientWriter>()

    @After
    fun tearDown() {
        release.countDown()
        writers.forEach {
            it.stop("test over")
            it.join(5_000)
        }
        filesDir.deleteRecursively()
        DebugRecordings.deletedAtNanos = null
    }

    @Test
    fun `audio queued for a stuck writer is not published after deleting`() {
        val writer = writer(stuckAt = 1)
        offer(writer)
        awaitStuck()

        DebugRecordings.deleteClips(filesDir)
        finish(writer)

        assertEquals(emptyList<String>(), stored())
    }

    @Test
    fun `audio queued behind a stuck rotation is not published after deleting`() {
        val writer = writer(stuckAt = 2)
        offer(writer)
        offer(writer)
        awaitStuck()
        // Queda en la cola: su trozo se abre ya después del borrado.
        offer(writer)

        DebugRecordings.deleteClips(filesDir)
        finish(writer)

        assertEquals(emptyList<String>(), stored())
    }

    @Test
    fun `a capture started after deleting is kept whole`() {
        DebugRecordings.deleteClips(filesDir)
        waitPast(DebugRecordings.deletedAtNanos!!)
        val writer = writer(stuckAt = 0)
        offer(writer)
        offer(writer)

        writer.stop("stop")
        writer.join(5_000)

        assertEquals(listOf("amb-1-0.wav", "amb-2-1.wav"), stored())
    }

    @Test
    fun `a chunk whose audio starts after the deletion is kept`() {
        val writer = writer(stuckAt = 1)
        offer(writer)
        awaitStuck()
        val deleted = System.nanoTime()
        DebugRecordings.deletedAtNanos = deleted
        waitPast(deleted)
        offer(writer)

        finish(writer)

        assertEquals(listOf("amb-2-1.wav"), stored())
    }

    /** Cada ofrecimiento llena un trozo; la apertura número [stuckAt] se traba. */
    private fun writer(stuckAt: Int): AmbientWriter {
        val epoch = AtomicInteger()
        val writer = AmbientWriter(
            dir = dir,
            chunkBytes = CHUNK_BYTES,
            totalBytes = 1_000,
            clock = { epoch.incrementAndGet().toLong() },
            logger = {},
            openFile = { file ->
                if (opened.incrementAndGet() == stuckAt) {
                    entered.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }
                RandomAccessFile(file, "rw")
            },
        )
        assertTrue(writer.start())
        writers += writer
        return writer
    }

    private fun offer(writer: AmbientWriter) = writer.offer(ByteArray(CHUNK_BYTES) { 1 }, CHUNK_BYTES)

    private fun awaitStuck() = assertTrue(entered.await(5, TimeUnit.SECONDS))

    private fun finish(writer: AmbientWriter) {
        writer.stop("stop")
        release.countDown()
        writer.join(5_000)
        assertTrue(writer.isFinished)
    }

    /** Deja atrás [mark] por más de lo que dura un ofrecimiento. */
    private fun waitPast(mark: Long) {
        while (System.nanoTime() - mark < 2_000_000L) Thread.yield()
    }

    private fun stored(): List<String> = dir.list().orEmpty().sorted()

    private companion object {
        const val CHUNK_BYTES = 8
    }
}
