package app.tsukumo.live.webrtc

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito
import org.webrtc.PeerConnection
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Fija el resultado que devuelve la sesión según cómo termina [LiveWebRtcSession.run]. */
class LiveSessionOutcomeTest {
    private val host = LiveWebRtcSessionJvmTest()

    /** Cada escritura en el reporte, en orden; en la JVM el `JSONObject` final va simulado. */
    private val puts = CopyOnWriteArrayList<Pair<String, Any?>>()

    private fun rig() = host.Rig(
        config = host.baseConfig(),
        signaling = LiveWebRtcSessionJvmTest.FakeSignaling(usesCore = true),
    ).apply {
        setup()
        sessionThreadMocks = {
            listOf(
                Mockito.mockConstruction(SessionReport::class.java) { mock, _ ->
                    Mockito.doAnswer {
                        puts += it.getArgument<String>(0) to it.getArgument<Any?>(1)
                        null
                    }.`when`(mock).put(anyString(), any())
                    Mockito.`when`(mock.snapshot()).thenAnswer { JSONObject() }
                },
            )
        }
    }

    private fun LiveWebRtcSessionJvmTest.Rig.check(
        ok: Boolean,
        error: String?,
        ended: String?,
        finalStatus: String,
    ) {
        val result = awaitRun()
        assertEquals(result.error, ok, result.ok)
        assertEquals(error, result.error)
        val verdict = puts.filter { it.first in setOf("ok", "ended", "error") }
        assertEquals(
            listOfNotNull("ok" to ok, ended?.let { "ended" to it }, error?.let { "error" to it }),
            verdict,
        )
        assertEquals(puts.first { it.first == "session_id" }.second, result.sessionId)
        // El cierre corre en otro hilo y puede anunciar una fase de audio después.
        assertEquals(listOf(finalStatus), statuses.filter { "WebRTC " in it || it.startsWith("Error") }.drop(1))
    }

    @Test(timeout = 10_000)
    fun `a session that runs to the end is reported as completed`() {
        val rig = rig()
        try {
            rig.start()
            rig.completeWithOneFrame()
            val result = rig.awaitRun()
            assertTrue(result.detectorStopped)
            rig.check(
                ok = true,
                error = null,
                ended = null,
                finalStatus = "Sesion WebRTC completada (session=${result.sessionId})",
            )
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 10_000)
    fun `a session closed before connecting ends without error`() {
        val rig = rig()
        try {
            rig.connectedOnRemote = false
            val session = rig.start()
            waitFor { rig.states.contains(LiveSessionStateMachine.State.CONNECTING) }
            session.close()
            rig.check(
                ok = true,
                error = null,
                ended = "sesion cerrada",
                finalStatus = "Sesion WebRTC cerrada",
            )
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 10_000)
    fun `a failure after the answer keeps the session id and fails the state`() {
        val rig = rig()
        try {
            rig.setRemoteFailureMessage = "sin respuesta"
            rig.start()
            val result = rig.awaitRun()
            assertFalse(result.ok)
            assertTrue(result.error, result.error!!.startsWith("IllegalStateException: "))
            assertTrue(rig.states.contains(LiveSessionStateMachine.State.FAILED))
            rig.check(
                ok = false,
                error = result.error,
                ended = null,
                finalStatus = "Error WebRTC: ${result.error!!.substringAfter(": ")}",
            )
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 15_000)
    fun `a peer connection disconnect that does not recover names its source`() {
        val rig = rig()
        try {
            rig.remoteConnectAction = { observer ->
                observer.onConnectionChange(PeerConnection.PeerConnectionState.CONNECTED)
            }
            rig.start()
            assertTrue(rig.awaitRunning())
            rig.observerRef.get()!!.onConnectionChange(PeerConnection.PeerConnectionState.DISCONNECTED)
            val result = rig.awaitRun(10)
            assertFalse(result.ok)
            assertTrue(result.error, result.error!!.contains("PeerConnection DISCONNECTED sin recuperar"))
        } finally {
            rig.close()
        }
    }

    private fun LiveWebRtcSessionJvmTest.Rig.awaitRun(timeoutSeconds: Long = 8): LiveWebRtcSession.SessionResult {
        assertTrue("la sesion no termino: $states $statuses", done.await(timeoutSeconds, TimeUnit.SECONDS))
        return result.get() ?: throw AssertionError("sin resultado", launchError.get())
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!condition() && System.nanoTime() < deadline) Thread.onSpinWait()
        assertTrue(condition())
    }
}
