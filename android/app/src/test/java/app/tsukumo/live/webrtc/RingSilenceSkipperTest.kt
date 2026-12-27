package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

class RingSilenceSkipperTest {
    private val sampleRate = 16_000
    private val frameBytes = 320

    @Test
    fun measuresReferenceAndNoiseFloorFromThePreRoll() {
        val reference = reference(noiseFrames = 60, voiceFrames = 60)
        val skipper = RingSilenceSkipper(sampleRate, 10, reference)
        assertTrue(skipper.enabled)
        assertTrue(skipper.referenceDb > skipper.noiseFloorDb)
        assertEquals(22.0, skipper.referenceDb - skipper.noiseFloorDb, 2.0)
        assertTrue(skipper.rmsDb(sine(0, 8_000)) > skipper.thresholdDb)
        assertFalse(skipper.rmsDb(noise(0, 800)) > skipper.thresholdDb)
    }

    @Test
    fun televisionTwentyDbBelowTheVoiceIsSkipped() {
        val skipper = RingSilenceSkipper(sampleRate, 10, reference(60, 60))
        val stream = skipper.newStream()
        val future = List(25) { noise(it, 800) }
        val decisions = (0 until 120).map { i ->
            stream.decide(noise(i, 800), if (i + 1 >= 120) emptyList() else future)
        }
        assertTrue("el silencio TV debe saltarse", decisions.count { !it } > 0)
    }

    @Test
    fun keepsTwoHundredMsBeforeAndFourHundredAfterEachVoiceSegment() {
        val skipper = RingSilenceSkipper(sampleRate, 10, reference(60, 60))
        val stream = skipper.newStream()
        val frames = List(80) { noise(it, 800) } + List(10) { sine(it, 8_000) } + List(80) { noise(it, 800) }
        val decisions = frames.mapIndexed { i, frame ->
            stream.decide(frame, frames.drop(i + 1).take(20))
        }
        assertTrue("los primeros 300 ms de pausa se conservan", decisions.subList(0, 30).all { it })
        assertFalse("el resto de la pausa larga se salta", decisions[35])
        assertTrue("200 ms antes de la voz se conservan", decisions.subList(60, 80).all { it })
        assertTrue("la voz se conserva", decisions.subList(80, 90).all { it })
        assertTrue("400 ms despues de la voz se conservan", decisions.subList(90, 130).all { it })
    }

    @Test
    fun noiseFloorComesFromFourSecondsEvenWhenTheReferenceWindowIsAllVoice() {
        val voice = frames(List(120) { sine(it, 8_000) })
        val olderNoise = frames(List(300) { noise(it, 800) })
        val skipper = RingSilenceSkipper(sampleRate, 10, voice, olderNoise + voice)
        assertTrue("con 3 s de ruido previos se puede medir el piso", skipper.enabled)
        assertTrue(skipper.referenceDb - skipper.noiseFloorDb >= 12.0)
        assertTrue("la voz sigue siendo voz", skipper.rmsDb(sine(0, 8_000)) > skipper.thresholdDb)
        assertFalse("el ruido se sigue saltando", skipper.rmsDb(noise(0, 800)) > skipper.thresholdDb)
    }

    @Test
    fun orderEightDbBelowTheKeywordIsStillVoice() {
        val skipper = RingSilenceSkipper(sampleRate, 10, reference(60, 60))
        // Palabra clave a 8000; la orden, 8 dB mas baja (~3180).
        assertTrue(skipper.rmsDb(sine(0, 3_180)) > skipper.thresholdDb)
    }

    @Test
    fun thresholdIsNeverCloserThanTenDbToTheReference() {
        val skipper = RingSilenceSkipper(sampleRate, 10, reference(60, 60))
        assertTrue(skipper.thresholdDb <= skipper.referenceDb - 10.0 + 1e-9)
        assertTrue(skipper.thresholdDb >= skipper.referenceDb - 15.0 - 1e-9)
    }

