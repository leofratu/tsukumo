package app.tsukumo.live

import android.Manifest
import android.media.AudioManager
import android.os.Build
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.escucha.ListeningStatus
import app.tsukumo.live.webrtc.LiveSessionStateMachine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class MainActivityReceiverJvmTest {
    @Test
    fun `old sdk registers receiver without flags and skips notification permission`() {
        assertTrue("el stub JVM expone SDK_INT<33", Build.VERSION.SDK_INT < 33)
        MainActivityJvmHarness().use { h ->
            h.notificationsGranted = false
            h.create()
            assertTrue("onCreate no registra el receptor", h.registeredReceivers.isEmpty())
            assertTrue("onCreate no pide permisos en API<33", h.permissionRequests.isEmpty())

            h.resume()

            val (receiver, _, flags) = h.registeredReceivers.single()
            assertNotNull(receiver)
            assertNull("registro sin flag en API<33", flags)
            assertTrue("onResume no pide notificaciones en API<33", h.permissionRequests.isEmpty())
        }
    }

    @Test
    fun `starting listening on old sdk asks no notification permission and starts the service`() {
        MainActivityJvmHarness().use { h ->
            h.notificationsGranted = false
            h.launch()
            assertTrue(h.hasText(h.string(R.string.stopped)))

            h.clickButton(h.string(R.string.start))

            assertTrue("no debe pedir POST_NOTIFICATIONS en API<33", h.permissionRequests.isEmpty())
            assertEquals(1, h.foregroundServices.size)
            assertEquals(1, h.textRecords.count { it.second.text?.toString() == h.string(R.string.starting) })
            assertTrue(h.buttonRecords.any { it.second.text?.toString() == h.string(R.string.stop) })
        }
    }

    @Test
    fun `a denied microphone asks for it and never starts the service`() {
        MainActivityJvmHarness().use { h ->
            h.micGranted = false
            h.launch()
            assertTrue(h.hasText(h.string(R.string.need_mic)))

            h.clickButton(h.string(R.string.start))

            val (permissions, code) = h.permissionRequests.single()
            assertEquals(listOf(Manifest.permission.RECORD_AUDIO), permissions.toList())
            assertEquals(100, code)
            assertTrue(h.foregroundServices.isEmpty())
            assertTrue(h.hasText(h.string(R.string.start)))
        }
    }

    @Test
    fun `a detection broadcast shows the count and last score`() {
        MainActivityJvmHarness().use { h ->
            h.launch()

            h.deliverDetection(count = 7, score = 0.93f)

            assertTrue(h.hasText("7"))
            assertTrue(
                h.hasText(
                    String.format(
                        Locale.US,
                        h.string(R.string.last_detection),
                        "0.93",
                    ),
                ),
            )
        }
    }

    @Test
    fun `a pending listening request shows the resume controls and cancel stops it`() {
        MainActivityJvmHarness(mapOf(Settings.KEY_LISTENING_REQUESTED to true)).use { h ->
            h.launch()

            val resume = h.textView(h.string(R.string.resume_pending))
            assertEquals(android.view.View.VISIBLE, h.state(resume).visibility)
            val cancel = h.button(h.string(R.string.cancel_resume))
            assertEquals(android.view.View.VISIBLE, h.state(cancel).visibility)

            h.click(cancel)

            assertEquals(1, h.startedServices.size)
            assertEquals(false, h.prefs.values[Settings.KEY_LISTENING_REQUESTED])
            assertEquals(android.view.View.GONE, h.state(cancel).visibility)
        }
    }

    @Test
    fun `a live state broadcast updates the dev status and call volume stream`() {
        val machine = LiveSessionStateMachine { ListeningStatus.recordLiveState(it) }
        try {
            MainActivityJvmHarness().use { h ->
                h.launch()

                machine.tryBeginTrigger("offering")
                h.deliverLiveState(state = "CREATING_OFFER", detail = "offering")
                assertEquals(AudioManager.STREAM_VOICE_CALL, h.volumeStream)
                if (BuildConfig.DEBUG) {
                    assertTrue(
                        h.texts().toString(),
                        h.hasText(
                            String.format(
                                Locale.US,
                                h.string(R.string.dev_webrtc_status_detail),
                                "CREATING_OFFER",
                                "offering",
                            ),
                        ),
                    )
                    val close = h.button(h.string(R.string.dev_webrtc_close))
                    assertEquals(android.view.View.VISIBLE, h.state(close).visibility)
                } else {
                    assertFalse(h.texts().any { it?.toString()?.startsWith("WebRTC:") == true })
                }

                machine.resetToIdle()
                h.deliverLiveState(state = "IDLE", detail = null)
                assertEquals(3, h.volumeStream)
                if (BuildConfig.DEBUG) {
                    assertTrue(
                        h.hasText(
                            String.format(
                                Locale.US,
                                h.string(R.string.dev_webrtc_status),
                                "IDLE",
                            ),
                        ),
                    )
                    val close = h.button(h.string(R.string.dev_webrtc_close))
                    assertEquals(android.view.View.GONE, h.state(close).visibility)
                }
            }
        } finally {
            machine.resetToIdle()
        }
    }

    @Test
    fun `a failure broadcast without a session keeps the media volume stream`() {
        MainActivityJvmHarness().use { h ->
            h.launch()
            assertFalse(ListeningStatus.isLiveSessionActive)

            h.deliverLiveState(state = "FAILED", detail = "sin registro")

            assertEquals(3, h.volumeStream)
            if (BuildConfig.DEBUG) {
                assertTrue(
                    h.texts().toString(),
                    h.hasText(
                        String.format(
                            Locale.US,
                            h.string(R.string.dev_webrtc_status_detail),
                            "FAILED",
                            "sin registro",
                        ),
                    ),
                )
                val close = h.button(h.string(R.string.dev_webrtc_close))
                assertEquals(android.view.View.GONE, h.state(close).visibility)
            }
        }
    }

    @Test
    fun `a broadcast that arrives after the state moved on shows the current state`() {
        val machine = LiveSessionStateMachine { ListeningStatus.recordLiveState(it) }
        try {
            MainActivityJvmHarness().use { h ->
                machine.tryBeginTrigger()
                h.launch()
                assertEquals(AudioManager.STREAM_VOICE_CALL, h.volumeStream)
                machine.beginClosing()
                machine.resetToIdle()

                h.deliverLiveState(state = "CLOSING")

                assertEquals(3, h.volumeStream)
                if (BuildConfig.DEBUG) {
                    assertTrue(
                        h.texts().toString(),
                        h.hasText(
                            String.format(Locale.US, h.string(R.string.dev_webrtc_status), "IDLE"),
                        ),
                    )
                    val close = h.button(h.string(R.string.dev_webrtc_close))
                    assertEquals(android.view.View.GONE, h.state(close).visibility)
                }

                machine.tryBeginTrigger()
                h.deliverLiveState(state = "IDLE")

                assertEquals(AudioManager.STREAM_VOICE_CALL, h.volumeStream)
            }
        } finally {
            machine.resetToIdle()
        }
    }
}
