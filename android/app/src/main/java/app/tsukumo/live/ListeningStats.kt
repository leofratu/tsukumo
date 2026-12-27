package app.tsukumo.live

import java.util.Locale
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * One-second aggregates for the live microphone: peak probability, the highest
 * sliding-window average, RMS in dBFS, and the highest frontend feature.
 *
 * [addPcm], [noteProbability], [noteWindowAverage] and [noteFeature] do not
 * allocate. [listener] runs only when a full second is worth logging.
 */
class ListeningStats(
    private val samplesPerSecond: Int = AudioFramer.SAMPLE_RATE,
    private val peakFloor: Float = PEAK_FLOOR,
    private val rmsFloorDb: Float = RMS_FLOOR_DB,
) {
    fun interface SecondListener {
        fun onSecond(peak: Float, average: Float, rmsDb: Float, featureMax: Float)
    }

    var listener: SecondListener? = null

    private var samples = 0
    private var sumSquares = 0.0
    private var pendingByte = -1
    private var peak = 0f
    private var sawPeak = false
    private var maxAverage = 0f
    private var sawAverage = false
    private var maxFeature = 0f
    private var sawFeature = false

    /** Little-endian PCM16. A trailing odd byte is kept until the next call. */
    fun addPcm(pcm: ByteArray, offset: Int, length: Int) {
        var index = offset
        val end = offset + length
        if (pendingByte >= 0 && index < end) {
            consumeSample(pendingByte, pcm[index].toInt() and 0xFF)
            pendingByte = -1
            index++
        }
        while (index + 1 < end) {
            consumeSample(pcm[index].toInt() and 0xFF, pcm[index + 1].toInt() and 0xFF)
            index += 2
        }
        if (index < end) pendingByte = pcm[index].toInt() and 0xFF
    }

    fun noteProbability(probability: Float) {
        if (!sawPeak || probability > peak) {
            peak = probability
            sawPeak = true
        }
    }

    /** One full-window average. The logged value is the max over the second. */
    fun noteWindowAverage(average: Float) {
        if (!sawAverage || average > maxAverage) {
            maxAverage = average
            sawAverage = true
        }
    }

    fun noteFeature(value: Float) {
        if (!sawFeature || value > maxFeature) {
            maxFeature = value
            sawFeature = true
        }
    }

    /** Drops a partial second without logging it. */
    fun reset() {
        samples = 0
        sumSquares = 0.0
        pendingByte = -1
        clearAggregates()
    }

    private fun consumeSample(low: Int, high: Int) {
        val signed = ((high shl 8) or low).toShort().toInt()
        sumSquares += signed.toDouble() * signed.toDouble()
        samples++
        if (samples == samplesPerSecond) emit()
    }

    private fun emit() {
        val rms = if (samples == 0 || sumSquares <= 0.0) {
            Float.NEGATIVE_INFINITY
        } else {
            val meanSquare = sumSquares / samples
            (20.0 * log10(sqrt(meanSquare) / FULL_SCALE)).toFloat()
        }
        val loggedPeak = if (sawPeak) peak else 0f
        val loggedAverage = if (sawAverage) maxAverage else 0f
        val loggedFeature = if (sawFeature) maxFeature else 0f
        val shouldLog = loggedPeak >= peakFloor || rms > rmsFloorDb
        clearAggregates()
        if (shouldLog) listener?.onSecond(loggedPeak, loggedAverage, rms, loggedFeature)
    }

    private fun clearAggregates() {
        samples = 0
        sumSquares = 0.0
        peak = 0f
        sawPeak = false
        maxAverage = 0f
        sawAverage = false
        maxFeature = 0f
        sawFeature = false
    }

    companion object {
        const val PEAK_FLOOR = 0.2f
        const val RMS_FLOOR_DB = -50f

        /** Full-scale reference for 16-bit PCM, 2^15. */
        private const val FULL_SCALE = 32768.0

        fun formatLine(peak: Float, average: Float, rmsDb: Float, featureMax: Float): String =
            String.format(
                Locale.US,
                "stats peak=%.3f avg=%.3f rms=%.1f feat=%.3f",
                peak,
                average,
                rmsDb,
                featureMax,
            )
    }
}
