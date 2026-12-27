package app.tsukumo.live

/**
 * The one delayed restart after the system killed the service. Scheduling and
 * cancelling go through the same [Poster], so ordering the stop really removes
 * the pending callback instead of posting on one handler and clearing another.
 * The callback re-checks [canStart] because the service may already be gone
 * when it runs.
 */
class ListenRestartScheduler(
    private val poster: Poster,
    private val canStart: () -> Boolean,
    private val start: () -> Unit,
    private val onGiveUp: () -> Unit = {},
) {
    interface Poster {
        fun postDelayed(work: Runnable, delayMillis: Long)
        fun remove(work: Runnable)
    }

    var pending = false
        private set

    private val restart = Runnable {
        pending = false
        if (canStart()) start() else onGiveUp()
    }

    fun schedule(delayMillis: Long) {
        // One scheduler, one pending callback: a second schedule replaces the
        // first instead of leaving two restarts racing for the service.
        poster.remove(restart)
        pending = true
        poster.postDelayed(restart, delayMillis)
    }

    fun cancel() {
        pending = false
        poster.remove(restart)
    }
}
