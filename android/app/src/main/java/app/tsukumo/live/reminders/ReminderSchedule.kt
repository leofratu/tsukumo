package app.tsukumo.live.reminders

/**
 * Alarmas del sistema y las dos anclas de reloj de cada ocurrencia.
 *
 * El ancla elapsed es el instante de reloj monotónico en que toca disparar. La
 * marca absoluta dice que, tras un reinicio, el disparo de pared sigue
 * valiendo frente al ancla hasta que algo la reemplace.
 *
 * No tiene candado propio: [ReminderEngine] la usa solo con el suyo tomado.
 */
internal class ReminderSchedule(private val alarms: ReminderAlarms) {
    private val elapsedAnchors = mutableMapOf<String, Long>()
    private val absoluteAnchors = mutableSetOf<String>()

    fun anchorOf(key: ReminderKey): Long? = elapsedAnchors[key.storageKey]

    /** Programa la alarma del sistema sin tocar las anclas. */
    fun setAlarm(key: ReminderKey, triggerAtMillis: Long) {
        alarms.schedule(key, triggerAtMillis)
    }

    /** Cancela la alarma del sistema sin tocar las anclas. */
    fun cancelAlarm(key: ReminderKey) {
        alarms.cancel(key)
    }

    /** Fija el ancla elapsed; la marca absoluta queda como estaba. */
    fun setElapsedAnchor(key: ReminderKey, triggerAtMillis: Long, now: Long, elapsedNow: Long) {
        elapsedAnchors[key.storageKey] = elapsedNow + (triggerAtMillis - now)
    }

    /** Fija el ancla elapsed, que desde ahora manda sobre el reloj de pared. */
    fun anchor(key: ReminderKey, triggerAtMillis: Long, now: Long, elapsedNow: Long) {
        setElapsedAnchor(key, triggerAtMillis, now, elapsedNow)
        dropAbsoluteAnchor(key)
    }

    /** Programa la alarma y la ancla al reloj elapsed. */
    fun schedule(key: ReminderKey, triggerAtMillis: Long, now: Long, elapsedNow: Long) {
        setAlarm(key, triggerAtMillis)
        anchor(key, triggerAtMillis, now, elapsedNow)
    }

    fun dropElapsedAnchor(key: ReminderKey) {
        elapsedAnchors.remove(key.storageKey)
    }

    fun dropAbsoluteAnchor(key: ReminderKey) {
        absoluteAnchors.remove(key.storageKey)
    }

    fun dropAnchors(key: ReminderKey) {
        dropElapsedAnchor(key)
        dropAbsoluteAnchor(key)
    }

    /** Cancela la alarma del sistema y borra sus dos anclas de reloj. */
    fun forget(key: ReminderKey) {
        cancelAlarm(key)
        dropAnchors(key)
    }

    /**
     * Rearme de una entrada programada al cargar el estado. Si el reloj elapsed
     * retrocedió respecto del guardado (o no hay guardado), hubo reinicio.
     */
    fun rearm(
        key: ReminderKey,
        triggerAtMillis: Long,
        now: Long,
        elapsedNow: Long,
        savedElapsedRealtimeMs: Long,
    ) {
        schedule(key, triggerAtMillis, now, elapsedNow)
        val rebooted = savedElapsedRealtimeMs < 0L || elapsedNow < savedElapsedRealtimeMs
        if (rebooted) absoluteAnchors += key.storageKey
    }

    /**
     * Ancla una entrada programada tras un salto del reloj de pared. Devuelve el
     * disparo nuevo si tenía marca absoluta (vale lo que falte antes) y null si no.
     * No programa la alarma: eso lo hace [rescheduleRelative] al final.
     */
    fun resolveAbsolute(e: ReminderEntry, wall: Long, elapsed: Long): Long? {
        val storage = e.key.storageKey
        if (storage !in absoluteAnchors) return null
        val anchor = elapsedAnchors[storage]
        val absoluteRemaining = e.triggerAtMillis - wall
        val elapsedRemaining = if (anchor != null) anchor - elapsed else absoluteRemaining
        val remaining = when {
            absoluteRemaining >= 0L &&
                (elapsedRemaining <= 0L || absoluteRemaining <= elapsedRemaining) ->
                absoluteRemaining
            elapsedRemaining > 0L -> elapsedRemaining
            else -> 0L
        }
        absoluteAnchors.remove(storage)
        elapsedAnchors[storage] = elapsed + remaining
        return wall + remaining
    }

    /** Reprograma las entradas programadas que se rigen por el ancla elapsed. */
    fun rescheduleRelative(entries: List<ReminderEntry>) {
        for (e in entries) {
            if (e.phase == EntryPhase.SCHEDULED && e.key.storageKey !in absoluteAnchors) {
                setAlarm(e.key, e.triggerAtMillis)
            }
        }
    }

    /**
     * Reancla una entrada programada tras un cambio de hora avisado por el
     * sistema, programa la alarma y devuelve su disparo.
     */
    fun reanchor(e: ReminderEntry, now: Long, elapsed: Long): Long {
        val storage = e.key.storageKey
        val trigger = if (storage in absoluteAnchors) {
            e.triggerAtMillis
        } else {
            val anchor = elapsedAnchors[storage]
                ?: (elapsed + (e.triggerAtMillis - now))
            now + (anchor - elapsed).coerceAtLeast(0L)
        }
        anchor(e.key, trigger, now, elapsed)
        setAlarm(e.key, trigger)
        return trigger
    }

    /** ¿Una entrada programada ya venció, y hace no más que el atraso tolerado? */
    fun dueWithinLate(e: ReminderEntry, now: Long, elapsedNow: Long): Boolean {
        val anchor = anchorOf(e.key)
        return if (anchor != null) {
            val remaining = anchor - elapsedNow
            remaining <= 0L && -remaining <= ReminderEngine.MAX_LATE_MS
        } else {
            e.triggerAtMillis <= now && now - e.triggerAtMillis <= ReminderEngine.MAX_LATE_MS
        }
    }
}
