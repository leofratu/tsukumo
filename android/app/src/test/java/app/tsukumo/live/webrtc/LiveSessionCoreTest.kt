package app.tsukumo.live.webrtc

import app.tsukumo.live.anillo.PcmRingBuffer
import app.tsukumo.live.core.LiveEvent
import app.tsukumo.live.core.SseEvent
import app.tsukumo.live.core.applyLiveControl
import app.tsukumo.live.core.sseSessionSignal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveSessionCoreTest {
    @Test
    fun `an enrolled tablet uses core even on a release build without the dev setting`() {
        assertEquals(
            LiveSignalingRoute.CORE,
            selectLiveSignalingRoute(
                enrolledInCore = true,
                debugBuild = false,
                stubSettingEnabled = false,
            ),
        )
        assertEquals(
            LiveSignalingRoute.CORE,
            selectLiveSignalingRoute(
                enrolledInCore = true,
                debugBuild = true,
                stubSettingEnabled = true,
            ),
        )
    }

    @Test
    fun `without enrollment the stub stays behind the debug setting and release stays local`() {
        assertEquals(
            LiveSignalingRoute.LOCAL,
            selectLiveSignalingRoute(
                enrolledInCore = false,
                debugBuild = false,
                stubSettingEnabled = true,
            ),
        )
        assertEquals(
            LiveSignalingRoute.LOCAL,
            selectLiveSignalingRoute(
                enrolledInCore = false,
                debugBuild = true,
                stubSettingEnabled = false,
            ),
        )
        assertEquals(
            LiveSignalingRoute.STUB,
            selectLiveSignalingRoute(
                enrolledInCore = false,
                debugBuild = true,
                stubSettingEnabled = true,
            ),
        )
    }

    @Test
    fun `core route starts a session without the dev stub and without a beep`() {
        val trigger = WakeWordLiveTrigger(LiveSessionStateMachine())
        val ring = PcmRingBuffer(PcmRingBuffer.capacityFor(1))
        var launches = 0
        val outcome = trigger.onWakeWordDetected(
            config = WakeWordLiveTrigger.TriggerConfig(
                enabled = false,
                stubUrl = "https://example.com/no-se-usa",
                route = LiveSignalingRoute.CORE,
            ),
            ring = ring,
            score = 0.99f,
        ) { _, _ -> launches++ }
        assertTrue(outcome is WakeWordLiveTrigger.Outcome.Started)
        assertEquals(1, launches)
        assertEquals(DetectionSound.SILENT, detectionSound(outcome))
    }

    @Test
    fun `core max seconds replaces the 900 second fallback and close runs once`() {
        assertEquals(37L, SessionCap.limitSeconds(coreSession = true, reportedMaxSeconds = 37))
        assertEquals(900L, SessionCap.limitSeconds(coreSession = false, reportedMaxSeconds = null))
        assertThrows(IllegalArgumentException::class.java) {
            SessionCap.limitSeconds(coreSession = true, reportedMaxSeconds = null)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SessionCap.limitSeconds(coreSession = true, reportedMaxSeconds = 0)
        }
        val gate = SingleClose()
        var runs = 0
        assertThrows(IllegalStateException::class.java) {
            gate.run {
                runs++
                throw IllegalStateException("red")
            }
        }
        assertFalse(gate.run { runs++ })
        assertEquals(1, runs)
    }

    @Test
    fun `the real session unmutes the speaker and the spike can keep it muted`() {
        assertTrue(RemotePlayback.speakerMuted(playResponseAudio = false, liveFrameIndex = 40, unmuteDelayMs = 300))
        assertTrue(RemotePlayback.speakerMuted(playResponseAudio = true, liveFrameIndex = 0, unmuteDelayMs = 300))
        assertTrue(RemotePlayback.speakerMuted(playResponseAudio = true, liveFrameIndex = 30, unmuteDelayMs = 300))
        assertFalse(RemotePlayback.speakerMuted(playResponseAudio = true, liveFrameIndex = 31, unmuteDelayMs = 300))
    }

    @Test
    fun `sse close and revoked end that session only`() {
        assertTrue(sseSessionSignal(SseEvent(LiveEvent.CLOSE, """{"type":"close"}"""), "live_1").closesActive)
        assertTrue(sseSessionSignal(SseEvent("message", """{"type":"revoked"}"""), "live_1").closesActive)
        assertTrue(sseSessionSignal(SseEvent(LiveEvent.BUDGET_REVOKED, """{"type":"budget.revoked"}"""), "live_1").closesActive)
        assertTrue(
            sseSessionSignal(
                SseEvent(LiveEvent.CLOSE, """{"type":"close","session_id":"live_1"}"""),
                "live_1",
            ).closesActive,
        )
        assertFalse(
            sseSessionSignal(
                SseEvent(LiveEvent.CLOSE, """{"type":"close","session_id":"live_otra"}"""),
                "live_1",
            ).closesActive,
        )
        assertFalse(sseSessionSignal(SseEvent(LiveEvent.CAMERA_ON, """{"type":"camera.on"}"""), "live_1").closesActive)
        assertFalse(sseSessionSignal(SseEvent(LiveEvent.CLOSE, """{"type":"close"}"""), null).closesActive)
    }

    @Test
    fun `an sse close during arming aborts the device or remembers the session id`() {
        val device = sseSessionSignal(SseEvent(LiveEvent.CLOSE, """{"type":"close"}"""), null)
        assertTrue(device.abortArming)
        assertEquals(null, device.pendingSessionId)
        assertFalse(device.revokesEnrollment)

        val named = sseSessionSignal(
            SseEvent(LiveEvent.CLOSE, """{"type":"close","session_id":"live_9"}"""),
            null,
        )
        assertFalse(named.abortArming)
        assertFalse(named.closesActive)
        assertEquals("live_9", named.pendingSessionId)

        val budget = sseSessionSignal(
            SseEvent(LiveEvent.BUDGET_REVOKED, """{"type":"budget.revoked"}"""),
            null,
        )
        assertTrue(budget.abortArming)
        assertFalse(budget.revokesEnrollment)

        val revoked = sseSessionSignal(
            SseEvent(LiveEvent.CLOSE, """{"type":"close","reason":"revoked","session_id":"live_9"}"""),
            null,
        )
        assertTrue(revoked.abortArming)
        assertTrue(revoked.revokesEnrollment)

        var pending: String? = null
        var closed = 0
        applyLiveControl(
            event = SseEvent(LiveEvent.CLOSE, """{"type":"close","session_id":"live_9"}"""),
            hasSession = true,
            activeSessionId = null,
            closeSession = { closed += 1 },
            notePending = { pending = it },
            revokeEnrollment = {},
        )
        assertEquals(0, closed)
        assertEquals("live_9", pending)
    }

    @Test
    fun `close with reason revoked replaces the legacy revoked event`() {
        var closed = 0
        var revoked = 0
        applyLiveControl(
            event = SseEvent("revoked", """{"type":"revoked"}"""),
            hasSession = true,
            activeSessionId = "live_1",
            closeSession = { closed += 1 },
            notePending = {},
            revokeEnrollment = { revoked += 1 },
        )
        assertEquals(1, closed)
        assertEquals(1, revoked)

        closed = 0
        revoked = 0
        applyLiveControl(
            event = SseEvent(LiveEvent.CLOSE, """{"type":"close","reason":"revoked"}"""),
            hasSession = true,
            activeSessionId = null,
            closeSession = { closed += 1 },
            notePending = {},
            revokeEnrollment = { revoked += 1 },
        )
        assertEquals(1, closed)
        assertEquals(1, revoked)

        closed = 0
        revoked = 0
        applyLiveControl(
            event = SseEvent(LiveEvent.CLOSE, """{"type":"close","reason":"silence","session_id":"live_1"}"""),
            hasSession = true,
            activeSessionId = "live_1",
            closeSession = { closed += 1 },
            notePending = {},
            revokeEnrollment = { revoked += 1 },
        )
        assertEquals(1, closed)
        assertEquals(0, revoked)
    }

    @Test
    fun `a remote data channel close without an ice failure is not an error`() {
        assertTrue(remoteChannelCloseIsNormal(iceFailed = false))
        assertFalse(remoteChannelCloseIsNormal(iceFailed = true))
        assertTrue(liveEventDisposition("""{"type":"session.closed"}""").terminal)
        assertFalse(liveEventDisposition("""{"type":"session.output_transcript.delta"}""").terminal)
    }
}
