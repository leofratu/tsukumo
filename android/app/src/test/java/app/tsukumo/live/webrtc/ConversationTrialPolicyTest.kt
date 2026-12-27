package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationTrialPolicyTest {
    private var now = 1_000L

    private fun policy(
        trialMs: Long = ConversationTrialPolicy.DEFAULT_TRIAL_MS,
        extensionMs: Long = ConversationTrialPolicy.DEFAULT_EXTENSION_MS,
        recentTranscriptMs: Long = ConversationTrialPolicy.DEFAULT_RECENT_TRANSCRIPT_MS,
        hardCapMs: Long = ConversationTrialPolicy.DEFAULT_HARD_CAP_MS,
    ) = ConversationTrialPolicy(
        clockMs = { now },
        trialMs = trialMs,
        extensionMs = extensionMs,
        recentTranscriptMs = recentTranscriptMs,
        hardCapMs = hardCapMs,
    )

    @Test
    fun `a keyword session closes as not addressed fifteen seconds after the drain with no answer`() {
        val policy = policy()
        policy.onDrained()
        policy.onConnected()
        now += 14_999
        assertNull(policy.closeReason())
        now += 1
        assertEquals(ConversationCloseReason.NOT_ADDRESSED, policy.closeReason())
    }

    @Test
    fun `the trial does not count before the stored audio finished draining`() {
        val policy = policy()
        now += 60_000
        assertNull(policy.closeReason())
        policy.onDrained()
        policy.onConnected()
        now += 14_999
        assertNull(policy.closeReason())
    }

    @Test
    fun `the trial starts with the later of the drain and interaction connected`() {
        val policy = policy()
        policy.onConnected()
        now += 5_000
        assertNull("connected alone started the trial", policy.closeReason())
        policy.onDrained()
        now += 14_999
        assertNull(policy.closeReason())
        now += 1
        assertEquals(ConversationCloseReason.NOT_ADDRESSED, policy.closeReason())
    }

    @Test
    fun `interaction connected after the drain uses the drain as the trial start`() {
        val policy = policy()
        policy.onDrained()
        now += 3_000
        assertNull("the drain alone started the trial", policy.closeReason())
        policy.onConnected()
        now += 14_999
        assertNull(policy.closeReason())
        now += 1
        assertEquals(ConversationCloseReason.NOT_ADDRESSED, policy.closeReason())
    }

    @Test
    fun `without interaction connected the trial never expires and the idle close is the net`() {
        val trial = policy()
        val idle = ConversationIdlePolicy(clockMs = { now })
        idle.onConnected()
        trial.onDrained()
        now += 60_000
        assertNull("the trial ran without interaction connected", trial.closeReason())
        assertEquals(ConversationCloseReason.IDLE, idle.idleCloseReason())
    }

    @Test
    fun `a slow drain spends its own time and the trial starts when it finishes`() {
        val policy = policy()
        now += 120_000
        policy.onDrained()
        policy.onConnected()
        now += 14_999
        assertNull(policy.closeReason())
        now += 1
        assertEquals(ConversationCloseReason.NOT_ADDRESSED, policy.closeReason())
    }

    @Test
    fun `jarvis audio start proves the audio was addressed to it`() {
        val policy = policy()
        policy.onDrained()
        policy.onConnected()
        now += 5_000
        policy.onEvent("output.audio.start", source = null)
        now += 120_000
        assertTrue(policy.passed())
        assertNull(policy.closeReason())
    }

    @Test
    fun `a function call proves the audio was addressed to it`() {
        val policy = policy()
        policy.onDrained()
        policy.onConnected()
        now += 5_000
        policy.onFunctionCall()
        now += 120_000
        assertTrue(policy.passed())
        assertNull(policy.closeReason())
    }

    @Test
    fun `a user transcript alone does not prove the audio was addressed to it`() {
        val policy = policy()
        policy.onDrained()
        policy.onConnected()
        now += 5_000
        policy.onEvent("output.transcript.update", source = "user")
        assertFalse(policy.passed())
        now += 10_000
        assertEquals(ConversationCloseReason.NOT_ADDRESSED, policy.closeReason())
    }

    @Test
    fun `a user transcript in the last three seconds grants five more seconds`() {
        val policy = policy()
        policy.onDrained()
        policy.onConnected()
        now += 12_500
        policy.onEvent("output.transcript.update", source = "user")
        now += 2_500
        assertNull(policy.closeReason())
        now += 4_999
        assertNull(policy.closeReason())
        now += 1
        assertEquals(ConversationCloseReason.NOT_ADDRESSED, policy.closeReason())
    }

    @Test
    fun `an older user transcript does not grant an extension at the trial deadline`() {
        val policy = policy()
        policy.onDrained()
        policy.onConnected()
        now += 11_000
        policy.onEvent("output.transcript.update", source = "user")
        now += 4_000
        assertEquals(ConversationCloseReason.NOT_ADDRESSED, policy.closeReason())
    }

    @Test
    fun `continuous not addressed talk closes at the hard cap of twenty five seconds`() {
        val policy = policy()
        policy.onDrained()
        policy.onConnected()
        var elapsed = 0L
        while (elapsed < ConversationTrialPolicy.DEFAULT_HARD_CAP_MS) {
            now += 2_500
            elapsed += 2_500
            policy.onEvent("output.transcript.update", source = "user")
            if (elapsed < ConversationTrialPolicy.DEFAULT_HARD_CAP_MS) {
                assertNull(policy.closeReason())
            }
        }
        assertEquals(ConversationCloseReason.NOT_ADDRESSED, policy.closeReason())
    }

    @Test
    fun `every extension is capped so the trial never passes the hard cap`() {
        val policy = policy()
        policy.onDrained()
        policy.onConnected()
        now += 12_000
        policy.onEvent("output.transcript.update", source = "user")
        now += 3_000
        assertNull(policy.closeReason())
        now += 5_000
        policy.onEvent("output.transcript.update", source = "user")
        assertNull(policy.closeReason())
        now += 5_000
        policy.onEvent("output.transcript.update", source = "user")
        assertEquals(ConversationCloseReason.NOT_ADDRESSED, policy.closeReason())
    }

    @Test
    fun `a not addressed call does not prove the audio was addressed and removes the extension`() {
        val policy = policy()
        policy.onDrained()
        policy.onConnected()
        now += 12_500
        policy.onEvent("output.transcript.update", source = "user")
        policy.onNotAddressed()
        now += 2_500
        assertEquals(
            "la llamada sin respuesta dejo que el transcript ajeno prorrogara",
            ConversationCloseReason.NOT_ADDRESSED,
            policy.closeReason(),
        )
        assertFalse(policy.passed())
    }

    @Test
    fun `a real order after a not addressed call still passes within the trial`() {
        val policy = policy()
        policy.onDrained()
        policy.onConnected()
        now += 5_000
        policy.onNotAddressed()
        now += 5_000
        policy.onFunctionCall()
        now += 60_000
        assertTrue(policy.passed())
        assertNull(policy.closeReason())
    }

    @Test
    fun `the trial only applies to keyword sessions opened against gemini`() {
        assertTrue(trialApplies(SessionOrigin.WAKE_WORD, usesCoreGemini = true))
        assertFalse(trialApplies(SessionOrigin.WAKE_WORD, usesCoreGemini = false))
        assertFalse(trialApplies(SessionOrigin.SCREEN, usesCoreGemini = true))
        assertFalse(trialApplies(SessionOrigin.RECONNECTION, usesCoreGemini = true))
    }

    @Test
    fun `the not addressed reason keeps its report word`() {
        assertEquals("not_addressed", classifyCloseReason("not_addressed"))
        assertEquals("not_addressed", classifyCloseReason("sin respuesta, no dirigido"))
        assertEquals("not_addressed", ConversationCloseReason.NOT_ADDRESSED.wire)
    }

    @Test
    fun `defaults work with only the clock injected and duplicate starts are ignored`() {
        val policy = ConversationTrialPolicy(clockMs = { now })
        policy.onFunctionCall()
        policy.onDrained()
        policy.onConnected()
        now += ConversationTrialPolicy.DEFAULT_TRIAL_MS + 1
        assertNull("an addressed session never times out", policy.closeReason())
        assertTrue(policy.passed())

        val empty = ConversationTrialPolicy(clockMs = { now })
        empty.onDrained()
        empty.onDrained()
        empty.onConnected()
        empty.onConnected()
        now += ConversationTrialPolicy.DEFAULT_TRIAL_MS
        assertEquals(ConversationCloseReason.NOT_ADDRESSED, empty.closeReason())
    }

    @Test
    fun `addressed audio and later events are ignored after passing`() {
        val policy = policy()
        policy.onDrained()
        policy.onConnected()
        policy.onAddressedAudio()
        assertTrue(policy.passed())
        policy.onEvent("output.transcript.update", source = "user")
        policy.onEvent("output.audio.start", source = null)
        now += 100_000
        assertNull(policy.closeReason())

        val ignored = policy()
        ignored.onEvent("output.transcript.update", source = "model")
        ignored.onEvent("output.something", source = "user")
        ignored.onEvent("output.transcript.done", source = null)
        ignored.onDrained()
        ignored.onConnected()
        now += ConversationTrialPolicy.DEFAULT_TRIAL_MS
        assertEquals(ConversationCloseReason.NOT_ADDRESSED, ignored.closeReason())
    }

    @Test
    fun `a start with addressed true never begins a trial`() {
        val policy = policy()
        policy.onEvent("output.audio.start", source = null)
        policy.onDrained()
        policy.onConnected()
        now += 100_000
        assertNull(policy.closeReason())
    }

}