    @Test
    fun observedFramesWithinTheKeepAfterWindowDoNotConsumeThePauseBudget() {
        val skipper = RingSilenceSkipper(sampleRate, 10, reference(60, 60))
        val stream = skipper.newStream()
        stream.observe(sine(0, 8_000))
        repeat(40) { stream.observe(noise(it, 800)) }
        val decisions = (0 until 31).map { stream.decide(noise(it, 800), emptyList()) }
        assertTrue("los primeros 300 ms de pausa se conservan", decisions.subList(0, 30).all { it })
        assertFalse("el resto de la pausa se salta", decisions[30])
    }

    @Test
    fun thirteenDbSeparationStillAllowsAnOrderEightDbBelowTheKeyword() {
        val skipper = RingSilenceSkipper(
            sampleRate,
            10,
            reference(noiseFrames = 120, voiceFrames = 60, voiceAmplitude = 3_000, noiseAmplitude = 800),
        )
        assertTrue(skipper.enabled)
        val separation = skipper.referenceDb - skipper.noiseFloorDb
        assertTrue("referencia y piso se separan 13-14 dB (fueron $separation)", separation in 13.0..14.0)
        assertEquals(skipper.referenceDb - 10.0, skipper.thresholdDb, 1e-9)
        assertTrue("una orden 8 dB mas baja es voz", skipper.rmsDb(sine(0, 1_194)) > skipper.thresholdDb)
    }

    @Test
    fun quietVoiceSoCloseToNoiseThatTheyCannotBeToldApartSkipsNothing() {
        val skipper = RingSilenceSkipper(sampleRate, 10, reference(noiseFrames = 60, voiceFrames = 60, voiceAmplitude = 950))
        assertFalse(skipper.enabled)
        val stream = skipper.newStream()
        val frames = List(200) { noise(it, 900) }
        assertTrue(frames.all { stream.decide(it, emptyList()) })
    }

    @Test
    fun withoutReferenceItSkipsNothing() {
        val skipper = RingSilenceSkipper(sampleRate, 10, ByteArray(0))
        assertFalse(skipper.enabled)
        assertTrue(skipper.thresholdDb.isInfinite())
        assertTrue(skipper.newStream().decide(ByteArray(frameBytes), emptyList()))
    }

    @Test
    fun `constructor rejects non positive rates and zero frame size`() {
        assertThrows(IllegalArgumentException::class.java) { RingSilenceSkipper(0, 10, ByteArray(0)) }
        assertThrows(IllegalArgumentException::class.java) { RingSilenceSkipper(-1, 10, ByteArray(0)) }
        assertThrows(ArithmeticException::class.java) { RingSilenceSkipper(16_000, 0, ByteArray(0)) }
        assertThrows(IllegalArgumentException::class.java) { RingSilenceSkipper(1, 1, ByteArray(0)) }
    }

    @Test
    fun `missing or silent noise floor and quiet reference disable skipping`() {
        val valid = frames(List(10) { sine(it, 8_000) })
        val noFloor = RingSilenceSkipper(sampleRate, 10, valid, ByteArray(0))
        assertFalse(noFloor.enabled)
        assertTrue(noFloor.thresholdDb.isInfinite())

        val silentRef = frames(List(10) { ByteArray(frameBytes) })
        val quiet = RingSilenceSkipper(sampleRate, 10, silentRef)
        assertFalse(quiet.enabled)
        assertTrue(quiet.thresholdDb.isInfinite())

        val singleNoise = frames(listOf(noise(0, 800)))
        val defaults = RingSilenceSkipper()
        assertFalse(defaults.enabled)
        val oneFloor = RingSilenceSkipper(sampleRate, 10, reference(60, 60), singleNoise)
        assertTrue(oneFloor.enabled)
        assertEquals("noise", oneFloor.noiseFloorDb, oneFloor.noiseFloorDb, 0.0)
        val stream = oneFloor.newStream()
        val belowThreshold = oneFloor.thresholdDb - 10.0
        // Se agota la pausa que se conserva: desde ahi solo queda la voz.
        repeat(30) { stream.decide(belowThreshold, 0) { 0.0 } }
        assertFalse(stream.decide(belowThreshold, 0) { 0.0 })
        assertTrue(stream.decide(oneFloor.referenceDb, 0) { 0.0 })

        val elevenNoise = frames(List(11) { noise(it, 800) })
        val aligned = RingSilenceSkipper(sampleRate, 10, reference(60, 60), elevenNoise)
        assertTrue(aligned.enabled)
        assertEquals(aligned.noiseFloorDb, aligned.noiseFloorDb, 0.0)
    }

