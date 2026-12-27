package app.tsukumo.live.reminders

import java.util.concurrent.locks.ReentrantLock

/**
 * Lógica pura de recordatorios, alarmas y temporizadores de la tablet.
 * No toca Android: recibe el reloj, el almacén, el programador de alarmas y el
 * reproductor. El runtime Android solo la alimenta con la red y los eventos.
 *
 * Cada ocurrencia tiene una sola entrada persistida con su vencimiento vigente
 * y su estado (programada, esperando turno, diferida, sonando o terminada).
 * El candado nunca se sostiene mientras se llama al reproductor.
 */
class ReminderEngine(
    private val store: ReminderStore,
    private val clock: () -> Long,
    alarms: ReminderAlarms,
    private val player: ReminderPlayer,
    private val conversationActive: () -> Boolean = { false },
    private val onAlertsChanged: (List<ActiveAlert>) -> Unit = {},
    private val elapsedClock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val onEffectError: (Throwable) -> Unit = {},
    private val onStoreHealth: (saved: Boolean, error: Throwable?) -> Unit = { _, _ -> },
    private val onAlertRetired: (ReminderKey) -> Unit = {},
) {
    private class Change(var value: Boolean = false)

    /** Lo que comparten los casos de [applyPoll]; vive solo mientras dura el candado. */
    private class Poll(
        val servidor: Long,
        val now: Long,
        val elapsedNow: Long,
        val pendingPostpone: Set<String>,
        val pendingVisto: Set<String>,
        val change: Change,
    )

    private val engineLock = ReentrantLock()
    private val effects = ArrayDeque<() -> Unit>()
    private val effectsMonitor = Any()
    private var drainingEffects = false
    private var state: ReminderState = store.load()
    private var savedState: ReminderState = state
    private var saveFailing = false
    private var sound: ActiveAlert? = null
    private var soundStartedElapsed: Long? = null
    private val visible = mutableListOf<ActiveAlert>()
    private val queue = PendingActions()
    private var listedSounding: Set<String> = state.listedSounding
    private var listedSoundingElapsedAt: Long? = null
    private val schedule = ReminderSchedule(alarms)
    private var pollGeneration = 0L
    private var revision = 0L
    private var conversationStarted = false
    private var serverOffsetMs: Long = state.serverOffsetMs
    private var actionsPaused: Boolean = state.actionsPaused
    private var savedElapsedRealtimeMs: Long = state.savedElapsedRealtimeMs
    private var alertsPendingPublish = false
    private var observedWallMs: Long? = null
    private var observedElapsedMs: Long = 0L

    init {
        locked { rearmInternal(silent = true) }
    }

    private fun <T> locked(block: () -> T): T {
        if (engineLock.isHeldByCurrentThread) return block()
        engineLock.lock()
        val result: T
        try {
            syncWallClockLocked()
            result = block()
        } catch (t: Throwable) {
            if (engineLock.isHeldByCurrentThread) engineLock.unlock()
            drainEffects()
            throw t
        }
        engineLock.unlock()
        drainEffects()
        return result
    }

    private fun syncWallClockLocked() {
        val wall = clock()
        val elapsed = elapsedClock()
        val previousWall = observedWallMs
        val previousElapsed = observedElapsedMs
        if (previousWall == null) {
            observedWallMs = wall
            observedElapsedMs = elapsed
            return
        }
        val jump = (wall - previousWall) - (elapsed - previousElapsed)
        if (kotlin.math.abs(jump) < CLOCK_SKEW_TOLERANCE_MS) return
        observedWallMs = wall
        observedElapsedMs = elapsed
        serverOffsetMs -= jump
        val entries = state.entries.map { e ->
            val shifted = e.copy(
                startedAtMillis = if (e.startedAtMillis != 0L) e.startedAtMillis + jump else 0L,
                endedAtMillis = if (e.endedAtMillis != 0L) e.endedAtMillis + jump else 0L,
            )
            val resolved = if (e.phase == EntryPhase.SCHEDULED) {
                schedule.resolveAbsolute(e, wall, elapsed)
            } else {
                null
            }
            if (resolved != null) {
                val delta = resolved - e.triggerAtMillis
                shifted.copy(triggerAtMillis = resolved, dueAtMillis = e.dueAtMillis + delta)
            } else {
                shifted.copy(
                    triggerAtMillis = e.triggerAtMillis + jump,
                    dueAtMillis = e.dueAtMillis + jump,
                )
            }
        }
        val actions = queue.shiftClock(state.pendingActions, jump)
        val clockChanged = entries != state.entries || actions != state.pendingActions
        state = state.copy(
            entries = entries,
            pendingActions = actions,
            serverOffsetMs = serverOffsetMs,
        )
        sound = sound?.let { it.copy(startedAtMillis = it.startedAtMillis + jump) }
        for (i in visible.indices) {
            visible[i] = visible[i].copy(startedAtMillis = visible[i].startedAtMillis + jump)
        }
        schedule.rescheduleRelative(entries)
        if (clockChanged || jump != 0L) {
            persist()
        }
    }

    private fun enqueue(effect: () -> Unit) {
        synchronized(effectsMonitor) { effects.addLast(effect) }
    }

    private fun drainEffects() {
        synchronized(effectsMonitor) {
            if (drainingEffects) return
            drainingEffects = true
        }
        while (true) {
            val effect = synchronized(effectsMonitor) {
                val next = effects.removeFirstOrNull()
                if (next == null) drainingEffects = false
                next
            } ?: break
            runCatching { effect() }.onFailure { onEffectError(it) }
        }
    }

    fun rearm() {
        locked { rearmInternal(silent = false) }
    }

    private fun rearmInternal(silent: Boolean) {
        val now = clock()
        val elapsedNow = elapsedClock()
        val c = Change()
        val visibleBefore = visible.toList()
        val restored = mutableListOf<ReminderEntry>()
        clearListedIfStale(now)
        for (e in state.entries) {
            when (e.phase) {
                EntryPhase.DONE -> {
                    restored += e
                    clearListedOccurrence(e.ocurrencia)
                }
                EntryPhase.SOUNDING -> {
                    if (e.tipo == ReminderType.RECORDATORIO) {
                        if (sound?.key?.ocurrencia == e.ocurrencia) {
                            restored += e
                        } else {
                            restored += e.copy(
                                phase = EntryPhase.DONE,
                                endedAtMillis = e.startedAtMillis,
                                unattended = true,
                            )
                            clearListedOccurrence(e.ocurrencia)
                            withdrawPendingPostponeLocked(e.ocurrencia, c)
                            c.value = true
                        }
                    } else if (now - e.startedAtMillis >= MAX_ALERT_MS) {
                        restored += e.copy(phase = EntryPhase.DONE, endedAtMillis = now)
                        retireAlertLocked(e.key)
                        clearListedOccurrence(e.ocurrencia)
                        withdrawPendingPostponeLocked(e.ocurrencia, c)
                        c.value = true
                    } else {
                        if (sound?.key?.ocurrencia != e.ocurrencia) {
                            val alert = ActiveAlert(
                                key = e.key,
                                tipo = e.tipo,
                                texto = e.texto,
                                quiet = effectiveConversation(),
                                startedAtMillis = e.startedAtMillis,
                            )
                            sound = alert
                            schedule.setElapsedAnchor(e.key, e.triggerAtMillis, now, elapsedNow)
                            val age = (now - e.startedAtMillis).coerceIn(0L, MAX_ALERT_MS)
                            soundStartedElapsed = elapsedNow - age
                            upsertVisible(alert)
                            if (alert.quiet != e.quiet) {
                                restored += e.copy(quiet = alert.quiet)
                                c.value = true
                            } else {
                                restored += e
                            }
                            enqueue { player.play(alert) }
                        } else {
                            restored += e
                        }
                    }
                }
                EntryPhase.SCHEDULED -> {
                    if (e.triggerAtMillis + MAX_LATE_MS < now &&
                        !listedSoundingExempts(e.ocurrencia, now)
                    ) {
                        schedule.cancelAlarm(e.key)
                        restored += e.copy(phase = EntryPhase.DONE, endedAtMillis = now)
                        clearListedOccurrence(e.ocurrencia)
                        c.value = true
                    } else {
                        schedule.rearm(
                            e.key,
                            e.triggerAtMillis,
                            now,
                            elapsedNow,
                            savedElapsedRealtimeMs,
                        )
                        restored += e
                    }
                }
                EntryPhase.QUEUED,
                EntryPhase.DEFERRED,
                -> {
                    if (e.triggerAtMillis + MAX_LATE_MS < now &&
                        !listedSoundingExempts(e.ocurrencia, now)
                    ) {
                        schedule.dropAnchors(e.key)
                        restored += e.copy(phase = EntryPhase.DONE, endedAtMillis = now)
                        clearListedOccurrence(e.ocurrencia)
                        c.value = true
                    } else {
                        schedule.setElapsedAnchor(e.key, e.triggerAtMillis, now, elapsedNow)
                        restored += e
                    }
                }
            }
        }
        if (restored != state.entries) {
            state = state.copy(entries = restored)
            c.value = true
        }
        processQueueLocked(now, c)
        if (pruneLocked(now)) c.value = true
        if (c.value) bumpRevision()
        persist()
        if (silent) {
            if (visible != visibleBefore) alertsPendingPublish = true
        } else if (visible != visibleBefore || alertsPendingPublish) {
            notifyAlertsLocked()
            alertsPendingPublish = false
        }
    }

    fun reanchorAfterClockChange() {
        locked {
            val now = clock()
            val elapsed = elapsedClock()
            var changed = false
            val updated = state.entries.map { e ->
                when (e.phase) {
                    EntryPhase.SCHEDULED -> {
                        val trigger = schedule.reanchor(e, now, elapsed)
                        if (trigger != e.triggerAtMillis) {
                            changed = true
                            e.copy(triggerAtMillis = trigger)
                        } else {
                            e
                        }
                    }
                    EntryPhase.QUEUED,
                    EntryPhase.DEFERRED,
                    -> {
                        schedule.dropAbsoluteAnchor(e.key)
                        val anchor = schedule.anchorOf(e.key) ?: return@map e
                        val trigger = now + (anchor - elapsed)
                        if (trigger != e.triggerAtMillis) {
                            changed = true
                            e.copy(triggerAtMillis = trigger)
                        } else {
                            e
                        }
                    }
                    EntryPhase.SOUNDING -> {
                        val anchor = schedule.anchorOf(e.key)
                        val newTrigger = if (anchor != null) {
                            now + (anchor - elapsed)
                        } else {
                            e.triggerAtMillis
                        }
                        val started = soundStartedElapsed
                        if (sound?.key?.ocurrencia == e.ocurrencia && started != null) {
                            val newStarted = now - (elapsed - started)
                            if (newStarted != e.startedAtMillis ||
                                newTrigger != e.triggerAtMillis
                            ) {
                                changed = true
                                sound = sound?.copy(startedAtMillis = newStarted)
                                val index = visible.indexOfFirst {
                                    it.key.ocurrencia == e.ocurrencia
                                }
                                if (index >= 0) {
                                    visible[index] = visible[index].copy(
                                        startedAtMillis = newStarted,
                                    )
                                }
                                e.copy(
                                    startedAtMillis = newStarted,
                                    triggerAtMillis = newTrigger,
                                )
                            } else {
                                e
                            }
                        } else if (newTrigger != e.triggerAtMillis) {
                            changed = true
                            e.copy(triggerAtMillis = newTrigger)
                        } else {
                            e
                        }
                    }
                    EntryPhase.DONE -> e
                }
            }
            if (changed) {
                state = state.copy(entries = updated)
            }
            persist()
        }
    }

    fun beginPoll(): PollToken = locked {
        pollGeneration += 1
        PollToken(pollGeneration, revision)
    }

    fun applyPoll(token: PollToken, fetch: RemindersFetch): PollApplyResult = locked {
        if (fetch !is RemindersFetch.Ok) {
            if (fetch is RemindersFetch.Unauthorized && !actionsPaused) {
                actionsPaused = true
                state = state.copy(actionsPaused = true)
                bumpRevision()
                persist()
            }
            return@locked PollApplyResult.IGNORED
        }
        if (token.generation != pollGeneration) return@locked PollApplyResult.SUPERSEDED
        if (token.revision != revision) return@locked PollApplyResult.STALE_REVISION
        val now = clock()
        val elapsedNow = elapsedClock()
        val snapshot = fetch.snapshot
        val c = Change()
        mergeListedSounding(snapshot, now, elapsedNow, c)
        mergeServerOffset(snapshot.servidor, now, c)
        val remoteByOccurrence = LinkedHashMap<String, RemoteReminder>()
        for (r in snapshot.recordatorios) remoteByOccurrence[r.ocurrencia] = r
        val closureByOccurrence = latestClosures(snapshot.cerrados)
        val poll = Poll(
            servidor = snapshot.servidor,
            now = now,
            elapsedNow = elapsedNow,
            pendingPostpone = queue.occurrences(state.pendingActions, ReminderActionType.POSPONER),
            pendingVisto = queue.occurrences(state.pendingActions, ReminderActionType.VISTO),
            change = c,
        )
        val handled = mutableSetOf<String>()
        val out = mutableListOf<ReminderEntry>()
        val visibleBefore = visible.toList()

        for (e in state.entries) {
            val oc = e.ocurrencia
            val r = remoteByOccurrence[oc]
            val merged = when {
                e.phase == EntryPhase.DONE -> mergeClosed(e, r, closureByOccurrence[oc], poll)
                    .also { if (e.unattended && it?.unattended != true) retireAlertLocked(e.key) }
                oc in poll.pendingPostpone -> e
                r == null && oc in poll.pendingVisto -> e
                // Aquí la entrada no está DONE y no hay VISTO pendiente: ambos salieron arriba.
                r == null -> mergeMissing(e, closureByOccurrence[oc], poll)
                r.vencimiento == e.vencimiento -> mergeSameDue(e, r, poll)
                else -> mergeRescheduled(e, r, poll)
            }
            merged?.let { out += it }
            handled += oc
        }
        for (r in snapshot.recordatorios) {
            mergeNew(r, handled, poll)?.let { out += it }
        }
        if (out != state.entries) {
            state = state.copy(entries = out)
            c.value = true
        }
        settle(now, visibleBefore, c)
        PollApplyResult.APPLIED
    }

    /** Guarda qué ocurrencias lista Core como sonando y desde cuándo. */
    private fun mergeListedSounding(
        snapshot: ReminderSnapshot,
        now: Long,
        elapsedNow: Long,
        c: Change,
    ) {
        val newListed = snapshot.recordatorios
            .filter { it.estado == ReminderStatus.SONANDO }
            .map { it.ocurrencia }
            .toSet()
        val newListedAt = if (newListed.isEmpty()) 0L else now
        val listedChanged = newListed != state.listedSounding
        val listedAtChanged = state.listedSoundingAtMillis != newListedAt
        listedSounding = newListed
        listedSoundingElapsedAt = if (newListed.isEmpty()) null else elapsedNow
        if (listedChanged || listedAtChanged) {
            state = state.copy(
                listedSounding = newListed,
                listedSoundingAtMillis = newListedAt,
            )
        }
        if (listedChanged) c.value = true
    }

    /** Una consulta respondida fija el desfase con Core y reanuda las acciones. */
    private fun mergeServerOffset(servidor: Long, now: Long, c: Change) {
        val wallSecond = now - java.lang.Math.floorMod(now, 1000L)
        val newOffset = servidor * 1000L - wallSecond
        if (newOffset != serverOffsetMs || actionsPaused) {
            serverOffsetMs = newOffset
            actionsPaused = false
            state = state.copy(serverOffsetMs = newOffset, actionsPaused = false)
            c.value = true
        }
    }

    private fun latestClosures(closures: List<ReminderClosure>): Map<String, ReminderClosure> {
        val byOccurrence = LinkedHashMap<String, ReminderClosure>()
        for (closure in closures) {
            val previous = byOccurrence[closure.ocurrencia]
            if (previous == null || closure.revision >= previous.revision) {
                byOccurrence[closure.ocurrencia] = closure
            }
        }
        return byOccurrence
    }

    /** Entrada terminada: solo un vencimiento posterior en Core abre un ciclo nuevo. */
    private fun mergeClosed(
        e: ReminderEntry,
        r: RemoteReminder?,
        latestClosure: ReminderClosure?,
        poll: Poll,
    ): ReminderEntry? {
        val oc = e.ocurrencia
        val c = poll.change
        val closure = if (r == null && oc !in poll.pendingPostpone && oc !in poll.pendingVisto) {
            latestClosure
        } else {
            null
        }
        if (closure != null && closure.motivo != ReminderCloseReason.AGOTADO) {
            if (removeVisibleOccurrence(oc)) c.value = true
            return e.copy(unattended = false)
        }
        val newCycle = r != null && r.vencimiento > e.vencimiento &&
            oc !in poll.pendingPostpone && oc !in poll.pendingVisto &&
            r.vencimiento > e.postponedThrough
        if (newCycle) {
            removeVisibleOccurrence(oc)
            return buildEntryFromRemote(r, poll.servidor, poll.now, poll.elapsedNow, c)
        }
        if (r == null &&
            e.tipo == ReminderType.RECORDATORIO &&
            poll.servidor < e.vencimiento + VENCIDO_LIST_MS / 1000L &&
            (e.unattended || visible.any { it.key.ocurrencia == oc })
        ) {
            removeVisibleOccurrence(oc)
            c.value = true
            return e.copy(unattended = false)
        }
        return e
    }

    /** Core ya no lista la ocurrencia: decide el motivo de cierre, si lo informa. */
    private fun mergeMissing(
        e: ReminderEntry,
        closure: ReminderClosure?,
        poll: Poll,
    ): ReminderEntry? = when (closure?.motivo) {
        ReminderCloseReason.CANCELADO,
        ReminderCloseReason.VISTO,
        -> mergeCancelled(e, poll)
        ReminderCloseReason.AGOTADO -> mergeExhausted(e, poll)
        null -> mergeUnlisted(e, poll)
    }

    private fun mergeCancelled(e: ReminderEntry, poll: Poll): ReminderEntry? {
        val oc = e.ocurrencia
        poll.change.value = true
        if (e.phase == EntryPhase.SOUNDING) {
            stopSoundAndVisible(oc)
            schedule.dropAnchors(e.key)
            return e.copy(
                phase = EntryPhase.DONE,
                endedAtMillis = if (e.tipo == ReminderType.RECORDATORIO) {
                    e.startedAtMillis
                } else {
                    poll.now
                },
            )
        }
        schedule.forget(e.key)
        removeVisibleOccurrence(oc)
        return null
    }

    private fun mergeExhausted(e: ReminderEntry, poll: Poll): ReminderEntry? {
        if (e.phase != EntryPhase.SCHEDULED) return e
        val dueWithinLate = schedule.dueWithinLate(e, poll.now, poll.elapsedNow)
        schedule.forget(e.key)
        poll.change.value = true
        return if (dueWithinLate) {
            e.copy(
                phase = EntryPhase.QUEUED,
                dueAtMillis = e.triggerAtMillis,
            )
        } else {
            null
        }
    }

    /** Ausencia sin motivo: solo cancela dentro de la ventana en que Core debía listarla. */
    private fun mergeUnlisted(e: ReminderEntry, poll: Poll): ReminderEntry? {
        val c = poll.change
        return when (e.phase) {
            EntryPhase.SOUNDING -> {
                if (absenceIsCancellation(e, poll.now, poll.elapsedNow)) {
                    stopSoundAndVisible(e.ocurrencia)
                    schedule.dropElapsedAnchor(e.key)
                    c.value = true
                    e.copy(
                        phase = EntryPhase.DONE,
                        endedAtMillis = if (e.tipo == ReminderType.RECORDATORIO) {
                            e.startedAtMillis
                        } else {
                            poll.now
                        },
                    )
                } else {
                    e
                }
            }
            EntryPhase.QUEUED,
            EntryPhase.DEFERRED,
            -> {
                if (absenceIsCancellation(e, poll.now, poll.elapsedNow)) {
                    schedule.dropElapsedAnchor(e.key)
                    c.value = true
                    e.copy(phase = EntryPhase.DONE, endedAtMillis = poll.now)
                } else {
                    e
                }
            }
            // Solo queda SCHEDULED.
            else -> {
                schedule.forget(e.key)
                c.value = true
                null
            }
        }
    }

    /** Mismo vencimiento: actualiza texto, tipo y disparo, y encola si Core ya la da por vencida. */
    private fun mergeSameDue(e: ReminderEntry, r: RemoteReminder, poll: Poll): ReminderEntry {
        val trigger = wallTrigger(poll.servidor, r.vencimiento, poll.now)
        var updated = e.copy(tipo = r.tipo, texto = r.texto, triggerAtMillis = trigger)
        val scheduled = e.phase == EntryPhase.SCHEDULED
        val dueAt = if (scheduled) dueAtIfDue(r, trigger, poll.now) else null
        if (dueAt != null) {
            schedule.forget(e.key)
            updated = updated.copy(phase = EntryPhase.QUEUED, dueAtMillis = dueAt)
        } else {
            if (scheduled) schedule.setAlarm(e.key, trigger)
            schedule.anchor(e.key, trigger, poll.now, poll.elapsedNow)
        }
        if (updated != e) poll.change.value = true
        return updated
    }

    /** Core cambió el vencimiento: suelta lo anterior y arma la entrada de nuevo. */
    private fun mergeRescheduled(e: ReminderEntry, r: RemoteReminder, poll: Poll): ReminderEntry? {
        val oc = e.ocurrencia
        when (e.phase) {
            EntryPhase.SOUNDING -> stopSoundAndVisible(oc)
            EntryPhase.SCHEDULED -> schedule.forget(e.key)
            else -> Unit
        }
        poll.change.value = true
        removeVisibleOccurrence(oc)
        return buildEntryFromRemote(r, poll.servidor, poll.now, poll.elapsedNow, poll.change)
    }

    /** Ocurrencia que la tablet no tenía; las que tienen una acción sin enviar esperan. */
    private fun mergeNew(r: RemoteReminder, handled: Set<String>, poll: Poll): ReminderEntry? {
        val oc = r.ocurrencia
        if (oc in handled || oc in poll.pendingVisto || oc in poll.pendingPostpone) return null
        return buildEntryFromRemote(r, poll.servidor, poll.now, poll.elapsedNow, poll.change)
    }

    private fun buildEntryFromRemote(
        r: RemoteReminder,
        servidor: Long,
        now: Long,
        elapsedNow: Long,
        c: Change,
    ): ReminderEntry? {
        val trigger = wallTrigger(servidor, r.vencimiento, now)
        val dueAt = dueAtIfDue(r, trigger, now)
        return if (dueAt != null) {
            schedule.anchor(r.key, trigger, now, elapsedNow)
            ReminderEntry(
                ocurrencia = r.ocurrencia,
                tipo = r.tipo,
                texto = r.texto,
                vencimiento = r.vencimiento,
                triggerAtMillis = trigger,
                phase = EntryPhase.QUEUED,
                dueAtMillis = dueAt,
            )
        } else {
            schedule.schedule(r.key, trigger, now, elapsedNow)
            ReminderEntry(
                ocurrencia = r.ocurrencia,
                tipo = r.tipo,
                texto = r.texto,
                vencimiento = r.vencimiento,
                triggerAtMillis = trigger,
                phase = EntryPhase.SCHEDULED,
            )
        }
    }

    fun onLocalAlarm(key: ReminderKey) {
        locked {
            val now = clock()
            val e = entry(key.ocurrencia)
            if (e == null || e.phase == EntryPhase.DONE) {
                schedule.cancelAlarm(key)
                return@locked
            }
            val scheduled = e.phase == EntryPhase.SCHEDULED
            if (scheduled) {
                val elapsedNow = elapsedClock()
                val anchor = schedule.anchorOf(e.key)
                if (anchor != null) {
                    val remaining = anchor - elapsedNow
                    if (remaining > 0L) {
                        // El reloj de pared saltó pero el tiempo real restante
                        // sigue el ancla elapsed: no se adelanta ni se descarta.
                        val newTrigger = now + remaining
                        schedule.schedule(e.key, newTrigger, now, elapsedNow)
                        if (newTrigger != e.triggerAtMillis || e.dueAtMillis != newTrigger) {
                            putEntry(e.copy(triggerAtMillis = newTrigger, dueAtMillis = newTrigger))
                            bumpRevision()
                            persist()
                        }
                        return@locked
                    }
                } else if (now < e.triggerAtMillis) {
                    schedule.setAlarm(e.key, e.triggerAtMillis)
                    return@locked
                }
                val lateMs = if (anchor != null) elapsedNow - anchor else now - e.triggerAtMillis
                if (lateMs > MAX_LATE_MS && !listedSoundingExempts(e.ocurrencia, now)) {
                    schedule.forget(e.key)
                    putEntry(e.copy(phase = EntryPhase.DONE, endedAtMillis = now))
                    clearListedOccurrence(e.ocurrencia)
                    bumpRevision()
                    persist()
                    return@locked
                }
                schedule.cancelAlarm(e.key)
                if (anchor == null) {
                    schedule.setElapsedAnchor(e.key, e.triggerAtMillis, now, elapsedNow)
                }
                schedule.dropAbsoluteAnchor(e.key)
                putEntry(e.copy(phase = EntryPhase.QUEUED, dueAtMillis = e.triggerAtMillis))
            }
            // Si la entrada no estaba programada, solo avanza la cola: no se poda.
            settle(now, visible.toList(), Change(), prune = scheduled)
        }
    }

    fun userAction(key: ReminderKey, type: ReminderActionType, minutos: Int = 10) {
        locked {
            val now = clock()
            val oc = key.ocurrencia
            val existing = entry(oc)
            val wasSound = sound?.key?.ocurrencia == oc
            val wasVisible = visible.any { it.key.ocurrencia == oc }
            val closed = existing?.phase == EntryPhase.DONE && !existing.unattended &&
                !wasSound && !wasVisible
            // La notificación puede sobrevivir al proceso: si Core ya cambió el
            // vencimiento (no un posponer de la tablet) o el recordatorio se
            // cerró, la pulsación llega tarde.
            val replaced = existing != null && existing.vencimiento != key.vencimiento &&
                existing.postponedThrough == 0L &&
                sound?.key != key && visible.none { it.key == key }
            if (replaced || (closed && existing?.tipo == ReminderType.RECORDATORIO)) {
                return@locked
            }
            if (type == ReminderActionType.POSPONER &&
                (closed || queue.has(state.pendingActions, oc, ReminderActionType.VISTO))
            ) {
                return@locked
            }
            clearListedOccurrence(oc)
            val source = existing
                ?: (sound?.takeIf { it.key.ocurrencia == oc }
                    ?: visible.firstOrNull { it.key.ocurrencia == oc })?.let {
                    ReminderEntry(oc, it.tipo, it.texto, key.vencimiento, now, EntryPhase.SOUNDING)
                }
            if (type == ReminderActionType.POSPONER && source == null) return@locked
            val visibleBefore = visible.toList()
            val c = Change()
            stopSoundAndVisible(oc)

            val clamped = minutos.coerceIn(1, 60)
            val targetAt = if (type == ReminderActionType.POSPONER) {
                now + clamped * 60_000L
            } else {
                now
            }
            val actionKey = source?.key ?: key
            val coreNowSec = (now + serverOffsetMs) / 1000L
            val postponeUntil = if (type == ReminderActionType.POSPONER && source != null) {
                maxOf(coreNowSec + clamped * 60L, source.vencimiento + 1)
            } else {
                null
            }
            val action = PendingAction(
                key = actionKey,
                type = type,
                minutos = clamped,
                queuedAtMillis = now,
                attempts = 0,
                nextAttemptAtMillis = now,
                targetAtMillis = targetAt,
                hasta = postponeUntil,
                expectedVencimiento = if (postponeUntil != null) actionKey.vencimiento else null,
            )
            queue.add(state.pendingActions, action)?.let {
                state = state.copy(pendingActions = it)
                c.value = true
            }

            if (source != null) {
                schedule.forget(source.key)
                when (type) {
                    ReminderActionType.VISTO -> {
                        putEntry(
                            source.copy(
                                phase = EntryPhase.DONE,
                                endedAtMillis = now,
                                unattended = false,
                            ),
                        )
                        c.value = true
                    }
                    ReminderActionType.POSPONER -> {
                        val newDue = checkNotNull(postponeUntil)
                        val localKey = ReminderKey(oc, newDue)
                        val local = ReminderEntry(
                            ocurrencia = oc,
                            tipo = source.tipo,
                            texto = source.texto,
                            vencimiento = newDue,
                            triggerAtMillis = targetAt,
                            phase = EntryPhase.SCHEDULED,
                            dueAtMillis = targetAt,
                            postponedThrough = maxOf(
                                source.postponedThrough,
                                coreNowSec + clamped * 60L + POSTPONED_DUE_MARGIN_SEC,
                            ),
                        )
                        putEntry(local)
                        schedule.setAlarm(localKey, targetAt)
                        schedule.anchor(localKey, targetAt, now, elapsedClock())
                        c.value = true
                    }
                }
            }
            settle(now, visibleBefore, c)
        }
    }

    fun onWakeWordDetected() {
        locked {
            conversationStarted = true
            val now = clock()
            val current = sound ?: visible.lastOrNull {
                now - it.startedAtMillis <= MAX_ALERT_MS
            }
            if (current != null) {
                userAction(current.key, ReminderActionType.VISTO)
            }
        }
    }

    fun onConversationIdle() {
        locked {
            conversationStarted = false
            val now = clock()
            val visibleBefore = visible.toList()
            val current = sound
            if (current != null && current.quiet) {
                val raised = current.copy(quiet = false)
                sound = raised
                upsertVisible(raised)
                entry(current.key.ocurrencia)?.takeIf { it.phase == EntryPhase.SOUNDING }?.let {
                    putEntry(it.copy(quiet = false))
                }
                enqueue { player.setQuiet(false) }
            }
            settle(now, visible.toList(), Change())
            if (visible != visibleBefore) notifyAlertsLocked()
        }
    }

    fun tick() {
        locked { settle(clock(), visible.toList(), Change()) }
    }

    /** Cierre de una operación: cola, poda, revisión, guardar y avisar, en ese orden. */
    private fun settle(
        now: Long,
        visibleBefore: List<ActiveAlert>,
        c: Change,
        prune: Boolean = true,
    ) {
        processQueueLocked(now, c)
        if (prune && pruneLocked(now)) c.value = true
        if (c.value) bumpRevision()
        persist()
        if (visible != visibleBefore) notifyAlertsLocked()
    }

    fun takeRunnableActions(): List<PendingAction> = locked {
        val now = clock()
        val alive = queue.alive(state.pendingActions, now)
        if (alive.size != state.pendingActions.size) {
            state = state.copy(pendingActions = alive)
            bumpRevision()
            persist()
        }
        val keep = queue.withoutFinishedPostpones(state.pendingActions) {
            entry(it)?.phase == EntryPhase.DONE
        }
        if (keep.size != state.pendingActions.size) {
            state = state.copy(pendingActions = keep)
            bumpRevision()
            persist()
        }
        if (actionsPaused) return@locked emptyList()
        val runnable = queue.takeNext(state.pendingActions, now)
        val actions = state.pendingActions.toMutableList()
        var changed = false
        val result = runnable.map { action ->
            if (action.type == ReminderActionType.POSPONER) {
                val remainingMs = action.targetAtMillis - now
                val minutes = ((remainingMs + 59_999L) / 60_000L).coerceIn(1L, 60L).toInt()
                val updated = action.copy(minutos = minutes, sentAtMillis = now)
                val index = actions.indexOfFirst { it.actionId == action.actionId }
                if (index >= 0) {
                    actions[index] = updated
                    changed = true
                }
                val current = entry(action.key.ocurrencia)
                if (current != null) {
                    val ceiling = (now + serverOffsetMs) / 1000L +
                        minutes * 60L + POSTPONED_DUE_MARGIN_SEC
                    if (ceiling > current.postponedThrough) {
                        putEntry(current.copy(postponedThrough = ceiling))
                        changed = true
                    }
                }
                updated
            } else {
                action
            }
        }
        if (changed) {
            state = state.copy(pendingActions = actions)
            bumpRevision()
            persist()
        }
        result
    }

    private fun removePendingActionAt(index: Int, c: Change) {
        if (index < 0) return
        val actions = state.pendingActions.toMutableList()
        actions.removeAt(index)
        state = state.copy(pendingActions = actions)
        c.value = true
    }

    private fun replacePendingAction(index: Int, action: PendingAction, c: Change) {
        val actions = state.pendingActions.toMutableList()
        actions[index] = action
        state = state.copy(pendingActions = actions)
        c.value = true
    }

    private fun applyPostponeGone(oc: String, now: Long, c: Change) {
        val current = entry(oc) ?: return
        if (current.phase == EntryPhase.DONE) {
            if (removeVisibleOccurrence(oc)) c.value = true
            if (current.unattended) {
                putEntry(current.copy(unattended = false))
                c.value = true
            }
            return
        }
        if (current.phase == EntryPhase.SOUNDING) {
            stopSoundAndVisible(oc)
            putEntry(current.copy(phase = EntryPhase.DONE, endedAtMillis = now))
        } else {
            removeEntry(oc)
        }
        c.value = true
    }

    private fun applyPostponeDone(oc: String, v: Long, now: Long, c: Change) {
        val current = entry(oc) ?: return
        var base = current
        if (v > base.postponedThrough) {
            base = base.copy(postponedThrough = v)
            putEntry(base)
            c.value = true
        }
        val coreNowSec = (now + serverOffsetMs) / 1000L
        val trigger = wallTrigger(coreNowSec, v, now)
        val adoptable = base.phase != EntryPhase.DONE
        if (adoptable && (v != base.vencimiento || trigger != base.triggerAtMillis)) {
            if (base.phase == EntryPhase.SOUNDING) {
                putEntry(base.copy(vencimiento = v, triggerAtMillis = trigger))
                // El aviso publicado sigue a la entrada: con la clave anterior, un
                // proceso nuevo no sabría cuál retirar.
                visible.firstOrNull { it.key.ocurrencia == oc }?.let {
                    val moved = it.copy(key = ReminderKey(oc, v))
                    if (sound?.key == it.key) sound = moved
                    upsertVisible(moved)
                }
            } else {
                val oldKey = base.key
                // No es forget(): la alarma solo se cancela si seguía programada.
                if (base.phase == EntryPhase.SCHEDULED) schedule.cancelAlarm(oldKey)
                schedule.dropAnchors(oldKey)
                val adopted = base.copy(
                    vencimiento = v,
                    triggerAtMillis = trigger,
                    dueAtMillis = trigger,
                    endedAtMillis = 0L,
                    startedAtMillis = 0L,
                )
                if (trigger <= now) {
                    putEntry(adopted.copy(phase = EntryPhase.QUEUED, dueAtMillis = now))
                } else {
                    putEntry(adopted.copy(phase = EntryPhase.SCHEDULED))
                    schedule.setAlarm(adopted.key, trigger)
                    schedule.anchor(adopted.key, trigger, now, elapsedClock())
                }
            }
            c.value = true
        }
    }

    fun onActionOutcome(action: PendingAction, outcome: ReminderActionOutcome) {
        locked {
            val superseded = queue.finish(action.actionId)
            val index = state.pendingActions.indexOfFirst { it.actionId == action.actionId }
            val c = Change()
            if (superseded && outcome != ReminderActionOutcome.Unauthorized) {
                return@locked
            }
            val now = clock()
            val visibleBefore = visible.toList()
            when (outcome) {
                ReminderActionOutcome.Unauthorized -> {
                    queue.releaseAll()
                    if (!actionsPaused) {
                        actionsPaused = true
                        state = state.copy(actionsPaused = true)
                        bumpRevision()
                        persist()
                    }
                    return@locked
                }
                is ReminderActionOutcome.Done,
                ReminderActionOutcome.Gone,
                -> {
                    removePendingActionAt(index, c)
                    if (action.type == ReminderActionType.POSPONER) {
                        if (outcome == ReminderActionOutcome.Gone) {
                            applyPostponeGone(action.key.ocurrencia, now, c)
                        } else {
                            val v = (outcome as ReminderActionOutcome.Done).vencimiento
                            if (v != null && v > 0L) {
                                applyPostponeDone(action.key.ocurrencia, v, now, c)
                            }
                        }
                    }
                }
                is ReminderActionOutcome.Outdated -> {
                    val base = action.expectedVencimiento ?: action.key.vencimiento
                    val hasta = action.hasta
                    val oc = action.key.ocurrencia
                    if (hasta == null || outcome.vencimiento == base) {
                        removePendingActionAt(index, c)
                        if (action.type == ReminderActionType.POSPONER) {
                            applyPostponeGone(oc, now, c)
                        }
                    } else if (outcome.vencimiento < hasta) {
                        if (index >= 0) {
                            replacePendingAction(
                                index,
                                queue.rebased(action, outcome.vencimiento, clock),
                                c,
                            )
                        }
                    } else {
                        removePendingActionAt(index, c)
                        if (action.type == ReminderActionType.POSPONER) {
                            applyPostponeDone(oc, outcome.vencimiento, now, c)
                        }
                    }
                }
                ReminderActionOutcome.Retry -> {
                    val pendingVisto = queue.hasOtherVisto(state.pendingActions, action)
                    if (action.type == ReminderActionType.POSPONER && pendingVisto) {
                        removePendingActionAt(index, c)
                    } else if (index >= 0) {
                        replacePendingAction(index, queue.retried(action, clock), c)
                    }
                }
            }
            settle(now, visibleBefore, c)
        }
    }

    fun nextTickDelayMs(): Long? = locked {
        val now = clock()
        val elapsedNow = elapsedClock()
        val candidates = mutableListOf<Long>()
        sound?.let {
            val started = soundStartedElapsed ?: elapsedNow
            candidates += (started + soundDurationMs(it.tipo) - elapsedNow).coerceAtLeast(0L)
        }
        val stillConversation = effectiveConversation()
        for (e in state.entries) {
            if (e.phase == EntryPhase.DEFERRED) {
                candidates += if (!stillConversation) {
                    0L
                } else {
                    (e.dueAtMillis + RECORDATORIO_CONVERSATION_WAIT_MS - now).coerceAtLeast(0L)
                }
            } else if (e.phase == EntryPhase.QUEUED && sound == null) {
                candidates += 0L
            }
        }
        if (!actionsPaused) {
            candidates += queue.retryWaitsMs(state.pendingActions, now)
        }
        candidates.minOrNull()
    }

    fun activeAlert(): ActiveAlert? = locked { sound ?: visible.lastOrNull() }

    fun visibleAlerts(): List<ActiveAlert> = locked { visible.toList() }

    fun stateSnapshot(): ReminderState = locked { state }

    /** Vencimiento local si Core ya la da por vencida; null si sigue programada. */
    private fun dueAtIfDue(r: RemoteReminder, trigger: Long, now: Long): Long? = when {
        r.estado == ReminderStatus.SONANDO -> now
        r.estado == ReminderStatus.VENCIDO ||
            (r.estado == ReminderStatus.PENDIENTE && trigger <= now) -> minOf(trigger, now)
        else -> null
    }

    private fun wallTrigger(servidor: Long, vencimiento: Long, now: Long): Long {
        val wallBase = now - java.lang.Math.floorMod(now, 1000L)
        return wallBase + (vencimiento - servidor) * 1000L
    }

    private fun absenceIsCancellation(e: ReminderEntry, now: Long, elapsedNow: Long): Boolean {
        val duration = if (
            e.phase != EntryPhase.SOUNDING && e.tipo == ReminderType.RECORDATORIO
        ) {
            VENCIDO_LIST_MS
        } else {
            MAX_ALERT_MS
        }
        val margin = if (e.phase == EntryPhase.SOUNDING) ABSENCE_MARGIN_MS else 0L
        val anchor = schedule.anchorOf(e.key)
        return if (anchor != null) {
            elapsedNow < anchor + duration - margin
        } else {
            now < e.triggerAtMillis + duration - margin
        }
    }

    private fun effectiveConversation(): Boolean =
        conversationStarted || conversationActive()

    private fun listedSoundingFresh(now: Long): Boolean {
        if (listedSounding.isEmpty()) return false
        val elapsedAnchor = listedSoundingElapsedAt
        val age = if (elapsedAnchor != null) {
            elapsedClock() - elapsedAnchor
        } else {
            now - state.listedSoundingAtMillis
        }
        return age in 0L..LISTED_SOUNDING_TTL_MS
    }

    private fun listedSoundingExempts(oc: String, now: Long): Boolean =
        oc in listedSounding && listedSoundingFresh(now)

    private fun clearListedIfStale(now: Long) {
        if (listedSounding.isEmpty() || listedSoundingFresh(now)) return
        listedSounding = emptySet()
        listedSoundingElapsedAt = null
        state = state.copy(listedSounding = emptySet(), listedSoundingAtMillis = 0L)
    }

    private fun clearListedOccurrence(oc: String) {
        if (oc !in listedSounding) return
        val kept = listedSounding - oc
        listedSounding = kept
        state = if (kept.isEmpty()) {
            state.copy(listedSounding = kept, listedSoundingAtMillis = 0L)
        } else {
            state.copy(listedSounding = kept)
        }
    }

    private fun entry(oc: String): ReminderEntry? = state.entries.firstOrNull { it.ocurrencia == oc }

    private fun putEntry(entry: ReminderEntry) {
        val list = state.entries.toMutableList()
        val index = list.indexOfFirst { it.ocurrencia == entry.ocurrencia }
        if (index >= 0) list[index] = entry else list += entry
        state = state.copy(entries = list)
    }

    private fun removeEntry(oc: String) {
        entry(oc)?.let { schedule.forget(it.key) }
        state = state.copy(entries = state.entries.filterNot { it.ocurrencia == oc })
    }

    private fun withdrawPendingPostponeLocked(oc: String, c: Change) {
        val kept = queue.withoutPostpone(state.pendingActions, oc)
        if (kept.size != state.pendingActions.size) {
            state = state.copy(pendingActions = kept)
            c.value = true
        }
    }

    private fun processQueueLocked(now: Long, c: Change) {
        expireSoundLocked(now, c)
        for (e in state.entries.toList()) {
            if ((e.phase == EntryPhase.QUEUED || e.phase == EntryPhase.DEFERRED) &&
                e.triggerAtMillis + MAX_LATE_MS < now &&
                !listedSoundingExempts(e.ocurrencia, now)
            ) {
                schedule.dropAnchors(e.key)
                putEntry(e.copy(phase = EntryPhase.DONE, endedAtMillis = now))
                clearListedOccurrence(e.ocurrencia)
                withdrawPendingPostponeLocked(e.ocurrencia, c)
                c.value = true
            }
        }
        val stillConversation = effectiveConversation()
        for (e in state.entries) {
            if (e.phase == EntryPhase.DEFERRED &&
                (!stillConversation || now >= e.dueAtMillis + RECORDATORIO_CONVERSATION_WAIT_MS)
            ) {
                putEntry(e.copy(phase = EntryPhase.QUEUED))
                c.value = true
            }
        }
        var guard = 0
        while (guard++ < 100) {
            val currentSound = sound
            if (currentSound != null && currentSound.tipo == ReminderType.RECORDATORIO &&
                state.entries.any {
                    it.phase == EntryPhase.QUEUED && it.tipo != ReminderType.RECORDATORIO
                }
            ) {
                stopSound()
                entry(currentSound.key.ocurrencia)
                    ?.takeIf { it.phase == EntryPhase.SOUNDING }
                    ?.let {
                        schedule.dropElapsedAnchor(it.key)
                        putEntry(
                            it.copy(
                                phase = EntryPhase.DONE,
                                endedAtMillis = it.startedAtMillis,
                                unattended = true,
                            ),
                        )
                        withdrawPendingPostponeLocked(it.ocurrencia, c)
                        c.value = true
                    }
                continue
            }
            if (sound != null) return
            val candidates = state.entries.filter { it.phase == EntryPhase.QUEUED }
            if (candidates.isEmpty()) return
            val next = candidates.sortedWith(
                compareBy<ReminderEntry> { if (it.tipo == ReminderType.RECORDATORIO) 1 else 0 }
                    .thenBy { it.dueAtMillis }
                    .thenBy { it.ocurrencia },
            ).first()
            if (next.tipo == ReminderType.RECORDATORIO &&
                effectiveConversation() &&
                now < next.dueAtMillis + RECORDATORIO_CONVERSATION_WAIT_MS
            ) {
                putEntry(next.copy(phase = EntryPhase.DEFERRED))
                c.value = true
                continue
            }
            startNowLocked(next, now, c)
            return
        }
    }

    private fun startNowLocked(entry: ReminderEntry, now: Long, c: Change) {
        val alert = ActiveAlert(
            key = entry.key,
            tipo = entry.tipo,
            texto = entry.texto,
            quiet = effectiveConversation(),
            startedAtMillis = now,
        )
        sound = alert
        soundStartedElapsed = elapsedClock()
        upsertVisible(alert)
        putEntry(
            entry.copy(
                phase = EntryPhase.SOUNDING,
                quiet = alert.quiet,
                startedAtMillis = now,
            ),
        )
        if (schedule.anchorOf(entry.key) == null) {
            schedule.setElapsedAnchor(entry.key, entry.triggerAtMillis, now, elapsedClock())
        }
        schedule.dropAbsoluteAnchor(entry.key)
        c.value = true
        enqueue { player.play(alert) }
    }

    private fun soundDurationMs(tipo: ReminderType): Long =
        if (tipo == ReminderType.RECORDATORIO) REMINDER_TONE_MS else MAX_ALERT_MS

    /** El recordatorio cumplido sigue visible; la alarma y el temporizador se retiran. */
    private fun expireSoundLocked(now: Long, c: Change) {
        val current = sound ?: return
        val elapsedNow = elapsedClock()
        val started = soundStartedElapsed ?: elapsedNow
        if (elapsedNow - started < soundDurationMs(current.tipo)) return
        val reminder = current.tipo == ReminderType.RECORDATORIO
        stopSound()
        if (!reminder) removeVisibleOccurrence(current.key.ocurrencia)
        schedule.dropElapsedAnchor(current.key)
        entry(current.key.ocurrencia)?.takeIf { it.phase == EntryPhase.SOUNDING }?.let {
            val endedAt = if (reminder) it.startedAtMillis else now
            putEntry(
                it.copy(phase = EntryPhase.DONE, endedAtMillis = endedAt, unattended = reminder),
            )
            clearListedOccurrence(it.ocurrencia)
            withdrawPendingPostponeLocked(it.ocurrencia, c)
        }
        c.value = true
    }

    private fun stopSound() {
        sound = null
        soundStartedElapsed = null
        enqueue { player.stop() }
    }

    private fun stopSoundAndVisible(oc: String) {
        if (sound?.key?.ocurrencia == oc) stopSound()
        removeVisibleOccurrence(oc)
    }

    private fun upsertVisible(alert: ActiveAlert) {
        val index = visible.indexOfFirst { it.key.ocurrencia == alert.key.ocurrencia }
        if (index >= 0) {
            visible[index] = alert
        } else {
            visible += alert
        }
    }

    private fun removeVisibleOccurrence(oc: String): Boolean =
        visible.removeAll { it.key.ocurrencia == oc }

    /** El aviso pudo publicarlo un proceso anterior, que no está en [visible]. */
    private fun retireAlertLocked(key: ReminderKey) {
        enqueue { onAlertRetired(key) }
    }

    private fun notifyAlertsLocked() {
        val snapshot = visible.toList()
        enqueue { onAlertsChanged(snapshot) }
    }

    private fun persist() {
        if (state == savedState) return
        val elapsedNow = elapsedClock()
        val snapshot = state.copy(savedElapsedRealtimeMs = elapsedNow)
        val result = runCatching { store.save(snapshot) }
        val saved = result.getOrDefault(false)
        // Solo al cambiar: una línea al empezar a fallar y otra al recuperarse.
        if (saved == saveFailing) {
            saveFailing = !saved
            runCatching { onStoreHealth(saved, result.exceptionOrNull()) }
        }
        if (saved) {
            savedState = state
            savedElapsedRealtimeMs = elapsedNow
        }
    }

    private fun bumpRevision() {
        revision += 1
    }

    private fun pruneLocked(now: Long): Boolean {
        val entries = state.entries.filterNot {
            it.phase == EntryPhase.DONE && now - it.endedAtMillis > PRUNE_AFTER_MS
        }
        val pending = queue.unpruned(state.pendingActions, now)
        val changed = entries.size != state.entries.size ||
            pending.size != state.pendingActions.size
        if (changed) {
            state = state.copy(entries = entries, pendingActions = pending)
            bumpRevision()
        }
        return changed
    }

    companion object {
        const val RECORDATORIO_CONVERSATION_WAIT_MS = 60_000L
        const val MAX_ALERT_MS = 600_000L
        const val LISTED_SOUNDING_TTL_MS = 2 * MAX_ALERT_MS + 60_000L
        const val MAX_LATE_MS = 60L * 60L * 1000L
        const val REMINDER_TONE_MS = ReminderTone.RECORDATORIO_MS.toLong()
        const val VENCIDO_LIST_MS = 120_000L
        const val ACTION_RETRY_BASE_MS = 5_000L
        const val ACTION_RETRY_MAX_MS = 30_000L
        const val ACTION_EXPIRE_MS = 24L * 60L * 60L * 1000L
        const val PRUNE_AFTER_MS = 48L * 60L * 60L * 1000L
        const val MAX_STALE_POSTPONE_RETRIES = 3
        private const val CLOCK_SKEW_TOLERANCE_MS = 2_000L
        // Plazo total del POST de posponer más el redondeo a segundos de Core
        // (recordatorios.py usa int(clock) y publica servidor en segundos).
        const val POSTPONED_DUE_MARGIN_SEC =
            CoreRemindersClient.ACTION_TIMEOUT_MS / 1000 + 2
        private const val ABSENCE_MARGIN_MS = 5_000L
    }
}
