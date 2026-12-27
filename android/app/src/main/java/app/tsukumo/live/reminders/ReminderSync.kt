package app.tsukumo.live.reminders

import app.tsukumo.live.core.StoredEnrollment
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * Orquesta la conversación con Core y las acciones pendientes fuera del motor
 * puro. Todo lo que puede fallar por red o disco se ejecuta desde el hilo
 * trabajador del runtime y nunca escapa hacia el hilo principal.
 */
class ReminderSync(
    private val engine: ReminderEngine,
    private val client: CoreRemindersClient,
    private val enrollment: () -> StoredEnrollment?,
    private val isListening: () -> Boolean = { true },
    private val monotonicClock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val actionLock = Any()

    fun poll(): Boolean {
        val stored = enrollment() ?: return false
        var attempts = 0
        var actionsOk = true
        while (attempts < MAX_STALE_RETRIES) {
            val token = engine.beginPoll()
            val fetch = client.fetch(stored)
            actionsOk = drainActions(stored)
            when (engine.applyPoll(token, fetch)) {
                PollApplyResult.APPLIED,
                PollApplyResult.IGNORED,
                PollApplyResult.SUPERSEDED,
                -> return actionsOk
                PollApplyResult.STALE_REVISION -> attempts += 1
            }
        }
        return actionsOk
    }

    fun safePoll(): Boolean = try {
        poll()
    } catch (_: Throwable) {
        false
    }

    fun drainActions(): Boolean {
        val stored = enrollment() ?: return false
        return drainActions(stored)
    }

    fun safeDrainActions(): Boolean = try {
        drainActions()
    } catch (_: Throwable) {
        false
    }

    fun quickCheck(key: ReminderKey) {
        if (isListening()) return
        val stored = enrollment() ?: return
        try {
            val deadline = monotonicClock() + QUICK_POLL_TIMEOUT_MS
            var attempts = 0
            while (attempts < MAX_STALE_RETRIES) {
                val remaining = deadline - monotonicClock()
                if (remaining <= 0L) break
                val token = engine.beginPoll()
                val fetch = fetchWithin(stored, remaining.toInt()) ?: break
                val result = engine.applyPoll(token, fetch)
                if (result != PollApplyResult.STALE_REVISION) break
                attempts += 1
            }
        } catch (_: Throwable) {
            // Si Core no responde a tiempo, suena igual lo programado.
        }
    }

    private fun fetchWithin(stored: StoredEnrollment, timeoutMs: Int): RemindersFetch? {
        if (timeoutMs <= 0) return null
        val task = FutureTask { client.fetch(stored, timeoutMs) }
        Thread(task, "reminder-quick").apply {
            isDaemon = true
            start()
        }
        return try {
            task.get(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            task.cancel(true)
            null
        }
    }

    fun safeQuickCheck(key: ReminderKey) {
        try {
            quickCheck(key)
        } catch (_: Throwable) {
            // El hilo de red no puede tumbar la escucha ni la app.
        }
    }

    private fun drainActions(stored: StoredEnrollment): Boolean {
        synchronized(actionLock) {
            while (true) {
                val action = engine.takeRunnableActions().firstOrNull() ?: return true
                val outcome = try {
                    when (action.type) {
                        ReminderActionType.VISTO -> client.visto(stored, action.key.ocurrencia)
                        ReminderActionType.POSPONER -> client.posponer(
                            stored,
                            action.key.ocurrencia,
                            action.minutos,
                            vencimiento = action.hasta?.let {
                                action.expectedVencimiento ?: action.key.vencimiento
                            },
                            hasta = action.hasta,
                        )
                    }
                } catch (_: Throwable) {
                    ReminderActionOutcome.Retry
                }
                engine.onActionOutcome(action, outcome)
                if (outcome == ReminderActionOutcome.Unauthorized) return false
            }
        }
    }

    companion object {
        const val QUICK_POLL_TIMEOUT_MS = 3_000
        private const val MAX_STALE_RETRIES = 3
    }
}
