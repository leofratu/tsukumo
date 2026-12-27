package app.tsukumo.live

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import app.tsukumo.live.ajustes.Settings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WakeWordWavTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun `wake word wav fires and a negative wav does not`() {
        // Held-out synthetic clip. Two seconds of silence sit in front of the
        // phrase because the streaming model hears it at the end of a window.
        val positive = loadWav("${BuildConfig.WAKE_MODEL}.wav")
        val negative = loadWav("negative.wav")
        Log.i(WakeWordService.TAG, "positive bytes=${positive.size} negative bytes=${negative.size}")

        val decision = WakeWordDecision(windowSize = 5, threshold = Settings.DEFAULT_THRESHOLD)
        WakeWordEngine(instrumentation.targetContext.assets, decision).use { engine ->
            var positiveMax = 0f
            var fired = false
            repeat(6) {
                var offset = 0
                while (offset < positive.size) {
                    val length = minOf(800, positive.size - offset)
                    if (engine.processPcm(positive, offset, length) != null) fired = true
                    positiveMax = maxOf(positiveMax, engine.lastScore)
                    offset += length
                }
                engine.reset()
            }

            val beforeNegative = engine.inferenceCount
            var negativeMax = 0f
            var negativeFired = false
            var offset = 0
            while (offset < negative.size) {
                val length = minOf(800, negative.size - offset)
                if (engine.processPcm(negative, offset, length) != null) negativeFired = true
                negativeMax = maxOf(negativeMax, engine.lastScore)
                offset += length
            }

            Log.i(
                WakeWordService.TAG,
                "positiveMax=$positiveMax fired=$fired negativeMax=$negativeMax " +
                    "negativeFired=$negativeFired inferences=${engine.inferenceCount}",
            )
            assertTrue("positive sample did not fire", fired)
            assertTrue("positive max $positiveMax", positiveMax > 0.9f)
            assertFalse("negative sample fired", negativeFired)
            assertTrue("negative max $negativeMax", negativeMax < 0.5f)
            assertTrue(
                "negative clip ran no inferences (${engine.inferenceCount})",
                engine.inferenceCount > beforeNegative,
            )
            assertTrue(
                "positive max ($positiveMax) should exceed negative max ($negativeMax)",
                positiveMax > negativeMax,
            )
        }
    }

    @Test
    fun `silence stays well below the cutoff`() {
        val silence = ByteArray(AudioFramer.CHUNK_BYTES * 300)
        val decision = WakeWordDecision(windowSize = 5, threshold = Settings.DEFAULT_THRESHOLD)
        WakeWordEngine(instrumentation.targetContext.assets, decision).use { engine ->
            val before = engine.inferenceCount
            val silenceMax = feedMax(engine, silence)
            Log.i(WakeWordService.TAG, "silenceMax=$silenceMax inferences=${engine.inferenceCount}")
            assertTrue(
                "silence ran no inferences (${engine.inferenceCount})",
                engine.inferenceCount > before,
            )
            assertTrue("silence scored $silenceMax", silenceMax < 0.5f)
        }
    }

    @Test
    fun `reset drops the streaming state between clips`() {
        val positive = loadWav("${BuildConfig.WAKE_MODEL}.wav")
        val silence = ByteArray(AudioFramer.CHUNK_BYTES * 300)
        // Threshold above any real probability so nothing is hidden by the
        // detector's refractory window.
        val decision = WakeWordDecision(windowSize = 1, threshold = 2f)
        WakeWordEngine(instrumentation.targetContext.assets, decision).use { engine ->
            val positiveMax = feedMax(engine, positive)
            engine.reset()
            val beforeSilence = engine.inferenceCount
            val silenceMax = feedMax(engine, silence)
            Log.i(
                WakeWordService.TAG,
                "reset positiveMax=$positiveMax silenceMaxAfterReset=$silenceMax " +
                    "inferences=${engine.inferenceCount}",
            )
            assertTrue("positive did not score, got $positiveMax", positiveMax > 0.9f)
            assertTrue(
                "silence after reset ran no inferences (${engine.inferenceCount})",
                engine.inferenceCount > beforeSilence,
            )
            assertTrue("silence after reset scored $silenceMax", silenceMax < 0.5f)
        }
    }

    private fun feedMax(engine: WakeWordEngine, data: ByteArray): Float {
        var max = 0f
        var offset = 0
        while (offset < data.size) {
            val length = minOf(640, data.size - offset)
            engine.processPcm(data, offset, length)
            max = maxOf(max, engine.lastScore)
            offset += length
        }
        return max
    }

    private fun loadWav(name: String): ByteArray {
        val bytes = instrumentation.context.assets.open(name).use { it.readBytes() }
        var offset = 12
        while (offset + 8 <= bytes.size) {
            val id = String(bytes, offset, 4, Charsets.US_ASCII)
            val size = ByteBuffer.wrap(bytes, offset + 4, 4)
                .order(ByteOrder.LITTLE_ENDIAN)
                .int
            if (id == "data") {
                return bytes.copyOfRange(offset + 8, minOf(offset + 8 + size, bytes.size))
            }
            offset += 8 + size + (size and 1)
        }
        error("no data chunk in $name")
    }
}
