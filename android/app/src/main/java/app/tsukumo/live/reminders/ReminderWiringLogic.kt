package app.tsukumo.live.reminders

import java.util.concurrent.atomic.AtomicBoolean

/** Parseo y despacho puro de los intents de recordatorios. */
object ReminderReceiverLogic {
    const val ACTION_TIME_SET = "android.intent.action.TIME_SET"
    const val ACTION_TIMEZONE_CHANGED = "android.intent.action.TIMEZONE_CHANGED"
    const val ACTION_VISTO = "app.tsukumo.live.REMINDER_VISTO"
    const val ACTION_POSPONER = "app.tsukumo.live.REMINDER_POSPONER"
    const val ACTION_ALARM = "app.tsukumo.live.REMINDER_ALARM"

    fun actionType(action: String?): ReminderActionType? = when (action) {
        ACTION_VISTO -> ReminderActionType.VISTO
        ACTION_POSPONER -> ReminderActionType.POSPONER
        else -> null
    }

    fun onAlarmAction(action: String?, key: ReminderKey?, startAlarm: (ReminderKey) -> Unit) {
        if (action == ACTION_ALARM && key != null) startAlarm(key)
    }

    fun onTimeChanged(action: String?, onChanged: () -> Unit) {
        if (action == ACTION_TIME_SET || action == ACTION_TIMEZONE_CHANGED) onChanged()
    }

    fun onAction(
        action: String?,
        key: ReminderKey?,
        onAction: (ReminderKey, ReminderActionType) -> Unit,
    ) {
        val type = actionType(action) ?: return
        if (key != null) onAction(key, type)
    }
}

/**
 * Mantiene abierto un receptor hasta que [run] sepa que la pulsación quedó
 * guardada: si termina antes, el sistema puede matar el proceso y perderla.
 */
object ReminderBroadcastHold {
    /** Menos que los 10 s tras los que el sistema da por colgado a un receptor. */
    const val LIMIT_MS = 8_000L

    fun run(
        finish: () -> Unit,
        postDelayed: (Long, () -> Unit) -> Unit,
        action: (done: () -> Unit) -> Unit,
    ) {
        val open = AtomicBoolean(true)
        // Cerrar dos veces un broadcast lanza una excepción.
        val close = { if (open.compareAndSet(true, false)) finish() }
        postDelayed(LIMIT_MS, close)
        try {
            action(close)
        } catch (e: Throwable) {
            close()
            throw e
        }
    }
}

/**
 * Programa el tick interno del motor aunque la escucha esté detenida: el
 * turno de sonido, la cola y los diferidos vencen con el reloj del motor.
 */
class ReminderTickScheduler {
    @Suppress("UNUSED_PARAMETER")
    fun scheduleTick(delayMs: Long?, isListening: Boolean, post: (Long) -> Unit) {
        if (delayMs == null) return
        post(if (delayMs <= 0L) 5_000L else delayMs)
    }
}

/**
 * Enganches de WakeWordService con recordatorios; se prueba en JVM con
 * contadores y deja al servicio de Android solo las llamadas.
 */
class WakeWordReminderWiring(
    private val startPolling: () -> Unit,
    private val wakeWordDetected: () -> Unit,
    private val conversationIdle: () -> Unit,
    private val stopPolling: () -> Unit,
) {
    fun onServiceCreated() {
        startPolling()
    }

    fun onWakeWordDetected() {
        wakeWordDetected()
    }

    fun onConversationOutcome(keepsConversationOpen: Boolean) {
        if (!keepsConversationOpen) conversationIdle()
    }

    fun onConversationEnded() {
        conversationIdle()
    }

    fun onServiceDestroyed() {
        stopPolling()
    }
}
