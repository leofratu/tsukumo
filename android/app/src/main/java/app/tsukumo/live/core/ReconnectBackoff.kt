package app.tsukumo.live.core

/**
 * Bounded exponential backoff for the Core SSE stream.
 * The contract does not define `Last-Event-ID` on this channel, so a drop
 * waits and reconnects without asking Core to replay events.
 */
class ReconnectBackoff(
    private val initialMs: Long = INITIAL_MS,
    private val capMs: Long = CAP_MS,
    private val multiplier: Int = 2,
) {
    private var current = initialMs

    init {
        require(initialMs > 0)
        require(capMs >= initialMs)
        require(multiplier >= 2)
    }

    fun nextDelayMs(): Long {
        val delay = current
        val grown = current * multiplier
        current = if (grown > capMs || grown < current) capMs else grown
        return delay
    }

    fun reset() {
        current = initialMs
    }

    companion object {
        const val INITIAL_MS = 1_000L
        const val CAP_MS = 30_000L
    }
}
