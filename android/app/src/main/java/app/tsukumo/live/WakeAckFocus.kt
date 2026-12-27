package app.tsukumo.live

/**
 * Ducking focus for one short acknowledgement.
 *
 * The owner serializes [play] and [release]. [WakeAckPlayer] does that by
 * running both on its own thread. A second [play] while focus is already
 * held does not ask again, so a refused request cannot drop the grant from
 * the first one. Playback still starts when the request is refused. If
 * restarting playback throws, a grant this session still holds is abandoned
 * and the exception is rethrown: the timer was already cancelled, so leaving
 * the grant would leak the duck until the next [release].
 *
 * [Scheduler.schedule] must not run its callback inline.
 */
class WakeAckFocus(
    private val scheduler: Scheduler,
    private val focus: FocusClient,
    private val playback: Playback,
) {
    /** Posts the abandon callback and drops any callback still waiting. */
    interface Scheduler {
        fun schedule(delayMs: Long, callback: () -> Unit)
        fun cancel()
    }

    /** One transient duck. [abandon] is only called after a granted [request]. */
    interface FocusClient {
        /** @return true when this call was granted. */
        fun request(): Boolean
        fun abandon()
    }

    /** Rewind if needed, then start. May throw [RuntimeException]. */
    fun interface Playback {
        fun play()
    }

    val holding: Boolean
        get() = focusHeld

    private var released = false
    private var focusHeld = false
    private var generation = 0

    fun play() {
        if (released) return
        val generation = ++this.generation
        scheduler.cancel()
        if (!focusHeld) focusHeld = focus.request()
        try {
            playback.play()
        } catch (e: RuntimeException) {
            abandonFocus()
            throw e
        }
        if (focusHeld) {
            scheduler.schedule(HOLD_MS) { onHoldElapsed(generation) }
        }
    }

    fun release() {
        if (released) return
        released = true
        generation++
        scheduler.cancel()
        abandonFocus()
    }

    private fun onHoldElapsed(generation: Int) {
        if (generation == this.generation) abandonFocus()
    }

    private fun abandonFocus() {
        if (!focusHeld) return
        focusHeld = false
        focus.abandon()
    }

    companion object {
        /**
         * Extra wait so the mixer, the HAL or a Bluetooth hop can finish the
         * buffer after playback has already accepted it.
         */
        const val MIXER_MARGIN_MS = 100L

        /** Tone length plus [MIXER_MARGIN_MS], counted from the [play] call. */
        val HOLD_MS: Long = WakeAckTone.DURATION_MS.toLong() + MIXER_MARGIN_MS
    }
}
