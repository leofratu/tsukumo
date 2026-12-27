package app.tsukumo.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

class NearMissStoreTest {
    private val dir: File = Files.createTempDirectory("near-miss-store").toFile()
    private val pcm = ByteArray(1_000) { 1 }

    @Test
    fun `a written clip is a wav with the time and score in its name`() {
        val store = NearMissStore(dir, clock = { 1_700_000_100_000L })
        val file = store.write(pcm, 1_700_000_000_000L, 0.71f)
        assertNotNull(file)
        assertEquals("near-1700000000000-0.710.wav", file!!.name)
        assertTrue(file.length() > WavWriter.HEADER_BYTES)
        assertTrue(file.readBytes().copyOfRange(0, 4).contentEquals("RIFF".toByteArray()))
    }

    @Test
    fun `a rejected clip is written with both scores in its name`() {
        val store = NearMissStore(dir, clock = { 1_700_000_100_000L })
        val file = store.writeRejected(pcm, 1_700_000_000_000L, 0.993f, 0.004f)
        assertNotNull(file)
        assertEquals("reject-1700000000000-0.993-0.004.wav", file!!.name)
    }

    @Test
    fun `pruning also trims old rejected clips and keeps fresh ones`() {
        val day = 24L * 60 * 60 * 1000
        val now = 20L * day
        val old = File(dir, "reject-${now - 20 * day}-0.993-0.004.wav")
            .apply { writeBytes(ByteArray(10)) }
        val fresh = File(dir, "reject-${now - 1 * day}-0.993-0.004.wav")
            .apply { writeBytes(ByteArray(10)) }
        NearMissStore(dir, clock = { now }).prune(now)
        assertEquals(false, old.exists())
        assertEquals(true, fresh.exists())
    }

    @Test
    fun `a full disk returns null and never throws`() {
        val store = NearMissStore(
            dir,
            open = { throw IOException("ENOSPC") },
            clock = { 2_000L },
        )
        assertNull(store.write(pcm, 1_700_000_000_000L, 0.71f))
    }

    @Test
    fun `writing a new clip prunes without touching the one just saved`() {
        val now = 2_000_000L
        repeat(NearMissClip.MAX_FILES) { index ->
            File(dir, "near-${now - 100_000 + index}-0.600.wav").writeBytes(ByteArray(10))
        }
        val future = File(dir, "near-${now + 86_400_000}-0.600.wav").apply { writeBytes(ByteArray(10)) }
        val store = NearMissStore(dir, clock = { now })
        val written = store.write(pcm, now, 0.71f)
        assertNotNull(written)
        assertTrue(written!!.exists())
        assertEquals(false, future.exists())
        val left = dir.listFiles { file -> file.name.startsWith("near-") && file.name.endsWith(".wav") }!!
        assertTrue(left.size <= NearMissClip.MAX_FILES)
        assertTrue(left.any { it.name == written.name })
    }

    @Test
    fun `pruning removes old near clips and leaves activation clips alone`() {
        val day = 24L * 60 * 60 * 1000
        val now = 20L * day
        val old = File(dir, "near-${now - 20 * day}-0.600.wav").apply { writeBytes(ByteArray(10)) }
        val fresh = File(dir, "near-${now - 1 * day}-0.600.wav").apply { writeBytes(ByteArray(10)) }
        val activation = File(dir, "det-${now - 20 * day}-0.990.wav")
            .apply { writeBytes(ByteArray(10)) }
        NearMissStore(dir, clock = { now }).prune(now)
        assertEquals(false, old.exists())
        assertEquals(true, fresh.exists())
        assertEquals(true, activation.exists())
    }

    @Test
    fun `pruning keeps the count and the size under their caps`() {
        val now = 1_000L
        repeat(205) { index ->
            File(dir, "near-${index + 1}-0.600.wav").writeBytes(ByteArray(10))
        }
        NearMissStore(dir, clock = { now }).prune(now)
        val left = dir.listFiles { file -> file.name.startsWith("near-") && file.name.endsWith(".wav") }!!
        assertEquals(NearMissClip.MAX_FILES, left.size)
        assertTrue(left.sumOf { it.length() } <= NearMissClip.MAX_BYTES)
    }
}
