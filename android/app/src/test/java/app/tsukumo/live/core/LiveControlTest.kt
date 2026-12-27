package app.tsukumo.live.core

import app.tsukumo.live.webrtc.classifyCloseReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveControlTest {
    @Test
    fun `live control handles revocations and pending session ids`() {
        val close = mutableListOf<String>()
        val pending = mutableListOf<String>()
        var revoked = 0
        fun event(name: String, data: String) = SseEvent(name, data)
        val apply = { e: SseEvent, has: Boolean, active: String? ->
            applyLiveControl(
                e,
                hasSession = has,
                activeSessionId = active,
                closeSession = { close += "close" },
                notePending = { pending += it },
                revokeEnrollment = { revoked++ },
            )
        }
        val revokedNoSession = event("revoked", "{}")
        apply(revokedNoSession, true, null)
        assertTrue(close.removeAt(close.size - 1) == "close")
        assertEquals(1, revoked)
        assertTrue(sseSessionSignal(revokedNoSession, "s").closesActive)
        assertTrue(sseSessionSignal(event("revoked", "{}"), "s").closesActive)
        apply(event("budget.revoked", """{"reason":"revoked"}"""), false, null)
        assertEquals(0, close.size)
        assertEquals(2, revoked)
        apply(event("close", """{"type":"close"}"""), true, "s1")
        assertEquals(listOf("close"), close)
        apply(event("message", """{"type":"budget.revoked","session_id":"s2"}"""), true, "s1")
        assertEquals(emptyList<String>(), pending)
        apply(event("close", """{"session_id":"s3"}"""), true, null)
        assertEquals(listOf("s3"), pending)
        apply(event("close", """{"session_id":"s2"}"""), true, "s1")
        assertEquals(listOf("s3"), pending)
        apply(event("message", """{"type":"close","reason":"revoked"}"""), true, "s1")
        assertEquals(3, revoked)
        assertTrue(close.isNotEmpty())
        apply(event("message", """{"type":"other"}"""), true, "s1")
        apply(event("message", "not-json"), true, "s1")
        assertFalse(sseSessionSignal(event("close", "{}"), null).closesActive)
        assertTrue(sseSessionSignal(event("close", """{"reason":""}"""), "s").closesActive)
        assertTrue(sseSessionSignal(event("budget.revoked", """{"reason":"revoked"}"""), "s").closesActive)
        assertFalse(sseSessionSignal(event("budget.revoked", """{"reason":"revoked"}"""), null).closesActive)
    }

    @Test
    fun `the close reason sent by Core reaches the report and nothing else does`() {
        fun motivo(name: String, data: String) = classifyCloseReason(sseCloseSource(SseEvent(name, data)))
        fun close(reason: String) = motivo("close", """{"type":"close","reason":"$reason"}""")

        assertEquals("expired", close("expired"))
        assertEquals("revoked", close("revoked"))
        assertEquals("core_stopped", close("core_stopped"))
        assertEquals("revoked", motivo("revoked", "{}"))
        assertEquals("budget", motivo("budget.revoked", """{"reason":"expired"}"""))
        assertEquals("other", motivo("close", """{"type":"close"}"""))
        assertEquals("other", close("idle"))
        assertEquals("other", motivo("close", "not-json"))
    }
}
