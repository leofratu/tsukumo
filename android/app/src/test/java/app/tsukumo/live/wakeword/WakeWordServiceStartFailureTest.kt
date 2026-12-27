package app.tsukumo.live.wakeword

import app.tsukumo.live.R
import app.tsukumo.live.WakeWordService
import app.tsukumo.live.escucha.ListeningStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class WakeWordServiceStartFailureTest : WakeWordServiceTestBase() {
    private val stopForegroundRemove = 1

    @Test
    fun `missing microphone permission settles the foreground debt, posts the notice and stops`() {
        WakeWordServiceHarness().use { h ->
            h.micGranted = false
            h.create()
            val result = h.start()
            assertEquals(android.app.Service.START_NOT_STICKY, result)
            assertEquals(1, h.startForegroundCalls.size)
            assertEquals(listOf(stopForegroundRemove), h.stopForegroundCalls)
            assertEquals(1, h.stopSelfCalls.get())
            assertTrue(h.notifyCalls.any { it.first == 43 })
            assertTrue(h.notifications.any { it.text == h.resourceText(R.string.notification_permission_missing) })
            assertTrue(
                h.broadcastsOf(WakeWordService.ACTION_STATE)
                    .any { it.extras[WakeWordService.EXTRA_RUNNING] == false },
            )
            assertEquals(0, h.recordControls.size)
            assertFalse(ListeningStatus.isRunning)
        }
    }

    @Test
    fun `missing permission still stops when the permission notice cannot be posted`() {
        WakeWordServiceHarness().use { h ->
            h.micGranted = false
            h.create()
            h.notificationChannelError = RuntimeException("sin canal")
            val result = h.start()
            assertEquals(android.app.Service.START_NOT_STICKY, result)
            assertEquals(1, h.stopSelfCalls.get())
            assertEquals(1, h.startForegroundCalls.size)
            assertEquals(listOf(stopForegroundRemove), h.stopForegroundCalls)
        }
    }

    @Test
    fun `missing permission still stops when settling the foreground debt is refused`() {
        WakeWordServiceHarness().use { h ->
            h.micGranted = false
            h.create()
            h.refuseStartForeground = { RuntimeException("denegado") }
            val result = h.start()
            assertEquals(android.app.Service.START_NOT_STICKY, result)
            assertEquals(1, h.startForegroundCalls.size)
            assertEquals(listOf(stopForegroundRemove), h.stopForegroundCalls)
            assertEquals(1, h.stopSelfCalls.get())
            assertTrue(
                h.broadcastsOf(WakeWordService.ACTION_STATE)
                    .any { it.extras[WakeWordService.EXTRA_RUNNING] == false },
            )
        }
    }

    @Test
    fun `refused startForeground posts the stopped notice and stops without opening resources`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            h.refuseStartForeground = { RuntimeException("sin foreground") }
            val result = h.start()
            assertEquals(android.app.Service.START_NOT_STICKY, result)
            assertEquals(1, h.startForegroundCalls.size)
            assertTrue(h.stopForegroundCalls.isEmpty())
            assertEquals(1, h.stopSelfCalls.get())
            assertTrue(h.notifications.any { it.text == h.resourceText(R.string.notification_stopped) })
            assertTrue(h.notifyCalls.any { it.first == 43 })
            assertTrue(
                h.broadcastsOf(WakeWordService.ACTION_STATE)
                    .any { it.extras[WakeWordService.EXTRA_RUNNING] == false },
            )
            assertEquals(0, h.engineControls.size)
            assertEquals(0, h.recordControls.size)
        }
    }

    @Test
    fun `engine construction failure releases the foreground slot`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            h.engineConstructionError = RuntimeException("modelo roto")
            val result = h.start()
            assertEquals(android.app.Service.START_NOT_STICKY, result)
            assertEquals(1, h.startForegroundCalls.size)
            assertEquals(listOf(stopForegroundRemove), h.stopForegroundCalls)
            assertEquals(1, h.stopSelfCalls.get())
            assertTrue(h.notifications.any { it.text == h.resourceText(R.string.notification_stopped) })
            assertEquals(0, h.recordControls.size)
            assertTrue(
                h.broadcastsOf(WakeWordService.ACTION_STATE)
                    .any { it.extras[WakeWordService.EXTRA_RUNNING] == false },
            )
        }
    }

    @Test
    fun `missing acknowledgement keeps listening without a tone`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            h.wakeAckConstructionError = RuntimeException("sin audio")
            h.start()
            awaitUntil("sesion activa sin acuse") {
                ListeningStatus.isRunning && h.recordControls.singleOrNull()?.startCalls?.get() == 1
            }
            assertEquals(0, h.toneControls.size)
            assertEquals(1, h.engineControls.size)
        }
    }

    @Test
    fun `audio record construction failure releases engine and tone once`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            h.recordConstructionError = RuntimeException("sin microfono")
            val result = h.start()
            assertEquals(android.app.Service.START_NOT_STICKY, result)
            assertEquals(1, h.engineControls.single().closeCalls.get())
            assertEquals(1, h.toneControls.single().releaseCalls.get())
            assertEquals(1, h.stopSelfCalls.get())
            assertEquals(listOf(stopForegroundRemove), h.stopForegroundCalls)
            assertTrue(
                h.broadcastsOf(WakeWordService.ACTION_STATE)
                    .any { it.extras[WakeWordService.EXTRA_RUNNING] == false },
            )
        }
    }

    @Test
    fun `audio record failure with no acknowledgement still releases the engine once`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            h.wakeAckConstructionError = RuntimeException("sin acuse")
            h.recordConstructionError = RuntimeException("sin microfono")
            val result = h.start()
            assertEquals(android.app.Service.START_NOT_STICKY, result)
            assertEquals(1, h.engineControls.single().closeCalls.get())
            assertTrue(h.toneControls.isEmpty())
            assertEquals(1, h.stopSelfCalls.get())
        }
    }

    @Test
    fun `uninitialised audio record releases record engine and tone once`() {
        WakeWordServiceHarness().use { h ->
            h.recordSetup = { it.initialized = false }
            h.create()
            val result = h.start()
            assertEquals(android.app.Service.START_NOT_STICKY, result)
            val record = h.recordControls.single()
            assertEquals(1, record.releaseCalls.get())
            assertEquals(0, record.startCalls.get())
            assertEquals(1, h.engineControls.single().closeCalls.get())
            assertEquals(1, h.toneControls.single().releaseCalls.get())
            assertEquals(1, h.stopSelfCalls.get())
        }
    }

    @Test
    fun `wake lock creation failure releases record engine and tone once`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            h.newWakeLockError = RuntimeException("sin wakelock")
            val result = h.start()
            assertEquals(android.app.Service.START_NOT_STICKY, result)
            val record = h.recordControls.single()
            assertEquals(1, record.releaseCalls.get())
            assertEquals(1, h.engineControls.single().closeCalls.get())
            assertEquals(1, h.toneControls.single().releaseCalls.get())
            assertEquals(0, h.wakeLocks.size)
            assertEquals(1, h.stopSelfCalls.get())
        }
    }

    @Test
    fun `wake lock acquire failure releases record engine and tone once`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            h.wakeLockAcquireError = RuntimeException("sin bateria")
            val result = h.start()
            assertEquals(android.app.Service.START_NOT_STICKY, result)
            assertEquals(1, h.recordControls.single().releaseCalls.get())
            assertEquals(1, h.engineControls.single().closeCalls.get())
            assertEquals(1, h.toneControls.single().releaseCalls.get())
            assertTrue(h.wakeLockReleases.single().get() == 0)
            assertEquals(1, h.stopSelfCalls.get())
        }
    }

    @Test
    fun `a session that loses the installation race releases everything it built once`() {
        WakeWordServiceHarness().use { h ->
            val reentered = AtomicBoolean(false)
            h.newWakeLockHook = {
                if (reentered.compareAndSet(false, true)) h.start()
            }
            h.create()
            h.start()
            awaitUntil("segunda sesion activa") {
                ListeningStatus.isRunning && h.recordControls.size == 2 &&
                    h.recordControls[1].startCalls.get() == 1
            }
            assertEquals(2, h.engineControls.size)
            assertEquals(2, h.toneControls.size)
            val discarded = 0
            assertEquals(1, h.recordControls[discarded].releaseCalls.get())
            assertEquals(1, h.engineControls[discarded].closeCalls.get())
            assertEquals(1, h.toneControls[discarded].releaseCalls.get())
            assertEquals(listOf(0, 1), h.wakeLockReleases.map { it.get() }.sorted())
            assertEquals(0, h.recordControls[discarded].startCalls.get())
            assertEquals(1, h.recordControls[1].startCalls.get())
        }
    }

    @Test
    fun `worker start failure tears the session down and stops the service`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            h.threadStartFailure = RuntimeException("sin hilo")
            val result = h.start()
            assertEquals(android.app.Service.START_NOT_STICKY, result)
            val record = h.recordControls.single()
            assertEquals(1, record.stopCalls.get())
            assertEquals(1, record.releaseCalls.get())
            assertEquals(1, h.engineControls.single().closeCalls.get())
            assertEquals(1, h.toneControls.single().releaseCalls.get())
            assertEquals(1, h.wakeLockReleases.single().get())
            assertEquals(1, h.stopSelfCalls.get())
            assertEquals(listOf(stopForegroundRemove), h.stopForegroundCalls)
            assertTrue(h.notifications.any { it.text == h.resourceText(R.string.notification_stopped) })
            assertFalse(ListeningStatus.isRunning)
        }
    }

    @Test
    fun `starting again while already listening ignores the duplicate without building resources`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            h.start()
            awaitUntil("sesion activa") { ListeningStatus.isRunning && h.recordControls.size == 1 }
            val result = h.start()
            assertEquals(android.app.Service.START_STICKY, result)
            assertEquals(1, h.recordControls.size)
            assertEquals(1, h.engineControls.size)
            assertEquals(1, h.toneControls.size)
            assertEquals(2, h.startForegroundCalls.size)
            assertEquals(0, h.stopSelfCalls.get())
        }
    }

    @Test
    fun `restart foreground refusal posts the stopped notice and stops`() {
        WakeWordServiceHarness(
            initialPrefs = mapOf(
                app.tsukumo.live.ajustes.Settings.KEY_LISTENING_REQUESTED to true,
                app.tsukumo.live.ajustes.Settings.KEY_RESTART_ATTEMPT to 1,
            ),
        ).use { h ->
            h.create()
            h.refuseStartForeground = { RuntimeException("denegado") }
            val result = h.command(null)
            assertEquals(android.app.Service.START_NOT_STICKY, result)
            assertFalse(ListeningStatus.restartPending)
            assertEquals(1, h.stopSelfCalls.get())
            assertTrue(h.notifications.any { it.text == h.resourceText(R.string.notification_stopped) })
            assertTrue(
                h.broadcastsOf(WakeWordService.ACTION_STATE)
                    .any { it.extras[WakeWordService.EXTRA_RUNNING] == false },
            )
        }
    }


    @Test
    fun `uninitialised record with missing tone releases the engine once`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            h.recordSetup = { it.initialized = false }
            h.wakeAckConstructionError = RuntimeException("sin acuse")
            val result = h.start()
            assertEquals(android.app.Service.START_NOT_STICKY, result)
            assertEquals(1, h.recordControls.single().releaseCalls.get())
            assertEquals(1, h.engineControls.single().closeCalls.get())
            assertTrue(h.toneControls.isEmpty())
        }
    }

    @Test
    fun `wake lock creation failure with missing tone releases the engine once`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            h.wakeAckConstructionError = RuntimeException("sin acuse")
            h.newWakeLockError = RuntimeException("sin wakelock")
            val result = h.start()
            assertEquals(android.app.Service.START_NOT_STICKY, result)
            assertEquals(1, h.recordControls.single().releaseCalls.get())
            assertEquals(1, h.engineControls.single().closeCalls.get())
            assertTrue(h.toneControls.isEmpty())
        }
    }

    @Test
    fun `installation race with no tone and an unheld lock skips releasing the lock`() {
        WakeWordServiceHarness().use { h ->
            val reentered = AtomicBoolean(false)
            h.wakeAckConstructionError = RuntimeException("sin acuse")
            h.wakeLockHeldValue = false
            h.newWakeLockHook = {
                if (reentered.compareAndSet(false, true)) h.start()
            }
            h.create()
            h.start()
            awaitUntil("segunda sesion activa") {
                ListeningStatus.isRunning && h.recordControls.size == 2 &&
                    h.recordControls[1].startCalls.get() == 1
            }
            assertEquals(1, h.recordControls[0].releaseCalls.get())
            assertEquals(1, h.engineControls[0].closeCalls.get())
            assertTrue(h.toneControls.isEmpty())
            assertEquals(listOf(0, 0), h.wakeLockReleases.map { it.get() })
        }
    }
}
