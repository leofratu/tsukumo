package app.tsukumo.live.webrtc

import app.tsukumo.live.core.CoreEnrollmentState
import app.tsukumo.live.webrtc.dialect.LiveDialects
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveSessionPolicyTest {
    @Test
    fun `signaling route prefers core then debug stub then local`() {
        assertEquals(
            LiveSignalingRoute.CORE,
            selectLiveSignalingRoute(enrolledInCore = true, debugBuild = false, stubSettingEnabled = false),
        )
        assertEquals(
            LiveSignalingRoute.STUB,
            selectLiveSignalingRoute(enrolledInCore = false, debugBuild = true, stubSettingEnabled = true),
        )
        assertEquals(
            LiveSignalingRoute.LOCAL,
            selectLiveSignalingRoute(enrolledInCore = false, debugBuild = false, stubSettingEnabled = true),
        )
        assertEquals(
            LiveSignalingRoute.LOCAL,
            selectLiveSignalingRoute(enrolledInCore = false, debugBuild = true, stubSettingEnabled = false),
        )

        val enrolled = decideLiveRoute(CoreEnrollmentState.ENROLLED, debugBuild = false, stubSettingEnabled = false)
        assertEquals(LiveSignalingRoute.CORE, enrolled.route)
        assertFalse(enrolled.missingEnrollment)
        val missing = decideLiveRoute(CoreEnrollmentState.REVOKED, debugBuild = false, stubSettingEnabled = false)
        assertEquals(LiveSignalingRoute.LOCAL, missing.route)
        assertTrue(missing.missingEnrollment)
        val stub = decideLiveRoute(CoreEnrollmentState.MISSING, debugBuild = true, stubSettingEnabled = true)
        assertEquals(LiveSignalingRoute.STUB, stub.route)
        assertFalse(stub.missingEnrollment)
    }

    @Test
    fun `session cap uses core reported limit and validates both modes`() {
        assertEquals(120L, SessionCap.limitSeconds(coreSession = true, reportedMaxSeconds = 120))
        assertEquals(
            SessionCap.STUB_FALLBACK_SECONDS,
            SessionCap.limitSeconds(coreSession = false, reportedMaxSeconds = null),
        )
        assertEquals(77L, SessionCap.limitSeconds(coreSession = false, reportedMaxSeconds = 77))
        assertThrowsIllegalArgument { SessionCap.limitSeconds(coreSession = true, reportedMaxSeconds = null) }
        assertThrowsIllegalArgument { SessionCap.limitSeconds(coreSession = true, reportedMaxSeconds = 0) }
        assertThrowsIllegalArgument { SessionCap.limitSeconds(coreSession = false, reportedMaxSeconds = 0) }

        val close = SingleClose()
        var runs = 0
        assertTrue(close.run { runs++ })
        assertFalse(close.run { runs++ })
        assertEquals(1, runs)
    }

    @Test
    fun `channel and interaction helpers cover all provider combinations`() {
        assertTrue(remoteChannelCloseIsNormal(iceFailed = false))
        assertFalse(remoteChannelCloseIsNormal(iceFailed = true))

        assertTrue(liveEventDisposition("""{"type":"session.closed"}""").terminal)
        assertTrue(liveEventDisposition("""{"type":"interaction.completed"}""").terminal)
        assertTrue(liveEventDisposition("""{"type":"interaction.cancelled"}""").terminal)
        assertTrue(liveEventDisposition("""{"type":"error"}""").terminal)
        assertFalse(liveEventDisposition("""{"type":"interaction.connected"}""").terminal)

        assertEquals("oai-events", LiveDialects.profile(usesCoreCap = true, provider = "openai").clientChannel)
        assertEquals("events", LiveDialects.profile(usesCoreCap = true, provider = "gemini").clientChannel)
        assertEquals("oai-events", LiveWebRtcSession.DATA_CHANNEL_LABEL)

        assertTrue(awaitsInteractionConnected(usesCoreCap = true, liveProvider = "gemini"))
        assertFalse(awaitsInteractionConnected(usesCoreCap = false, liveProvider = "gemini"))
        assertFalse(awaitsInteractionConnected(usesCoreCap = true, liveProvider = "openai"))

        assertTrue(isServerEventsChannel("gemini", "events"))
        assertFalse(isServerEventsChannel("gemini", "other"))
        assertFalse(isServerEventsChannel("openai", "oai-events"))

        assertTrue(sessionEndsOnChannelClose(fromServer = true, otherChannelOpen = true))
        assertTrue(sessionEndsOnChannelClose(fromServer = false, otherChannelOpen = false))
        assertFalse(sessionEndsOnChannelClose(fromServer = false, otherChannelOpen = true))
        assertEquals("Se acabó el cupo del proveedor de voz", quotaMessage())
        assertFalse(shouldSendInteractionCancel(fromServer = true))
        assertTrue(shouldSendInteractionCancel(fromServer = false))
    }

    @Test
    fun `live event disposition detects terminal statuses and error codes`() {
        val completed = liveEventDisposition("""{"type":"interaction.status_update","status":"completed"}""")
        assertTrue(completed.terminal)
        assertFalse(completed.failed)
        assertNull(completed.errorCode)
        assertEquals("error.code=unknown", liveErrorLogLine(liveEventDisposition("""{"type":"interaction.status_update","status":"completed"}""").errorCode))

        val failed = liveEventDisposition("""{"type":"interaction.status_update","status":" failed "}""")
        assertTrue(failed.terminal)
        assertTrue(failed.failed)
        assertEquals("failed", failed.errorCode)

        val cancelled = liveEventDisposition("""{"type":"interaction.status_update","status":"cancelled"}""")
        assertTrue(cancelled.terminal)
        assertFalse(cancelled.failed)

        val reconnecting = liveEventDisposition("""{"type":"interaction.requires_reconnection"}""")
        assertFalse(reconnecting.terminal)
        assertFalse(reconnecting.failed)
        assertNull(reconnecting.errorCode)

        val error = liveEventDisposition("""{"type":"error","error":{"code":" rate_limit "}}""")
        assertTrue(error.terminal)
        assertTrue(error.failed)
        assertEquals("rate_limit", error.errorCode)
        assertEquals("error.code=rate_limit", liveErrorLogLine(liveEventDisposition("""{"type":"error","error":{"code":" rate_limit "}}""").errorCode))

        val blankCode = liveEventDisposition("""{"type":"error","error":{"code":"  "}}""")
        assertNull(blankCode.errorCode)
        val missingError = liveEventDisposition("""{"type":"error"}""")
        assertNull(missingError.errorCode)
        val nonStringCode = liveEventDisposition("""{"type":"error","error":{"code":3}}""")
        assertNull(nonStringCode.errorCode)

        assertTrue(missingError.terminal)
        val closed = liveEventDisposition("""{"type":"session.closed"}""")
        assertTrue(closed.terminal)
    }

    @Test
    fun `cleanup helpers swallow every failure and still run later steps`() {
        var calls = 0
        releaseSessionClose(
            cancel = { calls++; error("cancel") },
            finishFeeder = { calls++; error("feeder") },
            countDownLatch = { calls++; error("latch") },
            releaseWakeLock = { calls++ },
        )
        assertEquals(4, calls)

        assertNull(providerMismatch("gemini", " gemini "))
        assertEquals(
            "El proveedor de la sesión no coincide: se esperaba gemini y Core respondió openai.",
            providerMismatch("gemini", " openai "),
        )
        assertEquals(
            "El proveedor de la sesión no coincide: se esperaba gemini y Core respondió nada.",
            providerMismatch("gemini", null),
        )
        assertEquals(
            "El proveedor de la sesión no coincide: se esperaba gemini y Core respondió nada.",
            providerMismatch("gemini", "   "),
        )
    }

    @Test
    fun `remote playback speaker mute timing`() {
        assertTrue(RemotePlayback.speakerMuted(playResponseAudio = false, liveFrameIndex = 100, unmuteDelayMs = 0))
        assertTrue(RemotePlayback.speakerMuted(playResponseAudio = true, liveFrameIndex = 0, unmuteDelayMs = 100))
        assertTrue(RemotePlayback.speakerMuted(playResponseAudio = true, liveFrameIndex = 1, unmuteDelayMs = 30))
        assertFalse(RemotePlayback.speakerMuted(playResponseAudio = true, liveFrameIndex = 4, unmuteDelayMs = 30))
        assertTrue(RemotePlayback.speakerMuted(playResponseAudio = true, liveFrameIndex = 2, unmuteDelayMs = 20))
        assertFalse(RemotePlayback.speakerMuted(playResponseAudio = true, liveFrameIndex = 2, unmuteDelayMs = 10))
    }

    private fun assertThrowsIllegalArgument(block: () -> Unit) {
        try {
            block()
            throw AssertionError("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
    }
}
