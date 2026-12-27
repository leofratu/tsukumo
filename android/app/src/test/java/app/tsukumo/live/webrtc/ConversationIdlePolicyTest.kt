package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationIdlePolicyTest {
    private var now = 1_000L

    private fun policy() = ConversationIdlePolicy(clockMs = { now })

    @Test
    fun `sixty seconds without activity closes as idle`() {
        val policy = policy()
        now += 59_999
        assertNull(policy.idleCloseReason())
        assertFalse(policy.audioStreaming())
        now += 1
        assertEquals(ConversationCloseReason.IDLE, policy.idleCloseReason())
    }

    @Test
    fun `a user transcript counts as activity`() {
        val policy = policy()
        now += 50_000
        policy.onEvent("output.transcript.update", source = "user", streamId = null)
        now += 59_999
        assertNull(policy.idleCloseReason())
        now += 1
        assertEquals(ConversationCloseReason.IDLE, policy.idleCloseReason())
    }

    @Test
    fun `a model transcript alone does not count as activity`() {
        val policy = policy()
        policy.onEvent("output.transcript.update", source = "model", streamId = null)
        now += 60_000
        assertEquals(ConversationCloseReason.IDLE, policy.idleCloseReason())
    }

    @Test
    fun `a long model speech is not cut while the audio is still open`() {
        val policy = policy()
        policy.onEvent("output.audio.start", source = null, streamId = "out_0")
        now += 59_000
        assertTrue(policy.audioStreaming())
        assertNull(policy.idleCloseReason())
    }

    @Test
    fun `an audio start without a stop closes at the watchdog cap`() {
        val policy = policy()
        policy.onEvent("output.audio.start", source = null, streamId = "out_0")
        now += ConversationIdlePolicy.DEFAULT_AUDIO_STREAM_CAP_MS - 1
        assertNull(policy.idleCloseReason())
        now += 1
        assertEquals(ConversationCloseReason.IDLE, policy.idleCloseReason())
    }

    @Test
    fun `an audio stop counts as activity and releases the session`() {
        val policy = policy()
        policy.onEvent("output.audio.start", source = null, streamId = "out_0")
        now += 30_000
        policy.onEvent("output.audio.stop", source = null, streamId = "out_0")
        assertFalse(policy.audioStreaming())
        now += 59_999
        assertNull(policy.idleCloseReason())
        now += 1
        assertEquals(ConversationCloseReason.IDLE, policy.idleCloseReason())
    }

    @Test
    fun `every open stream has to stop before the session can go idle`() {
        val policy = policy()
        policy.onEvent("output.audio.start", source = null, streamId = "out_0")
        policy.onEvent("output.audio.start", source = null, streamId = "out_1")
        now += 30_000
        policy.onEvent("output.audio.stop", source = null, streamId = "out_0")
        assertTrue(policy.audioStreaming())
        now += 60_000
        assertNull(policy.idleCloseReason())
        policy.onEvent("output.audio.stop", source = null, streamId = "out_1")
        now += 59_999
        assertNull(policy.idleCloseReason())
        now += 1
        assertEquals(ConversationCloseReason.IDLE, policy.idleCloseReason())
    }

    @Test
    fun `a pending tool protects the session only until the watchdog cap`() {
        val policy = policy()
        now += 10_000
        policy.onToolCall("call_1")
        now += ConversationIdlePolicy.DEFAULT_TOOL_CAP_MS - 1
        assertNull(policy.idleCloseReason())
        now += 1
        assertEquals(ConversationCloseReason.IDLE, policy.idleCloseReason())
    }

    @Test
    fun `a tool result before the cap releases the session at once`() {
        val policy = policy()
        policy.onToolCall("call_1")
        now += 30_000
        policy.onToolResult("call_1")
        now += 59_999
        assertNull(policy.idleCloseReason())
        now += 1
        assertEquals(ConversationCloseReason.IDLE, policy.idleCloseReason())
    }

    @Test
    fun `a stale audio start does not cut a later open answer`() {
        val policy = policy()
        policy.onEvent("output.audio.start", source = null, streamId = "out_0")
        now += 100_000
        assertNull(policy.idleCloseReason())
        policy.onEvent("output.transcript.update", source = "user", streamId = null)
        now += 30_000
        policy.onEvent("output.audio.start", source = null, streamId = "out_1")
        now += 60_000
        assertNull(policy.idleCloseReason())
        policy.onEvent("output.audio.stop", source = null, streamId = "out_1")
        now += 59_999
        assertNull(policy.idleCloseReason())
        now += 1
        assertEquals(ConversationCloseReason.IDLE, policy.idleCloseReason())
    }

    @Test
    fun `a repeated audio start replaces the old mark instead of adding a second one`() {
        val policy = policy()
        policy.onEvent("output.audio.start", source = null, streamId = "out_0")
        now += 100_000
        policy.onEvent("output.audio.start", source = null, streamId = "out_0")
        now += ConversationIdlePolicy.DEFAULT_AUDIO_STREAM_CAP_MS - 1
        assertTrue(policy.audioStreaming())
        assertNull(policy.idleCloseReason())
        now += 1
        assertEquals(ConversationCloseReason.IDLE, policy.idleCloseReason())
    }

    @Test
    fun `an empty stream id still refreshes the mark of the previous start`() {
        val policy = policy()
        policy.onEvent("output.audio.start", source = null, streamId = null)
        now += 100_000
        policy.onEvent("output.audio.start", source = null, streamId = null)
        now += ConversationIdlePolicy.DEFAULT_AUDIO_STREAM_CAP_MS - 1
        assertTrue(policy.audioStreaming())
        assertNull(policy.idleCloseReason())
    }

    @Test
    fun `an expired mark no longer counts as audio streaming`() {
        val policy = policy()
        policy.onEvent("output.audio.start", source = null, streamId = "out_0")
        now += ConversationIdlePolicy.DEFAULT_AUDIO_STREAM_CAP_MS
        assertFalse(policy.audioStreaming())
    }

    @Test
    fun `a not addressed call undoes the activity added by the foreign transcript`() {
        val policy = policy()
        policy.onConnected()
        now += 10_000
        policy.onEvent("output.transcript.update", source = "user", streamId = null)
        policy.onNotAddressed()
        now += 49_999
        assertNull("la television mantuvo la conversacion abierta", policy.idleCloseReason())
        now += 1
        assertEquals(ConversationCloseReason.IDLE, policy.idleCloseReason())
    }

    @Test
    fun `the not addressed call itself does not count as activity`() {
        val policy = policy()
        policy.onConnected()
        now += 59_000
        policy.onNotAddressed()
        now += 1_000
        assertEquals(ConversationCloseReason.IDLE, policy.idleCloseReason())
    }

    @Test
    fun `a discarded audio response drops its stream so it cannot block the close`() {
        val policy = policy()
        policy.onConnected()
        now += 10_000
        policy.onEvent("output.audio.start", source = null, streamId = "out_0")
        assertTrue(policy.audioStreaming())
        policy.onDiscardedAudio("out_0")
        assertFalse("el stream descartado no puede quedar abierto", policy.audioStreaming())
        now += ConversationIdlePolicy.DEFAULT_IDLE_MS
        assertEquals(ConversationCloseReason.IDLE, policy.idleCloseReason())
    }

    @Test
    fun `the close reason keeps the report words`() {
        assertEquals("screen", classifyCloseReason("cierre manual"))
        assertEquals("expired", classifyCloseReason("max_seconds=120"))
        assertEquals("idle", classifyCloseReason("silencio de 60 s"))
        assertEquals("goodbye", classifyCloseReason("despedida"))
        assertEquals("budget", classifyCloseReason("vencimiento de la sesion (budget)"))
        assertEquals("reconnection", classifyCloseReason("interaction.requires_reconnection"))
        assertEquals("other", classifyCloseReason("cierre del canal de datos"))
    }

    @Test
    fun `close reason alternatives cover every branch`() {
        assertEquals("screen", classifyCloseReason("usuario"))
        assertEquals("budget", classifyCloseReason("402"))
        assertEquals("expired", classifyCloseReason("expire"))
        assertEquals("expired", classifyCloseReason("vencimiento"))
        assertEquals("not_addressed", classifyCloseReason("NOT_ADDRESSED"))
        assertEquals("idle", classifyCloseReason("idle"))
        assertEquals("goodbye", classifyCloseReason("GOODBYE"))
        assertEquals("goodbye", classifyCloseReason("llamar terminar_conversacion"))
        assertEquals("reconnection", classifyCloseReason("reconexion"))
        assertEquals("other", classifyCloseReason(""))
        assertEquals("screen", classifyCloseReason("manual"))
    }

    @Test
    fun `tool ids streams and discarded audio handle null and whitespace ids`() {
        val policy = policy()
        policy.onEvent("output.audio.start", source = null, streamId = "out_0")
        policy.onEvent("output.audio.stop", source = null, streamId = null)
        assertTrue(policy.audioStreaming())
        policy.onDiscardedAudio("out_0")
        assertFalse(policy.audioStreaming())
        policy.onEvent("output.audio.start", source = null, streamId = "out_1")
        policy.onDiscardedAudio(null)
        assertTrue(policy.audioStreaming())
        policy.onEvent("output.audio.stop", source = null, streamId = "out_1")

        policy.onToolCall()
        policy.onToolCall("  ")
        policy.onToolResult("missing")
        policy.onToolResult(null)
        policy.onToolResult(null)
        now += ConversationIdlePolicy.DEFAULT_TOOL_CAP_MS
        assertEquals(ConversationCloseReason.IDLE, policy.idleCloseReason())
    }

    @Test
    fun `tool result with an unknown id leaves the pending tool alive`() {
        val policy = policy()
        policy.onToolCall("known")
        policy.onToolResult("other")
        now += 30_000
        assertNull(policy.idleCloseReason())
        policy.onToolResult("known")
        now += 60_000
        assertEquals(ConversationCloseReason.IDLE, policy.idleCloseReason())
    }

    @Test
    fun `the goodbye tool name is matched exactly`() {
        assertEquals("terminar_conversacion", GOODBYE_TOOL)
        assertTrue(isGoodbyeTool("terminar_conversacion"))
        assertTrue(isGoodbyeTool(" terminar_conversacion "))
        assertFalse(isGoodbyeTool("terminar_conversaciones"))
        assertFalse(isGoodbyeTool("luz"))
    }

    @Test
    fun `a duplicated call id does not leave the tool pending forever`() {
        val policy = policy()
        policy.onToolCall("call_1")
        policy.onToolCall("call_1")
        policy.onToolResult("call_1")
        now += 60_000
        assertEquals(ConversationCloseReason.IDLE, policy.idleCloseReason())
    }

    @Test
    fun `null tool results are harmless when no tool is pending`() {
        val policy = policy()
        policy.onToolResult(null)
        policy.onToolResult("missing")
        now += 60_000
        assertEquals(ConversationCloseReason.IDLE, policy.idleCloseReason())
    }
}
