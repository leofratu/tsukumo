package app.tsukumo.live

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DetectionClipTest {
    @Test
    fun `default plan is three seconds before and one second after`() {
        val plan = DetectionClip.plan()
        assertEquals(96_000, plan.preBytes)
        assertEquals(32_000, plan.postBytes)
        assertEquals(128_000, plan.totalBytes)
        assertEquals(96_000, DetectionClip.plan(sampleRate = 16_000, bytesPerSample = 2).preBytes)
    }

    @Test
    fun `pre roll keeps the newest aligned bytes of the snapshot`() {
        val snapshot = ByteArray(200) { it.toByte() }
        val pre = DetectionClip.preRoll(snapshot, 100)
        assertArrayEquals(snapshot.copyOfRange(100, 200), pre)
        assertEquals(100, pre.size)
    }

    @Test
    fun `pre roll returns the whole available history when it is shorter`() {
        val snapshot = ByteArray(10) { it.toByte() }
        val pre = DetectionClip.preRoll(snapshot, 100)
        assertArrayEquals(snapshot, pre)
    }

    @Test
    fun `pre roll drops a trailing orphan byte before taking the tail`() {
        val snapshot = ByteArray(11) { it.toByte() }
        val pre = DetectionClip.preRoll(snapshot, 4)
        assertArrayEquals(byteArrayOf(6, 7, 8, 9), pre)
    }

    @Test
    fun `post length is aligned and capped at the plan`() {
        val plan = DetectionClip.plan()
        assertEquals(0, DetectionClip.postLength(0, plan))
        assertEquals(0, DetectionClip.postLength(1, plan))
        assertEquals(2, DetectionClip.postLength(3, plan))
        assertEquals(32_000, DetectionClip.postLength(32_000, plan))
        assertEquals(32_000, DetectionClip.postLength(40_000, plan))
    }

    @Test
    fun `post roll is complete only once the planned bytes arrive`() {
        val plan = DetectionClip.plan()
        assertFalse(DetectionClip.isComplete(31_999, plan))
        assertTrue(DetectionClip.isComplete(32_000, plan))
        assertTrue(DetectionClip.isComplete(32_001, plan))
    }

    @Test
    fun `invalid clip geometry is rejected`() {
        assertThrows(IllegalArgumentException::class.java) { DetectionClip.plan(sampleRate = 0) }
        assertThrows(IllegalArgumentException::class.java) { DetectionClip.plan(bytesPerSample = 0) }
        assertThrows(IllegalArgumentException::class.java) { DetectionClip.plan(preSeconds = -1) }
        assertThrows(IllegalArgumentException::class.java) { DetectionClip.plan(postSeconds = -1) }
        assertThrows(IllegalArgumentException::class.java) { DetectionClip.preRoll(ByteArray(2), -1) }
    }
}
