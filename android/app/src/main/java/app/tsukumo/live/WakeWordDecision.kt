package app.tsukumo.live

import app.tsukumo.live.ajustes.Settings

/**
 * Sliding-window detector over per-inference wake-word probabilities.
 *
 * A detection fires when the average of the last [windowSize] probabilities is
 * at or above [threshold]. After firing, incoming probabilities are dropped
 * until [refractorySamples] of audio have been consumed, so one "Oye Jarvis"
 * cannot fire twice. The refractory period is measured in audio samples, not
 * wall clock, which keeps behaviour (and tests) deterministic.
 */
class WakeWordDecision(
    val windowSize: Int = Settings.DEFAULT_WINDOW,
    threshold: Float = Settings.DEFAULT_THRESHOLD,
    refractorySamples: Int = DEFAULT_REFRACTORY_SAMPLES,
) {
    private val window = ArrayDeque<Float>(windowSize)
    private val refractorySamples = refractorySamples.coerceAtLeast(0)
    private var refractoryRemaining = 0
    private var awaitingQuiet = false
    private var quietFrames = 0
    private var rejectedSamples = 0

    // Running sum avoids ArrayDeque's iterator allocation on every inference.
    private var windowSum = 0.0

    @Volatile
    var threshold: Float = threshold
        private set

    /**
     * Average of the current full window. Meaningful only when [lastAverageValid]
     * is true, which is the inference that just completed a full window.
     */
    var lastAverage: Float = 0f
        private set

    var lastAverageValid: Boolean = false
        private set

    fun updateThreshold(value: Float) {
        threshold = value.coerceIn(0.05f, 0.999f)
    }

    /**
     * Feed one model probability plus the number of audio samples it covers;
     * returns the average when a detection fires, otherwise null.
     */
    fun accept(
        probability: Float,
        samples: Int = AudioFramer.SAMPLES_PER_CHUNK,
    ): Float? {
        if (awaitingQuiet) {
            rejectedSamples += samples
            if (probability < threshold) {
                quietFrames++
            } else {
                quietFrames = 0
            }
            if (quietFrames >= windowSize || rejectedSamples >= QUIET_TIMEOUT_SAMPLES) {
                // Drop the boundary frame and start a clean window without
                // waiting for the full refractory period.
                awaitingQuiet = false
                quietFrames = 0
                rejectedSamples = 0
            }
            lastAverageValid = false
            return null
        }
        if (refractoryRemaining > 0) {
            refractoryRemaining = (refractoryRemaining - samples).coerceAtLeast(0)
            lastAverageValid = false
            return null
        }
        if (window.size == windowSize) {
            windowSum -= window.removeFirst().toDouble()
        }
        window.addLast(probability)
        windowSum += probability.toDouble()
        if (window.size < windowSize) {
            lastAverageValid = false
            return null
        }

        val average = (windowSum / window.size).toFloat()
        lastAverage = average
        lastAverageValid = true
        if (average >= threshold) {
            window.clear()
            windowSum = 0.0
            refractoryRemaining = refractorySamples
            return average
        }
        return null
    }

    /**
     * Undoes the post-detection refractory when a second stage rejects the
     * activation. The next phrase may start immediately, but probabilities from
     * the rejected utterance are ignored until as many consecutive frames as
     * the detector window fall below the threshold, or until one second of
     * audio has passed, whichever happens first.
     */
    fun onRejected() {
        window.clear()
        windowSum = 0.0
        refractoryRemaining = 0
        awaitingQuiet = true
        quietFrames = 0
        rejectedSamples = 0
        lastAverage = 0f
        lastAverageValid = false
    }

    fun reset() {
        window.clear()
        windowSum = 0.0
        refractoryRemaining = 0
        awaitingQuiet = false
        quietFrames = 0
        rejectedSamples = 0
        lastAverage = 0f
        lastAverageValid = false
    }

    companion object {
        /** Two seconds of 16 kHz mono audio. */
        const val DEFAULT_REFRACTORY_SAMPLES = 2 * AudioFramer.SAMPLE_RATE

        /** One second of 16 kHz mono audio. */
        const val QUIET_TIMEOUT_SAMPLES = AudioFramer.SAMPLE_RATE
    }
}
