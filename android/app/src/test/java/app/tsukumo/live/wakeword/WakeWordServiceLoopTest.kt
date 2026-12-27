package app.tsukumo.live.wakeword

import app.tsukumo.live.R
import app.tsukumo.live.WakeWordService
import app.tsukumo.live.escucha.ListeningStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordServiceLoopTest : WakeWordServiceTestBase() {
    private fun assertStoppedByError(h: WakeWordServiceHarness, record: RecordControl) {
        // Tras stopSelf() el hilo de audio aún publica el estado y sale: hay
        // que esperar a que muera antes de mirar lo que deja.
        awaitUntil("loop detiene servicio y su hilo termina") {
            !ListeningStatus.isRunning && h.stopSelfCalls.get() == 1 &&
                Thread.getAllStackTraces().keys.none { it.isAlive && it.name == "wake-word" }
        }
        assertTrue(h.notifications.any { it.text == h.resourceText(R.string.notification_stopped) })
        assertEquals(listOf(1), h.stopForegroundCalls)
        assertTrue(
            h.broadcastsOf(WakeWordService.ACTION_STATE)
                .any { it.extras[WakeWordService.EXTRA_RUNNING] == false },
        )
        assertEquals(1, record.releaseCalls.get())
        assertEquals(1, h.engineControls.single().closeCalls.get())
        assertEquals(1, h.toneControls.single().releaseCalls.get())
    }

    @Test
    fun `audio read returning zero stops the loop and releases once`() {
        WakeWordServiceHarness().use { h ->
            h.recordSetup = { it.feed.push(ReadFeed.Step.Return(0)) }
            h.create()
            h.start()
            awaitUntil("sesion creada") { h.recordControls.size == 1 }
            assertStoppedByError(h, h.recordControls.single())
        }
    }

    @Test
    fun `audio read returning a negative error stops the loop and releases once`() {
        WakeWordServiceHarness().use { h ->
            h.recordSetup = { it.feed.push(ReadFeed.Step.Return(-6)) }
            h.create()
            h.start()
            awaitUntil("sesion creada") { h.recordControls.size == 1 }
            assertStoppedByError(h, h.recordControls.single())
        }
    }

    @Test
    fun `audio read throwing stops the loop and releases once`() {
        WakeWordServiceHarness().use { h ->
            h.recordSetup = { it.feed.push(ReadFeed.Step.Fail(IllegalStateException("microfono")) ) }
            h.create()
            h.start()
            awaitUntil("sesion creada") { h.recordControls.size == 1 }
            assertStoppedByError(h, h.recordControls.single())
        }
    }

    @Test
    fun `startRecording failure stops the service and releases once`() {
        WakeWordServiceHarness().use { h ->
            h.recordSetup = { it.startError = IllegalStateException("no arranca") }
            h.create()
            h.start()
            awaitUntil("sesion creada") { h.recordControls.size == 1 }
            assertStoppedByError(h, h.recordControls.single())
        }
    }

    @Test
    fun `record not reporting recording state stops the service and releases once`() {
        WakeWordServiceHarness().use { h ->
            h.recordSetup = { it.reportRecording = false }
            h.create()
            h.start()
            awaitUntil("sesion creada") { h.recordControls.size == 1 }
            assertStoppedByError(h, h.recordControls.single())
        }
    }

    @Test
    fun `engine exception stops the loop and releases once`() {
        WakeWordServiceHarness().use { h ->
            h.recordSetup = { it.feed.pushPcm(2560) }
            h.engineSetup = { it.processError = IllegalStateException("modelo") }
            h.create()
            h.start()
            awaitUntil("sesion creada") { h.recordControls.size == 1 }
            assertStoppedByError(h, h.recordControls.single())
        }
    }

    @Test
    fun `release errors during failed teardown are swallowed and the loop still ends`() {
        WakeWordServiceHarness().use { h ->
            h.recordSetup = {
                it.feed.push(ReadFeed.Step.Return(0))
                it.stopError = IllegalStateException("stop")
                it.releaseError = IllegalStateException("release")
            }
            h.engineSetup = { it.closeError = IllegalStateException("close") }
            h.toneSetup = { it.releaseError = IllegalStateException("tone") }
            h.create()
            h.start()
            awaitUntil("sesion creada") { h.recordControls.size == 1 }
            val record = h.recordControls.single()
            awaitUntil("servicio detenido") { !ListeningStatus.isRunning && h.stopSelfCalls.get() == 1 }
            assertEquals(1, record.stopCalls.get())
            assertEquals(1, record.releaseCalls.get())
            assertEquals(1, h.engineControls.single().closeCalls.get())
            assertEquals(1, h.toneControls.single().releaseCalls.get())
        }
    }

    @Test
    fun `cross-thread stop ends the loop without the error stop path`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            h.start()
            awaitUntil("audio loop arranca") { h.recordControls.singleOrNull()?.startCalls?.get() == 1 }
            h.start(WakeWordService.ACTION_STOP)
            awaitUntil("loop termina") {
                !ListeningStatus.isRunning &&
                    h.recordControls.single().releaseCalls.get() == 1 &&
                    h.broadcastsOf(WakeWordService.ACTION_STATE)
                        .any { it.extras[WakeWordService.EXTRA_RUNNING] == false }
            }
            assertFalse(h.notifications.any { it.text == h.resourceText(R.string.notification_stopped) })
            assertTrue(h.stopForegroundCalls.isEmpty())
            assertTrue(h.broadcastsOf(WakeWordService.ACTION_STATE).any { it.extras[WakeWordService.EXTRA_RUNNING] == false })
        }
    }

    @Test
    fun `null action intent after a live kill uses the restart path and starts listening`() {
        WakeWordServiceHarness(
            initialPrefs = mapOf(app.tsukumo.live.ajustes.Settings.KEY_LISTENING_REQUESTED to true),
        ).use { h ->
            h.installCoreLink(loader = { enrolled() })
            h.create()
            val result = h.command(h.intent(null))
            assertEquals(android.app.Service.START_STICKY, result)
            assertTrue(ListeningStatus.isRunning)
            assertEquals(1, h.recordControls.size)
        }
    }

    @Test
    fun `unknown action while a detector exists keeps the session and returns sticky`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            h.start()
            awaitUntil("audio loop arranca") { h.recordControls.singleOrNull()?.startCalls?.get() == 1 }
            val result = h.command(h.intent("otra"))
            assertEquals(android.app.Service.START_STICKY, result)
            assertEquals(1, h.recordControls.size)
            assertEquals(1, h.engineControls.size)
        }
    }

    @Test
    fun `finish skips releasing a wake lock the session no longer holds`() {
        WakeWordServiceHarness().use { h ->
            h.recordSetup = { it.feed.pushPcm(2560) }
            h.create()
            h.start()
            awaitUntil("sesion activa") {
                ListeningStatus.isRunning && h.recordControls.singleOrNull()?.startCalls?.get() == 1
            }
            h.wakeLockHeldValue = false
            h.start(WakeWordService.ACTION_STOP)
            awaitUntil("sesion liberada") {
                !ListeningStatus.isRunning && h.recordControls.single().releaseCalls.get() == 1
            }
            assertEquals(1, h.recordControls.single().releaseCalls.get())
            assertEquals(0, h.wakeLockReleases.single().get())
        }
    }
}
