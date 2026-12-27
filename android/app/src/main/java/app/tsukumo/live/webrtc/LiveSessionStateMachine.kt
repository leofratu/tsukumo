package app.tsukumo.live.webrtc

import java.util.concurrent.atomic.AtomicLong

/**
 * Maquina de estados del ciclo de vida de una sesion WebRTC disparada por la
 * palabra clave. Garantiza que:
 * - Solo existe una sesion activa por vez (desde [State.IDLE] a [State.CREATING_OFFER]).
 * - El `RTCPeerConnection` se crea unicamente al entrar en [State.CREATING_OFFER],
 *   nunca al arrancar el servicio.
 * - Cualquier fallo o cierre termina devolviendo el estado a [State.IDLE] tras
 *   liberar recursos.
 */
class LiveSessionStateMachine(
    private val onTransition: (Transition) -> Unit = {},
) {
    enum class State {
        IDLE,
        CREATING_OFFER,
        EXCHANGING_SDP,
        CONNECTING,
        DRAINING_RING,
        HANDOVER,
        LIVE,
        CLOSING,
        FAILED,
    }

    data class Transition(
        val from: State,
        val to: State,
        val detail: String? = null,
        /**
         * Orden en que cambió el estado, común a todas las máquinas del
         * proceso. Los avisos salen fuera del candado y pueden llegar cruzados:
         * quien guarda el estado descarta el que tenga un número menor.
         */
        val sequence: Long,
    )

    private val lock = Any()

    @Volatile
    var state: State = State.IDLE
        private set

    @Volatile
    var lastError: String? = null
        private set

    @Volatile
    var activeSessionId: String? = null
        private set

    val isActive: Boolean
        get() = synchronized(lock) { state != State.IDLE }

    /**
     * Intenta tomar el turno de sesion desde [State.IDLE]. Devuelve `false` si
     * ya hay una sesion en curso, impidiendo crear un segundo `PeerConnection`.
     */
    fun tryBeginTrigger(detail: String? = null): Boolean {
        val transition = synchronized(lock) {
            if (state != State.IDLE) return false
            lastError = null
            activeSessionId = null
            val t = numbered(State.IDLE, State.CREATING_OFFER, detail)
            state = State.CREATING_OFFER
            t
        }
        onTransition(transition)
        return true
    }

    fun onOfferCreated(): Boolean = advance(
        allowedFrom = setOf(State.CREATING_OFFER),
        to = State.EXCHANGING_SDP,
    )

    fun onAnswerReceived(sessionId: String): Boolean {
        val transition = synchronized(lock) {
            if (state != State.EXCHANGING_SDP) return false
            activeSessionId = sessionId
            val t = numbered(state, State.CONNECTING, sessionId)
            state = State.CONNECTING
            t
        }
        onTransition(transition)
        return true
    }

    fun onConnected(): Boolean = advance(
        allowedFrom = setOf(State.CONNECTING),
        to = State.DRAINING_RING,
    )

    fun onFeederPhase(phase: HandoverFeeder.Phase): Boolean = when (phase) {
        HandoverFeeder.Phase.DRAINING_RING -> advance(
            allowedFrom = setOf(State.CONNECTING, State.DRAINING_RING),
            to = State.DRAINING_RING,
        )
        HandoverFeeder.Phase.HANDOVER_PENDING -> advance(
            allowedFrom = setOf(State.DRAINING_RING),
            to = State.HANDOVER,
        )
        HandoverFeeder.Phase.LIVE -> advance(
            allowedFrom = setOf(State.HANDOVER),
            to = State.LIVE,
        )
        HandoverFeeder.Phase.COMPLETED -> beginClosing("vaciado y vivo completados")
        HandoverFeeder.Phase.FAILED -> false
    }

    fun beginClosing(reason: String? = null): Boolean = advance(
        allowedFrom = setOf(
            State.CREATING_OFFER,
            State.EXCHANGING_SDP,
            State.CONNECTING,
            State.DRAINING_RING,
            State.HANDOVER,
            State.LIVE,
        ),
        to = State.CLOSING,
        detail = reason,
    )

    fun fail(reason: String): Boolean {
        val transition = synchronized(lock) {
            if (state == State.IDLE || state == State.FAILED || state == State.CLOSING) {
                return false
            }
            lastError = reason
            val t = numbered(state, State.FAILED, reason)
            state = State.FAILED
            t
        }
        onTransition(transition)
        return true
    }

    /** Vuelve a [State.IDLE] una vez liberados PeerConnection, audio y detector. */
    fun resetToIdle(detail: String? = null): Boolean {
        val transition = synchronized(lock) {
            if (state == State.IDLE) return false
            val t = numbered(state, State.IDLE, detail)
            state = State.IDLE
            activeSessionId = null
            t
        }
        onTransition(transition)
        return true
    }

    private fun numbered(from: State, to: State, detail: String?) =
        Transition(from, to, detail, lastSequence.incrementAndGet())

    private fun advance(
        allowedFrom: Set<State>,
        to: State,
        detail: String? = null,
    ): Boolean {
        val transition = synchronized(lock) {
            if (state !in allowedFrom || state == to) return false
            val t = numbered(state, to, detail)
            state = to
            t
        }
        onTransition(transition)
        return true
    }

    private companion object {
        /** Del proceso y no de la máquina: cada servicio crea la suya. */
        val lastSequence = AtomicLong()
    }
}
