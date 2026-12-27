package app.tsukumo.live.webrtc

/** Respuesta de `POST /v1/live/session/{id}/renew`. */
sealed interface RenewOutcome {
    /** 200 con el vencimiento total, contado desde que se abrió la sesión. */
    data class Extended(val maxSeconds: Int) : RenewOutcome

    /** 402: no hay presupuesto; la sesión vive hasta su vencimiento actual. */
    data object Budget : RenewOutcome

    /** 404/409 (o un token rechazado): la sesión ya no existe o venció. */
    data object NotFound : RenewOutcome

    /** Fallo de red o del servidor: se reintenta mientras quede tiempo. */
    data object Network : RenewOutcome

    /** El proveedor no renueva (GPT-Live): la sesión sigue como hoy. */
    data object Unsupported : RenewOutcome
}

/**
 * Renovación de una sesión Live renovable, sin hilos propios.
 *
 * Renueva cuando falta menos de la mitad del tramo vigente (con un tramo de
 * 120 s renueva al quedar ~60 s), mueve el vencimiento local al `max_seconds`
 * total devuelto y cierra al vencer con `budget` o `expired`. Un fallo de red
 * se reintenta con espera corta mientras quede tiempo; 402/404/409 no se
 * insisten. Las peticiones salen por [dispatchNetwork], nunca por el hilo de
 * señalización.
 *
 * Todo el estado mutable vive detrás de un único lock: los tres hilos que lo
 * tocan (señalización, agenda y red) nunca ven un estado a medias.
 *
 * [schedule] y [dispatchNetwork] se inyectan para probar la lógica con reloj y
 * agenda falsos.
 */
internal class SessionRenewal(
    private val renewable: Boolean,
    initialCapSeconds: Long,
    private val clockMs: () -> Long,
    private val schedule: (delayMs: Long, task: () -> Unit) -> Unit,
    private val dispatchNetwork: (() -> Unit) -> Unit,
    private val renew: () -> RenewOutcome,
    private val onExtended: (Int) -> Unit,
    private val onExpired: (String) -> Unit,
) {
    private val lock = Any()
    private val startedAtMs = clockMs()

    private var deadlineSeconds = initialCapSeconds
    private var segmentSeconds = initialCapSeconds
    private var closed = false
    private var renewing = false
    private var renewalStopped = false
    private var refusedReason: String? = null
    private var expiryGeneration = 0L

    fun start() {
        synchronized(lock) {
            scheduleExpiry()
            if (renewable) scheduleRenewTick()
        }
    }

    /** El cierre ya se pidió: no se agenda nada más ni se atiende una respuesta tardía. */
    fun onClosed() {
        synchronized(lock) { closed = true }
    }

    private fun elapsedMs(): Long = clockMs() - startedAtMs

    private fun scheduleExpiry() {
        val generation = ++expiryGeneration
        val delay = maxOf(0L, deadlineSeconds * 1_000L - elapsedMs())
        schedule(delay) {
            val reason = synchronized(lock) {
                if (closed || generation != expiryGeneration) return@synchronized null
                closed = true
                refusedReason ?: ConversationCloseReason.EXPIRED.wire
            }
            if (reason != null) onExpired(reason)
        }
    }

    private fun scheduleRenewTick() {
        if (closed || renewalStopped) return
        val renewAtMs = deadlineSeconds * 1_000L - segmentSeconds * 1_000L / 2
        val left = renewAtMs - elapsedMs()
        val delay = if (left > 0) left else retryDelayMs()
        schedule(delay) { tick() }
    }

    private fun tick() {
        synchronized(lock) {
            if (closed || renewalStopped || renewing) return
            val remainingMs = deadlineSeconds * 1_000L - elapsedMs()
            if (remainingMs <= 0) return
            // Más de la mitad del tramo vigente todavía: no toca renovar.
            if (remainingMs * 2 > segmentSeconds * 1_000L) {
                scheduleRenewTick()
                return
            }
            renewing = true
        }
        dispatchNetwork {
            val outcome = try {
                renew()
            } catch (_: Throwable) {
                RenewOutcome.Network
            }
            handle(outcome)
        }
    }

    private fun handle(outcome: RenewOutcome) {
        var extendedTo: Int? = null
        var nextAttemptMs: Long? = null
        synchronized(lock) {
            if (closed) return
            renewing = false
            when (outcome) {
                is RenewOutcome.Extended -> {
                    if (outcome.maxSeconds <= deadlineSeconds) {
                        // Core no movió el vencimiento (respuesta idempotente o
                        // demasiado temprana): reintentar, sin tocar el plazo.
                        val renewAtMs = deadlineSeconds * 1_000L - segmentSeconds * 1_000L / 2
                        val left = renewAtMs - elapsedMs()
                        nextAttemptMs = if (left > 0) left else retryDelayMs()
                    } else {
                        val grew = outcome.maxSeconds - deadlineSeconds
                        deadlineSeconds = outcome.maxSeconds.toLong()
                        if (grew > 0) segmentSeconds = grew
                        // Invalida el vencimiento viejo en el mismo bloque que
                        // mueve el plazo: si venciera antes de agendar el
                        // nuevo, cerraría una sesión recién renovada.
                        expiryGeneration += 1
                        extendedTo = outcome.maxSeconds
                    }
                }
                RenewOutcome.Budget -> {
                    renewalStopped = true
                    refusedReason = ConversationCloseReason.BUDGET.wire
                }
                RenewOutcome.NotFound -> {
                    renewalStopped = true
                    refusedReason = ConversationCloseReason.EXPIRED.wire
                }
                RenewOutcome.Unsupported -> renewalStopped = true
                RenewOutcome.Network -> {
                    val remainingMs = deadlineSeconds * 1_000L - elapsedMs()
                    if (remainingMs > RETRY_MS) nextAttemptMs = RETRY_MS
                }
            }
        }
        val advanced = extendedTo
        if (advanced != null) {
            // Un fallo al avisar (por ejemplo, desde onStatus) no puede dejar
            // la sesión sin vencimiento ni sin la próxima renovación.
            runCatching { onExtended(advanced) }
            synchronized(lock) {
                if (closed) return
                scheduleExpiry()
                scheduleRenewTick()
            }
            return
        }
        nextAttemptMs?.let { delay -> schedule(delay) { tick() } }
    }

    /** Nunca reintentar en bucle: al menos un cuarto del tramo entre intentos. */
    private fun retryDelayMs(): Long = maxOf(RETRY_MS, segmentSeconds * 1_000L / 4)

    private companion object {
        const val RETRY_MS = 2_000L
    }
}
