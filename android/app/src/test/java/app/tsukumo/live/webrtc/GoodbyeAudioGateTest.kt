package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Test

class GoodbyeAudioGateTest {
    private val startedAtMs = 1_000L

    @Test
    fun `without audio it waits the start window and then closes`() {
        val gate = GoodbyeAudioGate()
        assertEquals(GoodbyeDecision.WAIT, gate.decide(3_999, startedAtMs, audioStreaming = false))
        assertEquals(GoodbyeDecision.CLOSE, gate.decide(4_000, startedAtMs, audioStreaming = false))
    }

    @Test
    fun `audio that starts extends the wait until it stops`() {
        val gate = GoodbyeAudioGate()
        assertEquals(GoodbyeDecision.WAIT, gate.decide(2_000, startedAtMs, audioStreaming = true))
        assertEquals(GoodbyeDecision.WAIT, gate.decide(6_000, startedAtMs, audioStreaming = true))
        assertEquals(GoodbyeDecision.CLOSE, gate.decide(6_500, startedAtMs, audioStreaming = false))
    }

    @Test
    fun `the total cap closes even while audio is still playing`() {
        val gate = GoodbyeAudioGate()
        assertEquals(GoodbyeDecision.WAIT, gate.decide(5_000, startedAtMs, audioStreaming = true))
        assertEquals(GoodbyeDecision.CLOSE, gate.decide(9_000, startedAtMs, audioStreaming = true))
    }

    @Test
    fun `audio that starts late and stops closes right after it stops`() {
        val gate = GoodbyeAudioGate()
        assertEquals(GoodbyeDecision.WAIT, gate.decide(3_900, startedAtMs, audioStreaming = false))
        assertEquals(GoodbyeDecision.WAIT, gate.decide(3_950, startedAtMs, audioStreaming = true))
        assertEquals(GoodbyeDecision.CLOSE, gate.decide(5_500, startedAtMs, audioStreaming = false))
    }
}
