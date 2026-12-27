package app.tsukumo.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AmbientCaptureTest {
    @Test
    fun `minutes default to thirty and saturate at one and one hundred twenty`() {
        assertEquals(30, AmbientCapture.clampMinutes(null))
        assertEquals(1, AmbientCapture.clampMinutes(0))
        assertEquals(1, AmbientCapture.clampMinutes(-5))
        assertEquals(120, AmbientCapture.clampMinutes(121))
        assertEquals(45, AmbientCapture.clampMinutes(45))
    }

    @Test
    fun `five minute chunks and minute totals follow 16 kHz mono 16-bit`() {
        assertEquals(9_600_000, AmbientCapture.chunkBytes())
        assertEquals(57_600_000L, AmbientCapture.totalBytes(30))
        assertEquals(230_400_000L, AmbientCapture.totalBytes(120))
    }

    @Test
    fun `file names round trip their start epoch`() {
        val name = AmbientCapture.fileName(1_700_000_000_000L, 0)
        assertEquals("amb-1700000000000-0.wav", name)
        assertEquals(1_700_000_000_000L, AmbientCapture.epochMillisOf(name))
    }

    @Test
    fun `names that do not follow the pattern have no epoch`() {
        assertNull(AmbientCapture.epochMillisOf("det-1700000000000-0.900.wav"))
        assertNull(AmbientCapture.epochMillisOf("amb-notanumber-0.wav"))
    }

    @Test
    fun `rotator rotates exactly when the chunk fills`() {
        val rotator = AmbientRotator(chunkBytes = 1000, totalBytes = 5000)
        assertEquals(AmbientRotator.Rotation.NONE, rotator.accept(400))
        assertEquals(400L, rotator.chunkWritten)
        assertEquals(AmbientRotator.Rotation.ROTATE, rotator.accept(600))
        assertEquals(0L, rotator.chunkWritten)
        assertEquals(1000L, rotator.totalWritten)
    }

    @Test
    fun `rotator rotates across a read that would cross the chunk boundary`() {
        val rotator = AmbientRotator(chunkBytes = 1000, totalBytes = 5000)
        assertEquals(AmbientRotator.Rotation.NONE, rotator.accept(999))
        assertEquals(AmbientRotator.Rotation.ROTATE, rotator.accept(2))
        assertEquals(0L, rotator.chunkWritten)
        assertEquals(1001L, rotator.totalWritten)
    }

    @Test
    fun `rotator stops at the total and never exceeds it`() {
        val rotator = AmbientRotator(chunkBytes = 1000, totalBytes = 2500)
        assertEquals(AmbientRotator.Rotation.ROTATE, rotator.accept(1000))
        assertEquals(AmbientRotator.Rotation.ROTATE, rotator.accept(1000))
        assertEquals(500L, rotator.remainingTotal)
        assertEquals(AmbientRotator.Rotation.STOP, rotator.accept(500))
        assertTrue(rotator.finished)
        assertEquals(2500L, rotator.totalWritten)
        assertEquals(0L, rotator.remainingTotal)
        assertEquals(AmbientRotator.Rotation.STOP, rotator.accept(100))
        assertEquals(2500L, rotator.totalWritten)
    }

    @Test
    fun `rotator reports stop at an exact chunk and total boundary together`() {
        val rotator = AmbientRotator(chunkBytes = 1000, totalBytes = 2000)
        assertEquals(AmbientRotator.Rotation.ROTATE, rotator.accept(1000))
        assertEquals(AmbientRotator.Rotation.STOP, rotator.accept(1000))
        assertTrue(rotator.finished)
    }

    @Test
    fun `rotator with a tiny total never reports a rotation`() {
        val rotator = AmbientRotator(chunkBytes = 1000, totalBytes = 300)
        assertFalse(rotator.finished)
        assertEquals(AmbientRotator.Rotation.STOP, rotator.accept(300))
        assertEquals(300L, rotator.totalWritten)
        assertEquals(300L, rotator.chunkWritten)
    }

    @Test
    fun `rotator validation rejects non-positive sizes and negative accepts`() {
        assertThrows(IllegalArgumentException::class.java) { AmbientRotator(0, 100) }
        assertThrows(IllegalArgumentException::class.java) { AmbientRotator(100, 0) }
        assertThrows(IllegalArgumentException::class.java) { AmbientRotator(100, 100).accept(-1) }
    }
}
