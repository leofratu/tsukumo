package app.tsukumo.live

import app.tsukumo.live.webrtc.RingAudioGain
import kotlin.math.abs
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RingAudioGainTest {
    private val frameSamples = 320

    @Test
    fun `raises a low tone by 15 dB`() {
        val input = sine(amplitude = 0.01, samples = frameSamples)
        val output = RingAudioGain.applyGain(input)
        assertEquals(15.0, gainDb(input, output), 0.5)
    }

    @Test
    fun `zero gain keeps samples above the knee bit for bit`() {
        // 0.9 de escala y extremos: con ganancia cero no debe haber limitador
        // ni redondeo.
        val input = sine(amplitude = 0.9, samples = frameSamples)
        input[0] = 0xFF.toByte()
        input[1] = 0x7F.toByte() // Short.MAX_VALUE
        input[2] = 0x00
        input[3] = 0x80.toByte() // Short.MIN_VALUE
        assertArrayEquals(input, RingAudioGain.applyGain(input, gainDb = 0.0))
        val inPlace = input.copyOf()
        RingAudioGain.applyGain(inPlace, inPlace, gainDb = 0.0)
        assertArrayEquals(input, inPlace)
    }

    @Test
    fun `silence stays silent`() {
        val output = RingAudioGain.applyGain(ByteArray(frameSamples * 2))
        assertTrue(output.all { it == 0.toByte() })
    }

    @Test
    fun `never exceeds the limiter ceiling and never wraps`() {
        val input = sine(amplitude = 0.9, samples = frameSamples)
        val output = RingAudioGain.applyGain(input)
        val ceiling = limiterCeiling()
        for (i in 0 until output.size step 2) {
            val sample = sampleAt(output, i)
            assertTrue("muestra $sample fuera del techo $ceiling", abs(sample) <= ceiling)
            assertTrue("el limitador no debe llegar a escala completa", abs(sample) < Short.MAX_VALUE)
        }
        assertTrue("el limitador debe recortar el pico", (0 until output.size step 2).any {
            abs(sampleAt(output, it)) > 1000
        })
    }

    @Test
    fun `extreme samples saturate smoothly without overflowing 16 bits`() {
        val input = ByteArray(frameSamples * 2) { i ->
            if (i % 2 == 0) 0x00 else 0x80.toByte() // Short.MIN_VALUE
        }
        input[0] = 0xFF.toByte()
        input[1] = 0x7F.toByte() // Short.MAX_VALUE
        val output = RingAudioGain.applyGain(input)
        val ceiling = limiterCeiling()
        for (i in 0 until output.size step 2) {
            val sample = sampleAt(output, i)
            assertTrue(abs(sample) <= ceiling)
            if (i >= 2) assertTrue("negativos no deben volverse positivos", sample <= 0)
        }
    }

    @Test
    fun `a loud tone does not pump down the quiet voice after it`() {
        val loud = sine(amplitude = 0.9, samples = frameSamples)
        val quiet = sine(amplitude = 0.01, samples = frameSamples)
        val output = RingAudioGain.applyGain(loud + quiet)
        val linearQuiet = RingAudioGain.applyGain(quiet)
        assertArrayEquals(linearQuiet, output.copyOfRange(loud.size, output.size))
    }

    @Test
    fun `rejects negative gain and mismatched output sizes`() {
        val input = ByteArray(4)
        assertThrows(IllegalArgumentException::class.java) {
            RingAudioGain.applyGain(input, gainDb = -0.1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            RingAudioGain.applyGain(input, ByteArray(2))
        }
    }

    @Test
    fun `an odd trailing byte passes through untouched`() {
        val input = byteArrayOf(0x00, 0x00, 0x2A)
        val output = RingAudioGain.applyGain(input)
        assertArrayEquals(input, output)
    }

    @Test
    fun `is deterministic and accepts an in-place buffer`() {
        val input = sine(amplitude = 0.2, samples = frameSamples)
        val copy = input.copyOf()
        assertArrayEquals(RingAudioGain.applyGain(input), RingAudioGain.applyGain(copy))
        val inPlace = input.copyOf()
        RingAudioGain.applyGain(inPlace, inPlace)
        assertArrayEquals(RingAudioGain.applyGain(copy), inPlace)
    }

    private fun sine(amplitude: Double, samples: Int): ByteArray {
        val out = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val value = (amplitude * Short.MAX_VALUE *
                kotlin.math.sin(2.0 * kotlin.math.PI * i / 32.0)).roundToInt()
            out[i * 2] = (value and 0xFF).toByte()
            out[i * 2 + 1] = ((value shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun gainDb(input: ByteArray, output: ByteArray): Double {
        val inRms = rms(input)
        val outRms = rms(output)
        return 20.0 * kotlin.math.log10(outRms / inRms)
    }

    private fun rms(pcm: ByteArray): Double {
        var sum = 0.0
        val samples = pcm.size / 2
        for (i in 0 until samples) {
            val s = sampleAt(pcm, i * 2).toDouble()
            sum += s * s
        }
        return kotlin.math.sqrt(sum / samples)
    }

    private fun sampleAt(pcm: ByteArray, byteIndex: Int): Int {
        val lo = pcm[byteIndex].toInt() and 0xFF
        val hi = pcm[byteIndex + 1].toInt()
        return ((hi shl 8) or lo).toShort().toInt()
    }

    private fun limiterCeiling(): Int = (0.95 * Short.MAX_VALUE).roundToInt() + 1

    private fun assertArrayEquals(expected: ByteArray, actual: ByteArray) {
        assertEquals(expected.size, actual.size)
        for (i in expected.indices) {
            assertEquals("byte $i", expected[i], actual[i])
        }
    }
}