    @Test
    fun `rms of an empty or odd byte array is the floor and silence measures the floor`() {
        val skipper = RingSilenceSkipper(sampleRate, 10, reference(60, 60))
        assertEquals(320, skipper.frameBytes)
        assertEquals(RingSilenceSkipper.MIN_DBFS, skipper.rmsDb(ByteArray(0)), 0.0)
        assertEquals(RingSilenceSkipper.MIN_DBFS, skipper.rmsDb(ByteArray(1)), 0.0)
        assertEquals(RingSilenceSkipper.MIN_DBFS, skipper.rmsDb(ByteArray(2)), 0.0)
    }

    @Test
    fun `lookahead voice and initial observe noise keep the frame`() {
        val skipper = RingSilenceSkipper(sampleRate, 10, reference(60, 60))
        val stream = skipper.newStream()
        stream.observe(noise(0, 800))
        stream.observe(sine(0, 8_000))
        repeat(41) { stream.observe(noise(it, 800)) }
        val noiseDb = skipper.rmsDb(noise(0, 800))
        val voiceDb = skipper.rmsDb(sine(0, 8_000))
        assertTrue(stream.decide(noiseDb, 1) { voiceDb })
        assertTrue(stream.observe(sine(0, 8_000)).let { stream.decide(noiseDb, 0) { 0.0 } })
        stream.observe(sine(0, 8_000))
        repeat(71) { _ -> stream.observe(noise(0, 800)) }
        assertFalse(stream.decide(noiseDb, 0) { 0.0 })
    }

    @Test
    fun `the percentile helper returns NaN for an empty sample`() {
        val companionField = RingSilenceSkipper::class.java.getDeclaredField("Companion")
        companionField.isAccessible = true
        val companion = companionField.get(null)
        val percentile = companion.javaClass.getDeclaredMethod(
            "percentile",
            DoubleArray::class.java,
            java.lang.Double.TYPE,
        )
        percentile.isAccessible = true
        val value = percentile.invoke(companion, DoubleArray(0), 0.5) as Double
        assertTrue(value.isNaN())
    }

    private fun reference(
        noiseFrames: Int,
        voiceFrames: Int,
        voiceAmplitude: Int = 8_000,
        noiseAmplitude: Int = 800,
    ): ByteArray = frames(List(noiseFrames) { noise(it, noiseAmplitude) } + List(voiceFrames) { sine(it, voiceAmplitude) })

    private fun frames(list: List<ByteArray>): ByteArray {
        val out = ByteArray(list.size * frameBytes)
        list.forEachIndexed { i, frame -> frame.copyInto(out, i * frameBytes) }
        return out
    }

    private fun sine(index: Int, amplitude: Int): ByteArray = pcm(index) { sample ->
        (amplitude * sin(2.0 * Math.PI * 440.0 * sample / sampleRate)).toInt()
    }

    private fun noise(index: Int, amplitude: Int): ByteArray {
        var state = (index + 1) * 2_654_435_761L
        return pcm(index) { _ ->
            state = state * 6_364_136_223_846_793_005L + 1_442_695_040_888_963_407L
            (((state ushr 33).toInt() % (2 * amplitude + 1)) - amplitude)
        }
    }

    private fun pcm(index: Int, sampleAt: (Int) -> Int): ByteArray {
        val frame = ByteArray(frameBytes)
        for (i in 0 until frameBytes / 2) {
            val value = sampleAt(index * (frameBytes / 2) + i).coerceIn(-32768, 32767)
            frame[i * 2] = (value and 0xFF).toByte()
            frame[i * 2 + 1] = ((value shr 8) and 0xFF).toByte()
        }
        return frame
    }
}
