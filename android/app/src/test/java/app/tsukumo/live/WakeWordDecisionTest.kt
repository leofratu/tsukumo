package app.tsukumo.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordDecisionTest {
    @Test
    fun `fires only when the average reaches the threshold`() {
        val decision = WakeWordDecision(windowSize = 3, threshold = 0.8f)
        assertNull(decision.accept(0.9f))
        assertNull(decision.accept(0.9f))
        assertEquals(0.9f, decision.accept(0.9f)!!, 0.0001f)
    }

    @Test
    fun `does not fire below the threshold`() {
        val decision = WakeWordDecision(windowSize = 3, threshold = 0.97f)
        repeat(10) { assertNull(decision.accept(0.96f)) }
    }

    @Test
    fun `one second of high probabilities fires exactly once`() {
        val decision = WakeWordDecision(windowSize = 5, threshold = 0.9f)
        var detections = 0
        repeat(100) {
            if (decision.accept(0.99f, AudioFramer.SAMPLES_PER_CHUNK) != null) detections++
        }
        assertEquals(1, detections)
    }

    @Test
    fun `a second burst after the two second refractory fires again`() {
        val decision = WakeWordDecision(windowSize = 5, threshold = 0.9f)
        var detections = 0
        repeat(100) {
            if (decision.accept(0.99f, AudioFramer.SAMPLES_PER_CHUNK) != null) detections++
        }
        repeat(210) { decision.accept(0.1f, AudioFramer.SAMPLES_PER_CHUNK) }
        repeat(5) {
            if (decision.accept(0.99f, AudioFramer.SAMPLES_PER_CHUNK) != null) detections++
        }
        assertEquals(2, detections)
    }

    @Test
    fun `no refire inside the refractory period`() {
        val decision = WakeWordDecision(windowSize = 1, threshold = 0.9f)
        assertNotNull(decision.accept(0.99f, AudioFramer.SAMPLES_PER_CHUNK))
        repeat(199) {
            assertNull(decision.accept(0.99f, AudioFramer.SAMPLES_PER_CHUNK))
        }
    }

    @Test
    fun `threshold can change at runtime`() {
        val decision = WakeWordDecision(windowSize = 2, threshold = 0.99f)
        decision.updateThreshold(0.5f)
        assertNull(decision.accept(0.6f))
        assertEquals(0.6f, decision.accept(0.6f)!!, 0.0001f)
    }

    @Test
    fun `the window average is visible before a detection`() {
        val decision = WakeWordDecision(windowSize = 2, threshold = 0.99f)
        assertFalse(decision.lastAverageValid)
        decision.accept(0.5f)
        assertFalse(decision.lastAverageValid)
        assertNull(decision.accept(0.7f))
        assertTrue(decision.lastAverageValid)
        assertEquals(0.6f, decision.lastAverage, 0.0001f)
    }

    @Test
    fun `a rejected activation does not refire with the same saturated audio`() {
        val decision = WakeWordDecision(windowSize = 5, threshold = 0.9f)
        repeat(4) { assertNull(decision.accept(0.996f, AudioFramer.SAMPLES_PER_CHUNK)) }
        assertNotNull(decision.accept(0.996f, AudioFramer.SAMPLES_PER_CHUNK))
        decision.onRejected()
        repeat(50) {
            assertNull(decision.accept(0.996f, AudioFramer.SAMPLES_PER_CHUNK))
        }
        assertFalse(decision.lastAverageValid)
    }

    @Test
    fun `a single frame below the threshold does not reopen a rejected activation`() {
        val decision = WakeWordDecision(windowSize = 5, threshold = 0.99f)
        repeat(4) { assertNull(decision.accept(0.996f, AudioFramer.SAMPLES_PER_CHUNK)) }
        assertNotNull(decision.accept(0.996f, AudioFramer.SAMPLES_PER_CHUNK))
        decision.onRejected()
        assertNull(decision.accept(0.985f, AudioFramer.SAMPLES_PER_CHUNK))
        repeat(5) { assertNull(decision.accept(0.995f, AudioFramer.SAMPLES_PER_CHUNK)) }
        assertFalse(decision.lastAverageValid)
    }

    @Test
    fun `fewer quiet frames than the detector window do not end the wait`() {
        val decision = WakeWordDecision(windowSize = 5, threshold = 0.9f)
        repeat(4) { decision.accept(0.996f, AudioFramer.SAMPLES_PER_CHUNK) }
        assertNotNull(decision.accept(0.996f, AudioFramer.SAMPLES_PER_CHUNK))
        decision.onRejected()
        repeat(4) { assertNull(decision.accept(0.1f, AudioFramer.SAMPLES_PER_CHUNK)) }
        repeat(5) { assertNull(decision.accept(0.996f, AudioFramer.SAMPLES_PER_CHUNK)) }
    }

    @Test
    fun `a true phrase after a rejected activation fires once the detector is quiet`() {
        val decision = WakeWordDecision(windowSize = 5, threshold = 0.9f)
        repeat(4) { decision.accept(0.996f, AudioFramer.SAMPLES_PER_CHUNK) }
        assertNotNull(decision.accept(0.996f, AudioFramer.SAMPLES_PER_CHUNK))
        decision.onRejected()
        repeat(10) { assertNull(decision.accept(0.996f, AudioFramer.SAMPLES_PER_CHUNK)) }
        // A full detector window of quiet frames ends the rejected utterance and
        // drops the boundary frame; the next high block starts clean.
        repeat(5) { assertNull(decision.accept(0.1f, AudioFramer.SAMPLES_PER_CHUNK)) }
        repeat(4) { assertNull(decision.accept(0.996f, AudioFramer.SAMPLES_PER_CHUNK)) }
        assertNotNull(decision.accept(0.996f, AudioFramer.SAMPLES_PER_CHUNK))
    }

    @Test
    fun `an immediate phrase after a rejected activation fires after a brief drop`() {
        val decision = WakeWordDecision(windowSize = 5, threshold = 0.9f)
        repeat(4) { decision.accept(0.996f, AudioFramer.SAMPLES_PER_CHUNK) }
        assertNotNull(decision.accept(0.996f, AudioFramer.SAMPLES_PER_CHUNK))
        decision.onRejected()
        repeat(5) { assertNull(decision.accept(0.1f, AudioFramer.SAMPLES_PER_CHUNK)) }
        repeat(4) { assertNull(decision.accept(0.996f, AudioFramer.SAMPLES_PER_CHUNK)) }
        assertNotNull(decision.accept(0.996f, AudioFramer.SAMPLES_PER_CHUNK))
    }

    @Test
    fun `saturated probabilities reopen the detector after one second of audio`() {
        val decision = WakeWordDecision(windowSize = 5, threshold = 0.9f)
        repeat(4) { decision.accept(0.996f, AudioFramer.SAMPLES_PER_CHUNK) }
        assertNotNull(decision.accept(0.996f, AudioFramer.SAMPLES_PER_CHUNK))
        decision.onRejected()
        val framesPerSecond = AudioFramer.SAMPLE_RATE / AudioFramer.SAMPLES_PER_CHUNK
        repeat(framesPerSecond - 1) {
            assertNull(decision.accept(0.996f, AudioFramer.SAMPLES_PER_CHUNK))
        }
        // The 100th frame reaches one second, drops as the boundary, and the
        // detector is free to fill a fresh window.
        repeat(5) { assertNull(decision.accept(0.996f, AudioFramer.SAMPLES_PER_CHUNK)) }
        assertNotNull(decision.accept(0.996f, AudioFramer.SAMPLES_PER_CHUNK))
    }

    @Test
    fun `reset clears the quiet wait after a rejection`() {
        val decision = WakeWordDecision(windowSize = 1, threshold = 0.9f)
        assertNotNull(decision.accept(0.996f, AudioFramer.SAMPLES_PER_CHUNK))
        decision.onRejected()
        assertNull(decision.accept(0.996f, AudioFramer.SAMPLES_PER_CHUNK))
        decision.reset()
        assertNotNull(decision.accept(0.996f, AudioFramer.SAMPLES_PER_CHUNK))
    }

    @Test
    fun `reset clears the accumulated window and the refractory period`() {
        val decision = WakeWordDecision(windowSize = 1, threshold = 0.9f)
        assertNotNull(decision.accept(0.99f))
        decision.reset()
        assertNotNull(decision.accept(0.99f))
    }

    @Test
    fun `the average is invalid during the refractory period`() {
        val decision = WakeWordDecision(windowSize = 2, threshold = 0.9f, refractorySamples = 100)
        decision.accept(0.95f, samples = 10)
        assertNotNull(decision.accept(0.95f, samples = 10))
        assertTrue(decision.lastAverageValid)
        assertNull(decision.accept(0.99f, samples = 10))
        assertFalse(decision.lastAverageValid)
        assertNull(decision.accept(0.99f, samples = 10))
        assertFalse(decision.lastAverageValid)
    }

    @Test
    fun `reset clears the last average`() {
        val decision = WakeWordDecision(windowSize = 1, threshold = 0.99f)
        assertNull(decision.accept(0.5f))
        assertTrue(decision.lastAverageValid)
        assertEquals(0.5f, decision.lastAverage, 0.0001f)
        decision.reset()
        assertFalse(decision.lastAverageValid)
        assertEquals(0f, decision.lastAverage, 0f)
    }

    @Test
    fun `the average follows the running sum as the window slides and after a reset`() {
        val decision = WakeWordDecision(windowSize = 4, threshold = 0.99f)
        decision.accept(0.2f)
        decision.accept(0.4f)
        assertFalse(decision.lastAverageValid)

        decision.reset()
        assertFalse(decision.lastAverageValid)
        decision.accept(0.1f)
        decision.accept(0.2f)
        decision.accept(0.3f)
        assertFalse(decision.lastAverageValid)
        assertNull(decision.accept(0.4f))
        assertTrue(decision.lastAverageValid)
        assertEquals(0.25f, decision.lastAverage, 0.0001f)
        assertNull(decision.accept(0.5f))
        assertTrue(decision.lastAverageValid)
        assertEquals(0.35f, decision.lastAverage, 0.0001f)
    }
}
