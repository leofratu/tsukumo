package app.tsukumo.live

import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * PCM for the wake-word acknowledgement. About 150 ms, with a short fade
 * so the speaker does not click. [PEAK] is the fraction of full scale
 * before the platform applies the media volume.
 */
object WakeAckTone {
    const val DURATION_MS = 150
    const val SAMPLE_RATE_HZ = 48_000
    const val FREQUENCY_HZ = 880.0

    /**
     * About 12 dB below the old 0.8, so the ack stays audible without
     * drowning the command that follows it.
     */
    const val PEAK = 0.2

    private const val FADE_MS = 5

    fun sampleCount(
        durationMs: Int = DURATION_MS,
        sampleRateHz: Int = SAMPLE_RATE_HZ,
    ): Int {
        require(durationMs >= 0) { "duration must not be negative" }
        require(sampleRateHz > 0) { "sample rate must be positive" }
        val samples = durationMs.toLong() * sampleRateHz / 1000L
        require(samples <= Int.MAX_VALUE) { "tone is too long" }
        return samples.toInt()
    }

    fun pcm16(
        durationMs: Int = DURATION_MS,
        sampleRateHz: Int = SAMPLE_RATE_HZ,
        frequencyHz: Double = FREQUENCY_HZ,
        peak: Double = PEAK,
    ): ShortArray {
        require(frequencyHz > 0.0) { "frequency must be positive" }
        require(peak in 0.0..1.0) { "peak must be between 0 and 1" }
        val count = sampleCount(durationMs, sampleRateHz)
        val pcm = ShortArray(count)
        if (count == 0 || peak == 0.0) return pcm
        val fade = sampleCount(FADE_MS, sampleRateHz).coerceAtMost(count / 2)
        val amplitude = peak * Short.MAX_VALUE
        for (i in 0 until count) {
            val envelope = envelope(i, count, fade)
            val theta = 2.0 * PI * frequencyHz * i / sampleRateHz
            pcm[i] = (sin(theta) * amplitude * envelope)
                .roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }
        return pcm
    }

    private fun envelope(index: Int, count: Int, fade: Int): Double {
        if (fade == 0) return 1.0
        if (index < fade) return index.toDouble() / fade
        val release = count - fade
        if (index >= release) return (count - 1 - index).toDouble() / fade
        return 1.0
    }
}
