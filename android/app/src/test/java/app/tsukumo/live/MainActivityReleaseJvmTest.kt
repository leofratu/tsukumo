package app.tsukumo.live

import android.media.AudioManager
import android.view.View
import app.tsukumo.live.escucha.ListeningStatus
import app.tsukumo.live.webrtc.LiveSessionStateMachine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class MainActivityReleaseJvmTest {
    @Test
    fun `development section exists only in debug builds`() {
        MainActivityJvmHarness().use { h ->
            h.launch()

            assertEquals(if (BuildConfig.DEBUG) 3 else 0, h.checkRecords.size)
            assertEquals(
                BuildConfig.DEBUG,
                h.hasText(h.string(R.string.dev_webrtc_title)),
            )
            assertTrue(h.hasText(h.string(R.string.howto)))
            assertEquals(BuildConfig.DEBUG, h.hasText(h.string(R.string.recording_toggle)))
            assertEquals(BuildConfig.DEBUG, h.hasText(h.string(R.string.recording_delete)))
            if (BuildConfig.DEBUG) {
                assertTrue(h.hasText(h.string(R.string.dev_webrtc_save_url)))
            } else {
                assertFalse(h.hasText(h.string(R.string.dev_webrtc_save_url)))
                assertFalse(h.hasText(h.string(R.string.dev_webrtc_close)))
            }
        }
    }

    @Test
    fun `live state keeps working on a release build without the dev section`() {
        val machine = LiveSessionStateMachine { ListeningStatus.recordLiveState(it) }
        try {
            MainActivityJvmHarness().use { h ->
                h.launch()

                machine.tryBeginTrigger("live")
                h.deliverLiveState(state = "CREATING_OFFER", detail = "live")

                assertEquals(AudioManager.STREAM_VOICE_CALL, h.volumeStream)
                if (BuildConfig.DEBUG) {
                    assertTrue(
                        h.hasText(
                            String.format(
                                Locale.US,
                                h.string(R.string.dev_webrtc_status_detail),
                                "CREATING_OFFER",
                                "live",
                            ),
                        ),
                    )
                    assertEquals(
                        View.VISIBLE,
                        h.state(h.button(h.string(R.string.dev_webrtc_close))).visibility,
                    )
                } else {
                    assertFalse(h.texts().any { it?.toString()?.startsWith("WebRTC:") == true })
                }

                machine.resetToIdle()
                h.deliverLiveState(state = "IDLE", detail = null)
                assertEquals(3, h.volumeStream)
            }
        } finally {
            machine.resetToIdle()
        }
    }
}
