package app.tsukumo.live

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test

/**
 * Builds the static acknowledgement on a real device. The JVM cannot host
 * an [android.media.AudioTrack], and a MODE_STATIC track stays in
 * STATE_NO_STATIC_DATA until its PCM is written. No llama a play(): la
 * tablet es compartida y no se hace sonar nada por el altavoz.
 */
class WakeAckPlayerDeviceTest {
    @Test
    fun `build and release do not throw`() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val player = WakeAckPlayer(context)
        player.release()
    }
}
