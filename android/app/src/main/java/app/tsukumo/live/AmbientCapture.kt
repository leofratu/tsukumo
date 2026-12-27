package app.tsukumo.live

import app.tsukumo.live.anillo.PcmRingBuffer

/** Constants and pure rotation logic for the debug ambient capture. */
object AmbientCapture {
    const val SAMPLE_RATE = PcmRingBuffer.SAMPLE_RATE
    const val BYTES_PER_SAMPLE = PcmRingBuffer.BYTES_PER_SAMPLE
    const val CHUNK_SECONDS = 300
    const val DEFAULT_MINUTES = 30
    const val MAX_MINUTES = 120
    const val MAX_BYTES = 150L * 1024 * 1024
    const val PREFIX = "amb-"

    fun clampMinutes(requested: Int?): Int = when {
        requested == null -> DEFAULT_MINUTES
        requested < 1 -> 1
        requested > MAX_MINUTES -> MAX_MINUTES
        else -> requested
    }

    fun chunkBytes(
        sampleRate: Int = SAMPLE_RATE,
        bytesPerSample: Int = BYTES_PER_SAMPLE,
        seconds: Int = CHUNK_SECONDS,
    ): Int = sampleRate * bytesPerSample * seconds

    fun totalBytes(
        minutes: Int,
        sampleRate: Int = SAMPLE_RATE,
        bytesPerSample: Int = BYTES_PER_SAMPLE,
    ): Long = sampleRate.toLong() * bytesPerSample * 60L * clampMinutes(minutes)

    fun fileName(epochMillis: Long, index: Int): String = "${PREFIX}${epochMillis}-${index}.wav"

    fun epochMillisOf(name: String): Long? {
        if (!name.startsWith(PREFIX)) return null
        return name.removePrefix(PREFIX).substringBefore('-').toLongOrNull()
    }
}

/**
 * Decides when a continuous ambient stream must close its current five-minute
 * chunk, and when the overall cap has been reached. Bytes beyond the remaining
 * total are refused through [remainingTotal] so the writer can trim them.
 */
class AmbientRotator(
    private val chunkBytes: Long,
    private val totalBytes: Long,
) {
    enum class Rotation { NONE, ROTATE, STOP }

    init {
        require(chunkBytes > 0) { "chunkBytes must be positive" }
        require(totalBytes > 0) { "totalBytes must be positive" }
    }

    var chunkWritten = 0L
        private set
    var totalWritten = 0L
        private set

    val finished: Boolean get() = totalWritten >= totalBytes
    val remainingTotal: Long get() = (totalBytes - totalWritten).coerceAtLeast(0)

    fun accept(count: Int): Rotation {
        require(count >= 0) { "count must not be negative" }
        if (finished) return Rotation.STOP
        val written = minOf(count.toLong(), remainingTotal)
        chunkWritten += written
        totalWritten += written
        return when {
            totalWritten >= totalBytes -> Rotation.STOP
            chunkWritten >= chunkBytes -> {
                chunkWritten = 0
                Rotation.ROTATE
            }
            else -> Rotation.NONE
        }
    }
}
