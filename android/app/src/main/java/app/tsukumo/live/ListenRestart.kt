package app.tsukumo.live

/**
 * Wait before reopening the microphone after the system killed the service.
 * The first restart is immediate (a normal process death), then the wait
 * grows so a repeated crash cannot spin the detector in a tight loop.
 */
object ListenRestart {
    /** Attempt index 0 is the first restart after a kill. */
    private val DELAYS_MS = longArrayOf(0L, 1_000L, 5_000L, 15_000L, 60_000L)

    fun delayMillis(attempt: Int): Long =
        DELAYS_MS[attempt.coerceIn(0, DELAYS_MS.lastIndex)]

    /**
     * A session that just opened says nothing about a service that dies a few
     * seconds later. The counter only clears after this much uninterrupted
     * listening, so a crash loop keeps growing the wait.
     */
    const val STABLE_LISTENING_MS = 60_000L
}

/**
 * The one rule for opening the microphone, shared by `startListening`,
 * `restartAfterKill` and the delayed restart. A detector session may share
 * the microphone with nobody: during a WebRTC conversation the detector is
 * detached while WebRTC owns the audio, and the wake-word delivery has
 * already taken the microphone even before the live state leaves IDLE.
 * Without this rule any of those entry points would open a second
 * `AudioRecord` and a second `WakeWordEngine`.
 */
object ListenGate {
    fun canOpenMicrophone(
        detectorActive: Boolean,
        liveActive: Boolean,
        deliveryActive: Boolean,
    ): Boolean = !detectorActive && !liveActive && !deliveryActive
}

/**
 * A start was dropped only because a WebRTC session still closing owned the
 * microphone (the live state had not reached IDLE yet, and the session object
 * may belong to a previous service instance). The marker survives that drop
 * and is consumed once by the IDLE transition, so the deferred start runs in
 * this instance and never twice.
 */
class IdleResume {
    @Volatile var pending: Boolean = false
        private set

    fun defer() {
        pending = true
    }

    fun cancel() {
        pending = false
    }

    /** Returns true once per [defer], clearing the marker. */
    fun consume(): Boolean {
        val wasPending = pending
        pending = false
        return wasPending
    }
}

/**
 * What a deferred start does when the live session reaches IDLE. The service
 * consumes the marker first and then applies this decision, so a closing
 * session can never leave a foreground service listening to nobody: if the
 * request was dropped meanwhile, the service stops instead of waiting.
 */
object IdleResumeAction {
    enum class Result { NOTHING, WAIT, STOP, RESUME }

    fun afterIdle(
        pending: Boolean,
        serviceDestroyed: Boolean,
        listeningRequested: Boolean,
        otherOwnerActive: Boolean,
    ): Result = when {
        !pending -> Result.NOTHING
        serviceDestroyed -> Result.NOTHING
        !listeningRequested -> Result.STOP
        otherOwnerActive -> Result.WAIT
        else -> Result.RESUME
    }
}

/**
 * Fires once after [ListenRestart.STABLE_LISTENING_MS] on the same poster the
 * service cancels, so a finished session never clears a newer one's counter.
 * Scheduling twice replaces the previous callback instead of stacking it.
 */
class StableListeningTimer(
    private val poster: ListenRestartScheduler.Poster,
    private val onStable: () -> Unit,
) {
    private val clear = Runnable { onStable() }

    fun schedule() {
        poster.remove(clear)
        poster.postDelayed(clear, ListenRestart.STABLE_LISTENING_MS)
    }

    fun cancel() {
        poster.remove(clear)
    }
}
