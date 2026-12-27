package app.tsukumo.live.escucha

import app.tsukumo.live.webrtc.LiveSessionStateMachine
import java.util.concurrent.atomic.AtomicReference

/**
 * Estado de la escucha que leen la pantalla, el arranque y los recordatorios,
 * sin depender del servicio que lo escribe.
 */
object ListeningStatus {
    /** El servicio lo conecta a su sesión; antes de eso no hay detector. */
    @Volatile internal var detectorRunning: () -> Boolean = { false }

    val isRunning: Boolean get() = detectorRunning() || isLiveSessionActive

    /**
     * The service is in its foreground slot while it waits to reopen the
     * microphone after a kill. [isRunning] is false during that wait (no
     * detector yet), so the app uses this to say "volviendo a escuchar"
     * instead of a stopped state that would be a lie. Giving up clears it
     * before the service stops.
     */
    internal val restartWait = RestartWait()
    val restartPending: Boolean get() = restartWait.pending

    private data class Live(val state: String, val detail: String?, val sequence: Long)

    private val live = AtomicReference(Live(LiveSessionStateMachine.State.IDLE.name, null, 0))

    val lastLiveState: String get() = live.get().state

    val lastLiveDetail: String? get() = live.get().detail

    val isLiveSessionActive: Boolean
        get() = lastLiveState != LiveSessionStateMachine.State.IDLE.name

    /**
     * Guarda el aviso salvo que ya haya uno más nuevo; devuelve si lo guardó.
     */
    internal fun recordLiveState(transition: LiveSessionStateMachine.Transition): Boolean {
        val next = Live(transition.to.name, transition.detail, transition.sequence)
        do {
            val current = live.get()
            if (next.sequence < current.sequence) return false
        } while (!live.compareAndSet(current, next))
        return true
    }
}

/**
 * The "restart is waiting" marker shown to the app. Giving up clears it
 * before the service stops, so a reboot or a kill cannot leave the app saying
 * "volviendo a escuchar" with no callback pending.
 */
class RestartWait {
    @Volatile var pending: Boolean = false
        private set

    fun markPending() {
        pending = true
    }

    fun clear() {
        pending = false
    }

    fun giveUp(onGiveUp: () -> Unit) {
        pending = false
        onGiveUp()
    }
}
