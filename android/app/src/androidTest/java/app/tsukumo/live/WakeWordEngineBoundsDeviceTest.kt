package app.tsukumo.live

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordEngineBoundsDeviceTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun `missing model asset propagates the IO error`() {
        val error = assertThrows(java.io.IOException::class.java) {
            WakeWordEngine(context.assets, WakeWordDecision(windowSize = 1), "missing-model.tflite")
        }
        assertTrue(error.message.orEmpty().isNotEmpty())
    }

    @Test
    fun `processPcm validates offset and length before reading audio`() {
        val engine = WakeWordEngine(
            context.assets,
            WakeWordDecision(windowSize = 1, threshold = 2f),
        )
        try {
            val pcm = ByteArray(320)
            val badOffset = assertThrows(IllegalArgumentException::class.java) {
                engine.processPcm(pcm, -1, 10)
            }
            assertTrue(badOffset.message!!.contains("offset"))
            val badLength = assertThrows(IllegalArgumentException::class.java) {
                engine.processPcm(pcm, 0, -1)
            }
            assertTrue(badLength.message!!.contains("length"))
            val badRange = assertThrows(IllegalArgumentException::class.java) {
                engine.processPcm(pcm, 300, 21)
            }
            assertTrue(badRange.message!!.contains("range"))
            // El overload sin offset y un rango válido procesan el mismo búfer.
            engine.processPcm(pcm, pcm.size)
            engine.processPcm(pcm, 1, pcm.size - 1)
            engine.reset()
        } finally {
            engine.close()
        }
    }
}
