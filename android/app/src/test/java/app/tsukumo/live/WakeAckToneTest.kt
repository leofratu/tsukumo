package app.tsukumo.live

import kotlin.math.abs
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeAckToneTest {
    @Test
    fun `default tone lasts 150 ms at 48 kHz`() {
        assertEquals(150, WakeAckTone.DURATION_MS)
        assertEquals(48_000, WakeAckTone.SAMPLE_RATE_HZ)
        assertEquals(7_200, WakeAckTone.sampleCount())
        assertEquals(7_200, WakeAckTone.pcm16().size)
    }

    @Test
    fun `sample count follows duration and rate`() {
        assertEquals(2_400, WakeAckTone.sampleCount(durationMs = 150, sampleRateHz = 16_000))
        assertEquals(0, WakeAckTone.sampleCount(durationMs = 0))
        assertEquals(0, WakeAckTone.pcm16(durationMs = 0).size)
    }

    @Test
    fun `a peak of zero is silence and the default tone is not`() {
        assertTrue(WakeAckTone.pcm16(peak = 0.0).all { it.toInt() == 0 })
        assertTrue(WakeAckTone.pcm16().any { it.toInt() != 0 })
    }

    @Test
    fun `samples stay inside the peak and the ends are silent`() {
        val pcm = WakeAckTone.pcm16()
        val limit = (WakeAckTone.PEAK * Short.MAX_VALUE).roundToInt()
        val max = pcm.maxOf { abs(it.toInt()) }
        assertTrue(max in (limit - 400)..limit)
        assertEquals(0, pcm.first().toInt())
        assertEquals(0, pcm.last().toInt())
        pcm.forEach { sample ->
            assertTrue(abs(sample.toInt()) <= limit)
        }
    }

    @Test
    fun `the steady part is an 880 Hz tone`() {
        val pcm = WakeAckTone.pcm16()
        val fade = WakeAckTone.sampleCount(durationMs = 5)
        var crossings = 0
        var previous = 0
        for (i in fade until pcm.size - fade) {
            val sample = pcm[i].toInt()
            if (previous <= 0 && sample > 0) crossings++
            previous = sample
        }
        // 880 Hz over the 140 ms between the fades is 123 rising crossings.
        assertTrue(crossings in 120..126)
    }

    @Test
    fun `the same arguments always produce the same buffer`() {
        assertTrue(WakeAckTone.pcm16().contentEquals(WakeAckTone.pcm16()))
    }

    @Test
    fun `rejects a negative duration, a dead rate, or a peak past full scale`() {
        assertIllegal { WakeAckTone.sampleCount(durationMs = -1) }
        assertIllegal { WakeAckTone.sampleCount(sampleRateHz = 0) }
        assertIllegal { WakeAckTone.pcm16(frequencyHz = 0.0) }
        assertIllegal { WakeAckTone.pcm16(peak = 1.1) }
        assertIllegal { WakeAckTone.pcm16(peak = -0.1) }
        assertIllegal { WakeAckTone.sampleCount(durationMs = Int.MAX_VALUE, sampleRateHz = 48_000) }
    }

    @Test
    fun `a tone with no fade window stays inside its peak`() {
        val pcm = WakeAckTone.pcm16(durationMs = 100, sampleRateHz = 100, frequencyHz = 1.0)
        assertEquals(10, pcm.size)
        val limit = (WakeAckTone.PEAK * Short.MAX_VALUE).roundToInt()
        assertTrue(pcm.all { abs(it.toInt()) <= limit })
    }

    private fun assertIllegal(block: () -> Unit) {
        try {
            block()
        } catch (e: IllegalArgumentException) {
            return
        }
        throw AssertionError("expected IllegalArgumentException")
    }
}
