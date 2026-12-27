package app.tsukumo.live

import android.view.View
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.core.CoreLink
import app.tsukumo.live.escucha.ListeningStatus
import app.tsukumo.live.reminders.ReminderRuntime
import app.tsukumo.live.wakeword.WakeWordServiceHarness
import app.tsukumo.live.wakeword.awaitUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

class MainActivityListeningStateJvmTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun warmUpHarnesses() {
            MainActivityJvmHarness().use { it.create() }
            WakeWordServiceHarness().use { it.create() }
        }
    }

    @After
    fun restoreGlobals() {
        runCatching { ReminderRuntime.stopPolling() }
        CoreLink.resetForTest()
    }

    @Test
    fun `running service shows listening and the stop button stops it`() {
        WakeWordServiceHarness().use { service ->
            service.create()
            service.start()
            awaitUntil("servicio escuchando") {
                ListeningStatus.isRunning &&
                    service.recordControls.singleOrNull()?.startCalls?.get() == 1
            }
            MainActivityJvmHarness(mapOf(Settings.KEY_LISTENING_REQUESTED to true)).use { h ->
                h.launch()

                assertTrue(h.hasText(h.string(R.string.listening)))
                assertFalse(h.hasText(h.string(R.string.stopped)))
                h.button(h.string(R.string.stop))
                val resume = h.textView(h.string(R.string.resume_pending))
                assertEquals(View.GONE, h.state(resume).visibility)
                val cancel = h.button(h.string(R.string.cancel_resume))
                assertEquals(View.GONE, h.state(cancel).visibility)

                h.clickButton(h.string(R.string.stop))

                assertTrue(h.hasText(h.string(R.string.stopped)))
                assertFalse(h.hasText(h.string(R.string.listening)))
                h.button(h.string(R.string.start))
                val intent = h.startedServices.single()
                assertEquals(WakeWordService.ACTION_STOP, service.intents.of(intent).action)
            }
        }
    }

    @Test
    fun `pending restart shows resuming and keeps the pending resume controls`() {
        WakeWordServiceHarness(
            initialPrefs = mapOf(
                Settings.KEY_LISTENING_REQUESTED to true,
                Settings.KEY_RESTART_ATTEMPT to 1,
            ),
        ).use { service ->
            service.create()
            service.command(null)
            assertTrue(ListeningStatus.restartPending)
            assertFalse(ListeningStatus.isRunning)
            MainActivityJvmHarness(mapOf(Settings.KEY_LISTENING_REQUESTED to true)).use { h ->
                h.launch()

                assertTrue(h.hasText(h.string(R.string.resuming)))
                assertFalse(h.hasText(h.string(R.string.listening)))
                assertFalse(h.hasText(h.string(R.string.stopped)))
                h.button(h.string(R.string.start))
                val resume = h.textView(h.string(R.string.resume_pending))
                assertEquals(View.VISIBLE, h.state(resume).visibility)
                val cancel = h.button(h.string(R.string.cancel_resume))
                assertEquals(View.VISIBLE, h.state(cancel).visibility)
            }
        }
    }
}
