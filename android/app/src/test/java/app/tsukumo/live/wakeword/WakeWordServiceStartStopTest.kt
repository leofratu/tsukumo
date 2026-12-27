package app.tsukumo.live.wakeword

import app.tsukumo.live.R
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.WakeWordService
import app.tsukumo.live.escucha.ListeningStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test

class WakeWordServiceStartStopTest : WakeWordServiceTestBase() {
    @Test
    fun `starts listening with a session and stops cleanly`() {
        WakeWordServiceHarness().use { h ->
            h.recordSetup = { record -> record.feed.pushReads(3, 2560) }
            h.create()
            h.start()
            awaitUntil("sesion activa") { ListeningStatus.isRunning }
            val record = h.recordControls.single()
            awaitUntil("audio loop arranca") { record.startCalls.get() == 1 }
            assertNotNull(
                h.broadcastsOf(WakeWordService.ACTION_STATE)
                    .firstOrNull { it.extras[WakeWordService.EXTRA_RUNNING] == true },
            )
            assertEquals(1, h.startForegroundCalls.size)
            assertEquals(42, h.startForegroundCalls.single().first)
            assertEquals(R.drawable.ic_stat_lantern, h.notifications.first().smallIcon)
            assertEquals(h.resourceText(R.string.notification_title), h.notifications.first().title)
            assertEquals(h.resourceText(R.string.core_missing_notice), h.notifications.first().text)
            h.start(WakeWordService.ACTION_STOP)
            awaitUntil("servicio detenido") { !ListeningStatus.isRunning }
            assertEquals(2, record.stopCalls.get())
            assertEquals(1, record.releaseCalls.get())
            assertFalse(Settings.listeningRequested(h.service))
        }
    }
}
