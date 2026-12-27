package app.tsukumo.live.wakeword

import app.tsukumo.live.R
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.WakeWordService
import app.tsukumo.live.escucha.ListeningStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class WakeWordServiceCommandTest : WakeWordServiceTestBase() {
    @Test
    fun `unknown action and null-action intent start listening and return sticky`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            val unknown = h.command(h.intent("accion.desconocida"))
            assertEquals(android.app.Service.START_STICKY, unknown)
            assertTrue(ListeningStatus.isRunning)
            assertEquals(1, h.recordControls.size)

            val nullAction = h.command(h.intent(null))
            assertEquals(android.app.Service.START_STICKY, nullAction)
            assertEquals("ya escuchando no abre otro microfono", 1, h.recordControls.size)
            assertEquals(2, h.startForegroundCalls.size)
        }
    }

    @Test
    fun `null intent without a listening request stops itself instead of restarting`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            val result = h.command(null)
            assertEquals(android.app.Service.START_NOT_STICKY, result)
            assertEquals(1, h.stopSelfCalls.get())
            assertFalse(ListeningStatus.isRunning)
            assertEquals(0, h.recordControls.size)
        }
    }

    @Test
    fun `stop action clears the request and returns not sticky`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            h.start()
            awaitUntil("sesion activa") { ListeningStatus.isRunning }
            val result = h.command(h.intent(WakeWordService.ACTION_STOP))
            assertEquals(android.app.Service.START_NOT_STICKY, result)
            awaitUntil("detenido") { !ListeningStatus.isRunning }
            assertFalse(Settings.listeningRequested(h.service))
            assertEquals(1, h.stopSelfCalls.get())
            assertEquals(1, h.recordControls.single().releaseCalls.get())
        }
    }

    @Test
    fun `close live action without a live session leaves a running detector and returns sticky`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            h.start()
            awaitUntil("sesion activa") { ListeningStatus.isRunning }
            val result = h.command(h.intent(WakeWordService.ACTION_CLOSE_LIVE))
            assertEquals(android.app.Service.START_STICKY, result)
            assertEquals(0, h.liveSessions.size)
            assertTrue(ListeningStatus.isRunning)
        }
    }

    @Test
    fun `restart after kill retries immediately on attempt zero and clears the stopped notice`() {
        WakeWordServiceHarness(
            initialPrefs = mapOf(Settings.KEY_LISTENING_REQUESTED to true),
        ).use { h ->
            h.installCoreLink(loader = { enrolled() })
            h.create()
            val result = h.command(null)
            assertEquals(android.app.Service.START_STICKY, result)
            assertTrue(ListeningStatus.isRunning)
            assertFalse(ListeningStatus.restartPending)
            assertEquals(1, h.recordControls.size)
            assertEquals(1, Settings.restartAttempt(h.service))
            assertEquals(listOf(43, 43), h.cancelledIds)
            assertTrue(h.notifications.any { it.text == h.resourceText(R.string.notification_restarting) })
        }
    }

    @Test
    fun `restart after kill waits with growing delay and resumes when the callback runs`() {
        WakeWordServiceHarness(
            initialPrefs = mapOf(
                Settings.KEY_LISTENING_REQUESTED to true,
                Settings.KEY_RESTART_ATTEMPT to 1,
            ),
        ).use { h ->
            h.create()
            val result = h.command(null)
            assertEquals(android.app.Service.START_STICKY, result)
            assertTrue(ListeningStatus.restartPending)
            assertFalse(ListeningStatus.isRunning)
            assertEquals(2, Settings.restartAttempt(h.service))
            assertEquals(listOf(1_000L), h.handlerDelayed.filter { it.first != 0L }.map { it.first })
            h.runDelayed(1_000L)
            assertTrue(ListeningStatus.isRunning)
            assertFalse(ListeningStatus.restartPending)
            assertEquals(1, h.recordControls.size)

            val stable = h.delayedFor(60_000L)
            assertEquals(1, stable.size)
            stable.single().run()
            assertEquals(0, Settings.restartAttempt(h.service))
        }
    }

    @Test
    fun `restart wait gives up when listening was removed and stops the foreground service`() {
        WakeWordServiceHarness(
            initialPrefs = mapOf(
                Settings.KEY_LISTENING_REQUESTED to true,
                Settings.KEY_RESTART_ATTEMPT to 2,
            ),
        ).use { h ->
            h.create()
            h.command(null)
            assertTrue(ListeningStatus.restartPending)
            assertEquals(listOf(5_000L), h.handlerDelayed.filter { it.first != 0L }.map { it.first })
            Settings.setListeningRequested(h.service, false)
            h.runDelayed(5_000L)
            assertFalse(ListeningStatus.restartPending)
            assertFalse(ListeningStatus.isRunning)
            assertEquals(1, h.stopSelfCalls.get())
            assertEquals(listOf(1), h.stopForegroundCalls)
            assertTrue(
                h.broadcastsOf(WakeWordService.ACTION_STATE)
                    .any { it.extras[WakeWordService.EXTRA_RUNNING] == false },
            )
        }
    }

    @Test
    fun `restart wait does not restart while another owner is active`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            h.start()
            awaitUntil("sesion activa") { ListeningStatus.isRunning }
            h.command(null)
            assertFalse(ListeningStatus.restartPending)
            assertEquals(1, h.recordControls.size)
        }
    }

    @Test
    fun `stop cancels a pending restart wait`() {
        WakeWordServiceHarness(
            initialPrefs = mapOf(
                Settings.KEY_LISTENING_REQUESTED to true,
                Settings.KEY_RESTART_ATTEMPT to 1,
            ),
        ).use { h ->
            h.create()
            h.command(null)
            assertTrue(ListeningStatus.restartPending)
            val result = h.command(h.intent(WakeWordService.ACTION_STOP))
            assertEquals(android.app.Service.START_NOT_STICKY, result)
            assertFalse(ListeningStatus.restartPending)
            assertEquals(0, h.delayedFor(1_000L).size)
            assertFalse(Settings.listeningRequested(h.service))
        }
    }

    @Test
    fun `restart wait callback that starts later does nothing once the service was stopped`() {
        WakeWordServiceHarness(
            initialPrefs = mapOf(
                Settings.KEY_LISTENING_REQUESTED to true,
                Settings.KEY_RESTART_ATTEMPT to 1,
            ),
        ).use { h ->
            h.create()
            h.command(null)
            val delayed = h.handlerDelayed.first { it.first == 1_000L }.second
            h.start(WakeWordService.ACTION_STOP)
            delayed.run()
            assertFalse(ListeningStatus.isRunning)
            assertEquals(0, h.recordControls.size)
            assertEquals(2, h.stopSelfCalls.get())
        }
    }

    @Test
    fun `stable listening timer only clears the counter for the live session`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            h.start()
            awaitUntil("sesion activa") { ListeningStatus.isRunning }
            val stable = h.delayedFor(60_000L).single()
            Settings.setRestartAttempt(h.service, 5)
            Settings.setListeningRequested(h.service, false)
            stable.run()
            assertEquals(5, Settings.restartAttempt(h.service))
            Settings.setRestartAttempt(h.service, 7)
            stable.run()
            assertEquals(7, Settings.restartAttempt(h.service))
            Settings.setListeningRequested(h.service, true)
            h.start(WakeWordService.ACTION_STOP)
        }
    }

    @Test
    fun `threshold change updates the active decision and ignores other keys`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            h.start()
            awaitUntil("sesion activa") { ListeningStatus.isRunning }
            val decision = h.engineControls.single().decision
            assertEquals(Settings.DEFAULT_THRESHOLD, decision.threshold, 0.0001f)
            h.service.onSharedPreferenceChanged(h.prefs, "otra_clave")
            assertEquals(Settings.DEFAULT_THRESHOLD, decision.threshold, 0.0001f)
            h.service.onSharedPreferenceChanged(h.prefs, Settings.KEY_THRESHOLD)
            assertEquals(Settings.DEFAULT_THRESHOLD, decision.threshold, 0.0001f)
            h.prefs.edit().putFloat(Settings.KEY_THRESHOLD, 0.85f).apply()
            assertEquals(0.85f, decision.threshold, 0.0001f)
        }
    }

    @Test
    fun `bind returns null and destroying twice keeps cleanup quiet`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            assertEquals(null, h.service.onBind(h.intent("bind")))
            h.service.onDestroy()
            h.service.onDestroy()
            assertFalse(ListeningStatus.isRunning)
        }
    }

    @Test
    fun `stop waits for a blocked audio thread then lets it finish`() {
        WakeWordServiceHarness().use { h ->
            h.recordSetup = { record -> record.unblockOnStop = false }
            h.create()
            h.start()
            awaitUntil("hilo de audio bloqueado") {
                ListeningStatus.isRunning &&
                    h.recordControls.singleOrNull()?.feed?.blocked?.get() == true
            }
            val record = h.recordControls.single()
            val result = h.command(h.intent(WakeWordService.ACTION_STOP))
            assertEquals(android.app.Service.START_NOT_STICKY, result)
            assertFalse(ListeningStatus.isRunning)
            assertTrue(Thread.getAllStackTraces().keys.any { it.isAlive && it.name == "wake-word" })
            record.feed.stop()
            awaitUntil("hilo de audio termina") {
                Thread.getAllStackTraces().keys.none { it.isAlive && it.name == "wake-word" }
            }
        }
    }


    @Test
    fun `restart callback after destroy does not restart or stop again`() {
        WakeWordServiceHarness(
            initialPrefs = mapOf(
                Settings.KEY_LISTENING_REQUESTED to true,
                Settings.KEY_RESTART_ATTEMPT to 1,
            ),
        ).use { h ->
            h.create()
            h.command(null)
            val delayed = h.handlerDelayed.first { it.first == 1_000L }.second
            h.destroy()
            delayed.run()
            assertFalse(ListeningStatus.isRunning)
            assertFalse(ListeningStatus.restartPending)
            assertEquals(0, h.stopSelfCalls.get())
            assertEquals(0, h.recordControls.size)
        }
    }

    @Test
    fun `restart callback gives up quietly when another detector already owns the microphone`() {
        WakeWordServiceHarness(
            initialPrefs = mapOf(
                Settings.KEY_LISTENING_REQUESTED to true,
                Settings.KEY_RESTART_ATTEMPT to 1,
            ),
        ).use { h ->
            h.create()
            h.command(null)
            val delayed = h.handlerDelayed.first { it.first == 1_000L }.second
            h.start()
            awaitUntil("detector activo") {
                h.recordControls.singleOrNull()?.startCalls?.get() == 1
            }
            delayed.run()
            assertTrue(ListeningStatus.isRunning)
            assertEquals(1, h.recordControls.size)
            assertEquals(0, h.stopSelfCalls.get())
        }
    }

    @Test
    fun `live state alone makes restartAfterKill skip and keeps the service sticky`() {
        WakeWordServiceHarness().use { h ->
            h.configureCoreDetection()
            h.liveRun = { liveResult(detectorStopped = false) }
            h.create()
            h.start()
            awaitUntil("sesion sin resetear estado") {
                h.liveSessions.size == 1 &&
                    h.liveRunFinished.get() == h.liveSessions.size &&
                    Thread.getAllStackTraces().keys.none {
                        it.isAlive && it.name == "webrtc-session"
                    }
            }
            h.start(WakeWordService.ACTION_STOP)
            awaitUntil("detector detenido") {
                h.recordControls[0].releaseCalls.get() == 1
            }
            Settings.setListeningRequested(h.service, true)
            val command = h.command(null)
            assertEquals(android.app.Service.START_STICKY, command)
            assertEquals(1, h.startForegroundCalls.size)
            assertEquals(1, h.recordControls.size)
            h.liveSessions.single().stateMachine.resetToIdle("fin")
        }
    }

    @Test
    fun `threshold change with no active session does not fail`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            h.prefs.edit().putFloat(Settings.KEY_THRESHOLD, 0.87f).apply()
            h.service.onSharedPreferenceChanged(h.prefs, Settings.KEY_THRESHOLD)
            assertEquals(0.87f, Settings.threshold(h.service), 0.0001f)
            assertFalse(ListeningStatus.isRunning)
            assertTrue(h.recordControls.isEmpty())
        }
    }

    @Test
    fun `stable timer after an audio error does not clear the restart counter`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            h.start()
            awaitUntil("sesion activa") {
                ListeningStatus.isRunning && h.recordControls.singleOrNull()?.startCalls?.get() == 1
            }
            val stable = h.delayedFor(60_000L).single()
            Settings.setRestartAttempt(h.service, 4)
            h.recordControls.single().feed.push(ReadFeed.Step.Return(0))
            awaitUntil("sesion detenida por error") {
                !ListeningStatus.isRunning && h.recordControls.single().releaseCalls.get() == 1
            }
            stable.run()
            assertFalse(ListeningStatus.isRunning)
            assertEquals(1, h.recordControls.single().releaseCalls.get())
            assertEquals(4, Settings.restartAttempt(h.service))
        }
    }

    @Test
    fun `stopIfListeningNoLongerApplies returns while a detector is still installed`() {
        WakeWordServiceHarness(
            initialPrefs = mapOf(
                Settings.KEY_LISTENING_REQUESTED to true,
                Settings.KEY_RESTART_ATTEMPT to 1,
            ),
        ).use { h ->
            h.create()
            h.command(null)
            val delayed = h.handlerDelayed.first { it.first == 1_000L }.second
            h.start()
            awaitUntil("detector activo") {
                h.recordControls.singleOrNull()?.startCalls?.get() == 1
            }
            Settings.setListeningRequested(h.service, false)
            delayed.run()
            assertEquals(0, h.stopSelfCalls.get())
            assertTrue(ListeningStatus.isRunning)
        }
    }

    @Test
    fun `listening request set while starting can be observed by reentrant start`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            val reentered = AtomicBoolean(false)
            h.prefs.onChanged = { key ->
                if (key == Settings.KEY_LISTENING_REQUESTED &&
                    reentered.compareAndSet(false, true)
                ) {
                    h.start()
                }
            }
            val result = h.command(h.intent(null))
            assertEquals(android.app.Service.START_STICKY, result)
            assertEquals(1, h.recordControls.size)
            awaitUntil("audio loop arranca") {
                h.recordControls.single().startCalls.get() == 1
            }
            assertTrue(ListeningStatus.isRunning)
        }
    }

    @Test
    fun `action strings with colliding hashes fall through as unknown actions`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            h.start()
            awaitUntil("sesion activa") {
                ListeningStatus.isRunning && h.recordControls.singleOrNull()?.startCalls?.get() == 1
            }
            val stopCollision = "vkrlvv\u441e\u0011"
            val closeCollision = "krfygh\ueb03\u001b"
            assertEquals(
                android.app.Service.START_STICKY,
                h.command(h.intent(stopCollision)),
            )
            assertEquals(
                android.app.Service.START_STICKY,
                h.command(h.intent(closeCollision)),
            )
            assertEquals(1, h.recordControls.size)
            assertEquals(3, h.startForegroundCalls.size)
        }
    }

    @Test
    fun `stable timer firing during destroy does not clear the restart counter`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            h.start()
            awaitUntil("sesion activa") {
                ListeningStatus.isRunning && h.recordControls.singleOrNull()?.startCalls?.get() == 1
            }
            val stable = h.delayedFor(60_000L).single()
            Settings.setRestartAttempt(h.service, 5)
            val fired = AtomicBoolean(false)
            h.onRemoveCallbacks = {
                if (fired.compareAndSet(false, true)) stable.run()
            }
            h.destroy()
            h.onRemoveCallbacks = null
            assertFalse(ListeningStatus.isRunning)
            assertEquals(5, Settings.restartAttempt(h.service))
        }
    }
}
