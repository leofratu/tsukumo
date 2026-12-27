package app.tsukumo.live.reminders

/**
 * Cola de acciones del usuario por enviar a Core («visto», «posponer»): qué se
 * encola, cuál sale, cuándo se reintenta y cuál se descarta.
 *
 * La lista persistida vive en [ReminderState]; aquí entra y sale por parámetro.
 * Solo recuerda qué acciones están en vuelo y cuáles fueron reemplazadas
 * mientras lo estaban.
 *
 * No tiene candado propio: [ReminderEngine] la usa solo con el suyo tomado.
 */
internal class PendingActions {
    private val inFlight = mutableSetOf<String>()
    private val superseded = mutableSetOf<String>()

    fun occurrences(actions: List<PendingAction>, type: ReminderActionType): Set<String> =
        actions
            .filter { it.type == type }
            .map { it.key.ocurrencia }
            .toSet()

    fun has(actions: List<PendingAction>, oc: String, type: ReminderActionType): Boolean =
        actions.any { it.key.ocurrencia == oc && it.type == type }

    fun hasOtherVisto(actions: List<PendingAction>, action: PendingAction): Boolean =
        actions.any {
            it.key.ocurrencia == action.key.ocurrencia &&
                it.type == ReminderActionType.VISTO &&
                it.actionId != action.actionId
        }

    /**
     * Cola con [action] en lugar de las de su ocurrencia, o null si ya estaba
     * encolada y no cambia nada.
     */
    fun add(actions: List<PendingAction>, action: PendingAction): List<PendingAction>? {
        val oc = action.key.ocurrencia
        val identical = actions.any {
            it.key.ocurrencia == oc && it.actionId == action.actionId
        }
        if (identical) return null
        val replaced = actions.filter { it.key.ocurrencia == oc }
        for (old in replaced) {
            if (old.actionId in inFlight) superseded += old.actionId
        }
        val kept = actions.filter { it.key.ocurrencia != oc }
        return kept + action
    }

    fun shiftClock(actions: List<PendingAction>, jump: Long): List<PendingAction> =
        actions.map {
            it.copy(
                queuedAtMillis = it.queuedAtMillis + jump,
                nextAttemptAtMillis = it.nextAttemptAtMillis + jump,
                targetAtMillis = it.targetAtMillis + jump,
            )
        }

    /** Las que todavía no cumplen el plazo para enviarse. */
    fun alive(actions: List<PendingAction>, now: Long): List<PendingAction> =
        actions.filter {
            it.queuedAtMillis + ReminderEngine.ACTION_EXPIRE_MS >= now
        }

    /** Las que la poda conserva. */
    fun unpruned(actions: List<PendingAction>, now: Long): List<PendingAction> =
        actions.filter {
            now - it.queuedAtMillis <= ReminderEngine.ACTION_EXPIRE_MS
        }

    /** Descarta los «posponer» sin enviar de ocurrencias ya terminadas. */
    fun withoutFinishedPostpones(
        actions: List<PendingAction>,
        finished: (String) -> Boolean,
    ): List<PendingAction> =
        actions.filterNot { action ->
            action.type == ReminderActionType.POSPONER &&
                action.actionId !in inFlight &&
                finished(action.key.ocurrencia)
        }

    /** Descarta el «posponer» sin enviar de la ocurrencia [oc]. */
    fun withoutPostpone(actions: List<PendingAction>, oc: String): List<PendingAction> =
        actions.filterNot {
            it.key.ocurrencia == oc &&
                it.type == ReminderActionType.POSPONER &&
                it.actionId !in inFlight
        }

    /** Toma la siguiente acción que ya toca enviar y la deja en vuelo. */
    fun takeNext(actions: List<PendingAction>, now: Long): List<PendingAction> {
        val runnable = actions
            .filter { it.nextAttemptAtMillis <= now && it.actionId !in inFlight }
            .sortedBy { it.queuedAtMillis }
            .take(1)
        for (a in runnable) inFlight += a.actionId
        return runnable
    }

    /** Llegó el resultado de una acción; true si otra la había reemplazado. */
    fun finish(actionId: String): Boolean {
        inFlight.remove(actionId)
        return superseded.remove(actionId)
    }

    /** Nada queda en vuelo: todo lo pendiente se puede volver a tomar. */
    fun releaseAll() {
        inFlight.clear()
    }

    /** La acción tras un envío fallido, con la espera que le toca. */
    fun retried(action: PendingAction, clock: () -> Long): PendingAction {
        val attempts = action.attempts + 1
        return action.copy(
            attempts = attempts,
            nextAttemptAtMillis = clock() + retryDelayMs(attempts),
        )
    }

    /**
     * La acción tras saber que Core tiene otro vencimiento, anterior al pedido:
     * se reintenta de inmediato unas pocas veces y después con espera.
     */
    fun rebased(action: PendingAction, vencimiento: Long, clock: () -> Long): PendingAction {
        val attempts = action.attempts + 1
        val delay = if (attempts <= ReminderEngine.MAX_STALE_POSTPONE_RETRIES) {
            0L
        } else {
            retryDelayMs(attempts)
        }
        return action.copy(
            expectedVencimiento = vencimiento,
            attempts = attempts,
            nextAttemptAtMillis = clock() + delay,
        )
    }

    /** Cuánto falta para cada reintento que aún no toca. */
    fun retryWaitsMs(actions: List<PendingAction>, now: Long): List<Long> =
        actions
            .filter { it.actionId !in inFlight && it.nextAttemptAtMillis > now }
            .map { it.nextAttemptAtMillis - now }

    private fun retryDelayMs(attempts: Int): Long {
        val shift = (attempts - 1).coerceIn(0, 6)
        return minOf(
            ReminderEngine.ACTION_RETRY_BASE_MS shl shift,
            ReminderEngine.ACTION_RETRY_MAX_MS,
        )
    }
}
