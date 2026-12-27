package app.tsukumo.live.reminders

enum class ReminderType(val apiValue: String, val label: String) {
    RECORDATORIO("recordatorio", "Recordatorio"),
    ALARMA("alarma", "Alarma"),
    TEMPORIZADOR("temporizador", "Temporizador"),
    ;

    companion object {
        fun fromApi(raw: String?): ReminderType? = when (raw?.trim()?.lowercase()) {
            "recordatorio" -> RECORDATORIO
            "alarma" -> ALARMA
            "temporizador" -> TEMPORIZADOR
            else -> null
        }
    }
}

enum class ReminderStatus(val apiValue: String) {
    PENDIENTE("pendiente"),
    SONANDO("sonando"),
    VENCIDO("vencido"),
    ;

    companion object {
        fun fromApi(raw: String?): ReminderStatus? = when (raw?.trim()?.lowercase()) {
            "pendiente" -> PENDIENTE
            "sonando" -> SONANDO
            "vencido" -> VENCIDO
            else -> null
        }
    }
}

/**
 * La clave de un sonido es la pareja ocurrencia + vencimiento: posponer en
 * Core conserva la ocurrencia y cambia el vencimiento.
 */
data class ReminderKey(val ocurrencia: String, val vencimiento: Long) {
    val storageKey: String get() = "$ocurrencia:$vencimiento"

    companion object {
        fun parse(raw: String): ReminderKey? {
            val at = raw.lastIndexOf(':')
            if (at <= 0 || at == raw.length - 1) return null
            val vencimiento = raw.substring(at + 1).toLongOrNull() ?: return null
            if (vencimiento <= 0L) return null
            return ReminderKey(raw.substring(0, at), vencimiento)
        }
    }
}

data class RemoteReminder(
    val ocurrencia: String,
    val tipo: ReminderType,
    val texto: String,
    val vencimiento: Long,
    val estado: ReminderStatus,
    val pospuesto: Boolean,
) {
    val key: ReminderKey get() = ReminderKey(ocurrencia, vencimiento)
}

enum class ReminderCloseReason(val apiValue: String) {
    CANCELADO("cancelado"),
    VISTO("visto"),
    AGOTADO("agotado"),
    ;

    companion object {
        fun fromApi(raw: String?): ReminderCloseReason? = when (raw?.trim()?.lowercase()) {
            "cancelado" -> CANCELADO
            "visto" -> VISTO
            "agotado" -> AGOTADO
            else -> null
        }
    }
}

data class ReminderClosure(
    val ocurrencia: String,
    val vencimiento: Long,
    val revision: Long,
    val motivo: ReminderCloseReason,
)

data class ReminderSnapshot(
    val servidor: Long,
    val recordatorios: List<RemoteReminder>,
    val cerrados: List<ReminderClosure> = emptyList(),
)

sealed class RemindersFetch {
    data class Ok(val snapshot: ReminderSnapshot) : RemindersFetch()
    data object Unauthorized : RemindersFetch()
    data object Unavailable : RemindersFetch()
}

enum class ReminderActionType {
    VISTO,
    POSPONER,
}

sealed class ReminderActionOutcome {
    data class Done(val vencimiento: Long? = null) : ReminderActionOutcome()
    data class Outdated(val vencimiento: Long) : ReminderActionOutcome()
    data object Gone : ReminderActionOutcome()
    data object Unauthorized : ReminderActionOutcome()
    data object Retry : ReminderActionOutcome()
}

data class PendingAction(
    val key: ReminderKey,
    val type: ReminderActionType,
    val minutos: Int = 10,
    val queuedAtMillis: Long,
    val attempts: Int = 0,
    val nextAttemptAtMillis: Long = queuedAtMillis,
    val targetAtMillis: Long = queuedAtMillis,
    val sentAtMillis: Long = 0L,
    val hasta: Long? = null,
    val expectedVencimiento: Long? = null,
) {
    val actionId: String get() = "${key.storageKey}|${type.name}"
}

enum class EntryPhase {
    SCHEDULED,
    QUEUED,
    DEFERRED,
    SOUNDING,
    DONE,
}

/**
 * Una sola entrada persistida por ocurrencia: su vencimiento vigente y su
 * estado (programada, esperando turno, diferida por conversación, sonando o
 * terminada). Posponer en Core o en la tablet cambia el vencimiento de esta
 * misma entrada; terminada conserva el último vencimiento para no repetirlo.
 */
data class ReminderEntry(
    val ocurrencia: String,
    val tipo: ReminderType,
    val texto: String,
    val vencimiento: Long,
    val triggerAtMillis: Long,
    val phase: EntryPhase,
    val dueAtMillis: Long = triggerAtMillis,
    val quiet: Boolean = false,
    val startedAtMillis: Long = 0L,
    val endedAtMillis: Long = 0L,
    val postponedThrough: Long = 0L,
    /** Recordatorio terminado cuyo aviso sigue esperando «Listo» o «Posponer». */
    val unattended: Boolean = false,
) {
    val key: ReminderKey get() = ReminderKey(ocurrencia, vencimiento)
}

data class ReminderState(
    val entries: List<ReminderEntry> = emptyList(),
    val pendingActions: List<PendingAction> = emptyList(),
    val serverOffsetMs: Long = 0L,
    val actionsPaused: Boolean = false,
    val savedElapsedRealtimeMs: Long = -1L,
    val listedSounding: Set<String> = emptySet(),
    val listedSoundingAtMillis: Long = 0L,
)

data class ActiveAlert(
    val key: ReminderKey,
    val tipo: ReminderType,
    val texto: String,
    val quiet: Boolean,
    val startedAtMillis: Long,
)

interface ReminderStore {
    fun load(): ReminderState
    fun save(state: ReminderState): Boolean
}

interface ReminderAlarms {
    fun schedule(key: ReminderKey, triggerAtMillis: Long)
    fun cancel(key: ReminderKey)
}

interface ReminderPlayer {
    fun play(alert: ActiveAlert)
    fun setQuiet(quiet: Boolean)
    fun stop()
}

data class PollToken(val generation: Long, val revision: Long)

enum class PollApplyResult {
    APPLIED,
    STALE_REVISION,
    SUPERSEDED,
    IGNORED,
}
