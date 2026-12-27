package app.tsukumo.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileFilter
import java.io.IOException
import java.nio.file.Files

class RetentionNearMissAmbientTest {
    private fun file(name: String, size: Long, at: Long) = FileRetention.StoredFile(name, size, at)

    @Test
    fun `retention plan rejects negative count and byte limits`() {
        val files = listOf(file("a.wav", 10, 1))
        assertThrows(IllegalArgumentException::class.java) {
            FileRetention.plan(files, -1, 100, 100, 100)
        }
        assertThrows(IllegalArgumentException::class.java) {
            FileRetention.plan(files, 10, -1, 100, 100)
        }
    }

    @Test
    fun `combined plan handles all files aged out and age ties by name`() {
        val now = 1_000L
        val aged = listOf(file("b.wav", 10, 1), file("a.wav", 10, 1), file("c.wav", 10, 1))
        val doomed = FileRetention.plan(aged, 10, Long.MAX_VALUE, 0, now)
        assertEquals(listOf("a.wav", "b.wav", "c.wav"), doomed.map { it.name })
    }

    @Test
    fun `near miss episode defaults, reset episode and tracker end cover idle paths`() {
        val episode = NearMissEpisode()
        assertNull(episode.observe(0.9f))
        assertEquals(0.9f, episode.observe(0.1f)!!, 0.0001f)
        val tracker = NearMissTracker(quietAfterSessionMs = 10)
        tracker.onSessionOpened()
        assertNull(tracker.observe(0.9f, false, 5))
        assertEquals(null, tracker.end(20))
        tracker.resetEpisode()
        tracker.onSessionClosed(100)
        assertEquals(null, tracker.end(105))
        assertNull(tracker.observe(0.9f, false, 105))
    }

    @Test
    fun `near miss store rejects empty pcm and unusable directories`() {
        val base = Files.createTempDirectory("near-miss-edge").toFile()
        val pcm = ByteArray(16) { 1 }
        val store = NearMissStore(base)
        assertNull(store.write(ByteArray(0), 1_000L, 0.7f))

        val blocked = File(base, "blocked").apply { writeText("x") }
        val blockedStore = NearMissStore(blocked)
        assertNull(blockedStore.write(pcm, 1_000L, 0.7f))
    }

    @Test
    fun `near miss store creates a missing directory on write`() {
        val base = Files.createTempDirectory("near-miss-create").toFile()
        val target = File(base, "missing")
        val now = 1_700_000_000_000L
        val store = NearMissStore(target, clock = { now })
        val written = store.write(ByteArray(16) { 1 }, now, 0.7f)
        assertTrue(target.isDirectory)
        assertNotNull(written)
        assertTrue(written!!.exists())
    }

    @Test
    fun `near miss store rename failure removes the temp and returns null`() {
        val dir = Files.createTempDirectory("near-miss-rename").toFile()
        val epoch = 1_700_000_000_000L
        val name = NearMissClip.fileName(epoch, 0.7f)
        val blocker = File(dir, name).apply { mkdirs() }
        val store = NearMissStore(dir)
        assertNull(store.write(ByteArray(16) { 1 }, epoch, 0.7f))
        assertFalse(File(dir, "$name.tmp").exists())
        assertTrue(blocker.isDirectory)
    }

    @Test
    fun `near miss prune drops temp files and expired clips but keeps foreign names and bad epochs`() {
        val dir = Files.createTempDirectory("near-miss-prune").toFile()
        val temp = File(dir, "near-1-0.5.wav.tmp").apply { writeText("tmp") }
        val bad = File(dir, "near-bad-0.5.wav").apply { writeText("bad") }
        val note = File(dir, "note.txt").apply { writeText("note") }
        val nearTxt = File(dir, "near-1-0.5.txt").apply { writeText("txt") }
        val dirNamed = File(dir, "near-99-0.5.wav").apply { mkdirs() }
        val expired = File(dir, "near-1-0.5.wav").apply { writeText("old") }
        val store = NearMissStore(dir, clock = { 100_000_000_000L })
        store.prune(100_000_000_000L)
        assertFalse(temp.exists())
        assertTrue(note.exists())
        assertTrue(nearTxt.exists())
        assertTrue(bad.exists())
        assertTrue(dirNamed.isDirectory)
        // Un archivo con época válida y muy viejo sí se poda; el de época mala no.
        assertFalse(expired.exists())
    }

    @Test
    fun `near miss prune tolerates a missing directory and a throwing listing`() {
        val base = Files.createTempDirectory("near-miss-missing").toFile()
        val missing = File(base, "missing")
        NearMissStore(missing).prune(1_000L)
        assertFalse(missing.exists())
        val throwing = object : File(base, "throwing") {
            override fun listFiles(filter: FileFilter?): Array<File>? =
                throw IllegalStateException("listing failed")
        }
        NearMissStore(throwing).prune(1_000L)
        assertFalse(throwing.exists())
    }

    @Test
    fun `ambient writer tolerates the directory disappearing before stop`() {
        val dir = Files.createTempDirectory("ambient-gone").toFile()
        val messages = mutableListOf<String>()
        val writer = AmbientWriter(dir, chunkBytes = 8, totalBytes = 100, logger = { messages += it })
        assertTrue(writer.start())
        dir.deleteRecursively()
        writer.offer(ByteArray(8) { 1 }, 8)
        writer.stop("stop")
        writer.join(2_000)
        assertTrue(writer.isFinished)
        assertTrue(messages.any { it.contains("ambient capture stopped") })
    }

    @Test
    fun `ambient writer keeps a normal stop chunk and closes empty chunks cleanly`() {
        val dir = Files.createTempDirectory("ambient-empty-chunk").toFile()
        val writer = AmbientWriter(dir, chunkBytes = 16, totalBytes = 1_000, logger = {})
        assertTrue(writer.start())
        writer.stop("stop")
        writer.join(2_000)
        assertTrue(writer.isFinished)
        assertTrue(dir.listFiles { f -> f.name.endsWith(".wav") }.orEmpty().isEmpty())
        assertTrue(dir.listFiles { f -> f.name.endsWith(".tmp") }.orEmpty().isEmpty())
        dir.deleteRecursively()
    }

    @Test
    fun `ambient writer keeps audio offered before start and finishes`() {
        val dir = Files.createTempDirectory("ambient-early-offer").toFile()
        val messages = mutableListOf<String>()
        val writer = AmbientWriter(dir, chunkBytes = 8, totalBytes = 16, logger = { messages += it })
        writer.offer(ByteArray(8) { 1 }, 8)
        assertTrue(writer.start())
        writer.stop("stop")
        writer.join(2_000)
        assertTrue(writer.isFinished)
        assertTrue(messages.any { it.contains("ambient capture stopped: stop") })
        assertNotNull(dir.listFiles { f -> f.name.endsWith(".wav") }?.firstOrNull())
        dir.deleteRecursively()
    }
}
