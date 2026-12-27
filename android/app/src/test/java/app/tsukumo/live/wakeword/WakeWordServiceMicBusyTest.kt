package app.tsukumo.live.wakeword

import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.WakeWordService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Cada entrada al micrófono respeta al dueño que ya lo tiene. */
class WakeWordServiceMicBusyTest : WakeWordServiceTestBase() {
    private val restartWaiting = mapOf(
        Settings.KEY_LISTENING_REQUESTED to true,
        Settings.KEY_RESTART_ATTEMPT to 1,
    )

    private fun WakeWordServiceHarness.awaitDetector() = awaitUntil("detector activo") {
        recordControls.singleOrNull()?.startCalls?.get() == 1
    }

    /** Deja la sesión en vivo sin detector ni entrega, con el estado sin volver a IDLE. */
    private fun WakeWordServiceHarness.leaveLiveStateWithoutOwner() {
        configureCoreDetection()
        liveRun = { liveResult(detectorStopped = false) }
        create()
        start()
        awaitUntil("sesion sin reset") {
            liveSessions.size == 1 &&
                liveRunFinished.get() == liveSessions.size &&
                Thread.getAllStackTraces().keys.none {
                    it.isAlive && it.name == "webrtc-session"
                }
        }
        start(WakeWordService.ACTION_STOP)
        awaitUntil("detector detenido") { recordControls[0].releaseCalls.get() == 1 }
    }

    @Test
    fun `delayed restart does not start over an installed detector`() {
        WakeWordServiceHarness(initialPrefs = restartWaiting).use { h ->
            h.create()
            h.command(null)
            val delayed = h.handlerDelayed.first { it.first == 1_000L }.second
            h.start()
            h.awaitDetector()
            val foreground = h.startForegroundCalls.size
            delayed.run()
            assertEquals(foreground, h.startForegroundCalls.size)
        }
    }

    @Test
    fun `delayed restart does not start while the live state is active`() {
        WakeWordServiceHarness(initialPrefs = restartWaiting).use { h ->
            h.leaveLiveStateWithoutOwner()
            val session = h.liveSessions.single()
            session.stateMachine.resetToIdle("fin")
            Settings.setListeningRequested(h.service, true)
            Settings.setRestartAttempt(h.service, 1)
            h.command(null)
            val delayed = h.handlerDelayed.last { it.first == 1_000L }.second
            session.stateMachine.tryBeginTrigger("manual")
            val foreground = h.startForegroundCalls.size
            delayed.run()
            assertEquals(foreground, h.startForegroundCalls.size)
            session.stateMachine.resetToIdle("fin manual")
        }
    }

    @Test
    fun `restart after kill leaves an installed detector alone`() {
        WakeWordServiceHarness(initialPrefs = restartWaiting).use { h ->
            h.create()
            h.start()
            h.awaitDetector()
            val foreground = h.startForegroundCalls.size
            val attempt = Settings.restartAttempt(h.service)
            h.command(null)
            assertEquals(foreground, h.startForegroundCalls.size)
            assertEquals(attempt, Settings.restartAttempt(h.service))
        }
    }

    @Test
    fun `start over an installed detector does not rewrite the listening request`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            h.start()
            h.awaitDetector()
            Settings.setListeningRequested(h.service, false)
            h.start()
            assertFalse(Settings.listeningRequested(h.service))
        }
    }

    @Test
    fun `idle resume does not call start while the live state is active again`() {
        WakeWordServiceHarness().use { h ->
            h.leaveLiveStateWithoutOwner()
            h.start()
            val session = h.liveSessions.single()
            session.stateMachine.resetToIdle("fin")
            session.stateMachine.tryBeginTrigger("manual")
            val foreground = h.startForegroundCalls.size
            h.runPosted()
            assertEquals(foreground, h.startForegroundCalls.size)
            session.stateMachine.resetToIdle("fin manual")
        }
    }
}
