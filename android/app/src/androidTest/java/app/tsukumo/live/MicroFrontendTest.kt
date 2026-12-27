package app.tsukumo.live

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class MicroFrontendTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun `produces forty features every ten milliseconds`() {
        val frontend = MicroFrontend()
        val chunk = java.nio.ByteBuffer.allocateDirect(AudioFramer.CHUNK_BYTES)
            .order(java.nio.ByteOrder.nativeOrder())
        val frames = mutableListOf<FloatArray>()
        var sampleIndex = 0
        try {
            repeat(100) {
                chunk.clear()
                repeat(AudioFramer.SAMPLES_PER_CHUNK) {
                    val value = (kotlin.math.sin(sampleIndex++ * 0.1) * 8000).toInt()
                    chunk.put((value and 0xFF).toByte())
                    chunk.put(((value shr 8) and 0xFF).toByte())
                }
                chunk.rewind()
                val output = frontend.process(chunk)
                if (output.features.isNotEmpty()) frames.add(output.features)
            }
        } finally {
            frontend.close()
        }
        Log.i(WakeWordService.TAG, "frontend frames=${frames.size}")
        assertTrue("expected frames, got ${frames.size}", frames.size >= 90)
        assertTrue(frames.all { it.size == MicroFrontend.FEATURE_SIZE })
    }

    @Test
    fun `silence features stay near zero and reset clears a loud clip`() {
        val positive = loadWav("hey_jarvis.wav")
        val negative = loadWav("negative.wav")
        val zeros = ByteArray(AudioFramer.CHUNK_BYTES * 40)
        val frontend = MicroFrontend()
        try {
            val silence = feedFrontend(frontend, zeros, 20)
            frontend.reset()
            val speech = feedFrontend(frontend, positive, 80)
            val negativeFrames = MicroFrontend().use { other ->
                feedFrontend(other, negative, 80)
            }
            frontend.reset()
            val after = feedFrontend(frontend, zeros, 20)
            val silencePeak = peak(silence)
            val speechPeak = peak(speech)
            val negativePeak = peak(negativeFrames)
            val afterPeak = peak(after)
            val expectedFirst = floatArrayOf(
                22.1875f, 22.382812f, 23.789062f, 22.109375f,
                23.359375f, 22.695312f, 24.960938f, 22.851562f,
            )
            val first = speech.first()
            for (i in expectedFirst.indices) {
                assertTrue(
                    "feature[$i]=${first[i]}, expected ${expectedFirst[i]}",
                    abs(first[i] - expectedFirst[i]) < 0.001f,
                )
            }
            assertTrue("silence peak $silencePeak", silencePeak < 1f)
            assertTrue("speech peak $speechPeak left the training range", speechPeak in 10f..26.5f)
            assertTrue("negative peak $negativePeak left the training range", negativePeak in 10f..26.5f)
            assertTrue("silence after reset peaked at $afterPeak", afterPeak < 1f)
        } finally {
            frontend.close()
        }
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

    private fun feedFrontend(frontend: MicroFrontend, data: ByteArray, frames: Int): List<FloatArray> {
        val out = mutableListOf<FloatArray>()
        val buffer = ByteBuffer.allocateDirect(AudioFramer.CHUNK_BYTES).order(ByteOrder.nativeOrder())
        var offset = 0
        while (offset + AudioFramer.CHUNK_BYTES <= data.size && out.size < frames) {
            buffer.clear()
            buffer.put(data, offset, AudioFramer.CHUNK_BYTES)
            buffer.rewind()
            offset += AudioFramer.CHUNK_BYTES
            val output = frontend.process(buffer)
            if (output.features.isNotEmpty()) out.add(output.features.copyOf())
        }
        return out
    }

    private fun peak(frames: List<FloatArray>): Float =
        frames.maxOfOrNull { frame -> frame.maxOrNull() ?: 0f } ?: 0f
}
