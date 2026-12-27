package app.tsukumo.live

import app.tsukumo.live.anillo.PcmRingBuffer

/**
 * Pure arithmetic for a detection clip: the last [PRE_SECONDS] of PCM before
 * the detection plus the [POST_SECONDS] that follow it, in even-aligned
 * 16-bit mono bytes.
 */
object DetectionClip {
    const val PRE_SECONDS = 3
    const val POST_SECONDS = 1
    const val MAX_FILES = 300

    data class Plan(val preBytes: Int, val postBytes: Int) {
        val totalBytes: Int get() = preBytes + postBytes
    }

    fun plan(
        sampleRate: Int = PcmRingBuffer.SAMPLE_RATE,
        bytesPerSample: Int = PcmRingBuffer.BYTES_PER_SAMPLE,
        preSeconds: Int = PRE_SECONDS,
        postSeconds: Int = POST_SECONDS,
    ): Plan {
        require(sampleRate > 0 && bytesPerSample > 0) {
            "sample rate and sample size must be positive"
        }
        require(preSeconds >= 0 && postSeconds >= 0) {
            "clip windows must not be negative"
        }
        val unit = sampleRate * bytesPerSample
        return Plan(unit * preSeconds, unit * postSeconds)
    }

    /** The newest [preBytes] of [snapshot], aligned to whole samples. */
    fun preRoll(snapshot: ByteArray, preBytes: Int): ByteArray {
        require(preBytes >= 0) { "preBytes must not be negative" }
        val end = snapshot.size and 1.inv()
        val wanted = minOf(preBytes, end) and 1.inv()
        return snapshot.copyOfRange(end - wanted, end)
    }

    /**
     * How many of the [filled] post-detection bytes belong in the clip: whole
     * samples only, never more than [plan].
     */
    fun postLength(filled: Int, plan: Plan): Int =
        minOf(filled, plan.postBytes).coerceAtLeast(0) and 1.inv()

    fun isComplete(filled: Int, plan: Plan): Boolean = filled >= plan.postBytes
}
