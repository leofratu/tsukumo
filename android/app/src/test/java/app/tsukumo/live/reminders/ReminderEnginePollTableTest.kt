package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Tabla fase × presencia en Core × cierre de `applyPoll`.
 *
 * Cada celda: entrada resultante (S programada, Q en cola, F diferida, R sonando, X terminada,
 * `-` sin entrada; v vencimiento, t disparo, d turno, e fin, todos en segundos desde el inicio),
 * `al` alarma del sistema vigente, `can` cancelada en la consulta, `stop`/`play` del sonido,
 * `vis` sigue visible y `aviso` si se notificó a los oyentes.
 */
class ReminderEnginePollTableTest {
    private enum class Presence { AUSENTE, IGUAL, IGUAL_SONANDO, MAYOR, MENOR }

    private data class Case(val tipo: ReminderType, val phase: EntryPhase) {
        override fun toString() = "${tipo.name.take(3)} ${phase.name}"
    }

    private val cases = listOf(ReminderType.ALARMA, ReminderType.RECORDATORIO).flatMap { tipo ->
        EntryPhase.entries
            .filter { it != EntryPhase.DEFERRED || tipo == ReminderType.RECORDATORIO }
            .map { Case(tipo, it) }
    }

    private val closures = listOf<ReminderCloseReason?>(null) + ReminderCloseReason.entries

    /** Lleva la ocurrencia "a" a la fase pedida usando solo la interfaz del motor. */
    private fun build(case: Case): Pair<EngineFixture, List<RemoteReminder>> {
        var talking = false
        val f = EngineFixture(conversation = { talking })
        val vencimiento = if (case.phase == EntryPhase.SCHEDULED) S0 + 60 else S0 - 1
        val estado = if (case.phase == EntryPhase.SCHEDULED) {
            ReminderStatus.PENDIENTE
        } else {
            ReminderStatus.SONANDO
        }
        val target = testRemote("a", case.tipo, "x", vencimiento, estado)
        // Otra alarma ocupa el sonido para que la ocurrencia quede en cola.
        val others = if (case.phase == EntryPhase.QUEUED) {
            listOf(testRemote("0", vencimiento = S0 - 1, estado = ReminderStatus.SONANDO))
        } else {
            emptyList()
        }
        talking = case.phase == EntryPhase.DEFERRED
        f.apply(S0, *(others + target).toTypedArray())
        if (case.phase == EntryPhase.DONE) {
            f.clock.advance(
                if (case.tipo == ReminderType.RECORDATORIO) {
                    ReminderEngine.REMINDER_TONE_MS
                } else {
                    ReminderEngine.MAX_ALERT_MS
                },
            )
            f.engine.tick()
        }
        assertEquals("$case", case.phase, f.scheduledFor("a").phase)
        return f to others
    }

    private fun remoteFor(before: ReminderEntry, presence: Presence): RemoteReminder? {
        val vencimiento = when (presence) {
            Presence.AUSENTE -> return null
            Presence.IGUAL, Presence.IGUAL_SONANDO -> before.vencimiento
            Presence.MAYOR -> before.vencimiento + 3_600
            Presence.MENOR -> before.vencimiento - 30
        }
        val estado = if (presence == Presence.IGUAL_SONANDO) {
            ReminderStatus.SONANDO
        } else {
            ReminderStatus.PENDIENTE
        }
        return testRemote("a", before.tipo, "x", vencimiento, estado)
    }

    private fun poll(
        f: EngineFixture,
        others: List<RemoteReminder>,
        presence: Presence,
        closure: ReminderCloseReason?,
        waitMs: Long,
    ): String {
        val before = f.scheduledFor("a")
        f.clock.advance(waitMs)
        val cancelled = f.alarms.cancelled.size
        val stops = f.player.stops
        val plays = f.player.played.size
        val callbacks = f.alertsCallbacks
        val listed = others + listOfNotNull(remoteFor(before, presence))
        val closed = closure?.let { listOf(ReminderClosure("a", before.vencimiento, 1, it)) }
        f.engine.applyPoll(
            f.engine.beginPoll(),
            RemindersFetch.Ok(ReminderSnapshot(f.clock.now / 1000, listed, closed.orEmpty())),
        )
        fun at(millis: Long) = (millis - T0) / 1000
        val entry = f.store.state.entries.firstOrNull { it.ocurrencia == "a" }
        val words = mutableListOf<String>()
        if (entry == null) {
            words += "-"
        } else {
            val letter = when (entry.phase) {
                EntryPhase.SCHEDULED -> "S"
                EntryPhase.QUEUED -> "Q"
                EntryPhase.DEFERRED -> "F"
                EntryPhase.SOUNDING -> "R"
                EntryPhase.DONE -> "X"
            }
            words += "$letter v${entry.vencimiento - S0} t${at(entry.triggerAtMillis)}"
            if (entry.dueAtMillis != entry.triggerAtMillis) words += "d${at(entry.dueAtMillis)}"
            if (entry.endedAtMillis != 0L) words += "e${at(entry.endedAtMillis)}"
        }
        f.alarms.scheduled.filterKeys { it.ocurrencia == "a" }.forEach { (key, trigger) ->
            words += "al${key.vencimiento - S0}@${at(trigger)}"
        }
        if (f.alarms.cancelled.drop(cancelled).any { it.ocurrencia == "a" }) words += "can"
        if (f.player.stops > stops) words += "stop"
        if (f.player.played.drop(plays).any { it.key.ocurrencia == "a" }) words += "play"
        if (f.engine.visibleAlerts().any { it.key.ocurrencia == "a" }) words += "vis"
        if (f.alertsCallbacks > callbacks) words += "aviso"
        return words.joinToString(" ")
    }

    private fun table(presences: List<Presence>, waitMs: Long): String =
        cases.flatMap { case ->
            presences.map { presence ->
                val cells = closures.map { closure ->
                    val (f, others) = build(case)
                    poll(f, others, presence, closure, waitMs)
                }
                // Las cuatro columnas son: sin cierre, cancelado, visto y agotado.
                val row = if (cells.distinct().size == 1) "= ${cells[0]}" else cells.joinToString(" | ")
                "$case $presence: $row"
            }
        }.joinToString("\n")

    @Test
    fun `a poll right away leaves each phase as the table says`() {
        assertEquals(SOON, table(Presence.entries, waitMs = 1_000))
    }

    @Test
    fun `an absence after the two minute window leaves each phase as the table says`() {
        assertEquals(LATE, table(listOf(Presence.AUSENTE), waitMs = 130_000))
    }

    /** Las acciones sin enviar mandan sobre lo que diga Core. */
    @Test
    fun `pending actions of the user rule over what Core lists`() {
        val rows = cases
            // Un recordatorio sonando no se restaura desde disco.
            .filterNot {
                it.tipo == ReminderType.RECORDATORIO && it.phase == EntryPhase.SOUNDING
            }
            .flatMap { case ->
                ReminderActionType.entries.flatMap { type ->
                    Presence.entries.map { presence ->
                        val f = seeded(case, type)
                        val others = if (case.phase == EntryPhase.SOUNDING) {
                            emptyList()
                        } else {
                            listOf(
                                testRemote("0", vencimiento = S0 - 1, estado = ReminderStatus.SONANDO),
                            )
                        }
                        val cell =
                            poll(f, others, presence, ReminderCloseReason.CANCELADO, waitMs = 1_000)
                        "$case ${type.name} $presence: $cell"
                    }
                }
            }
        assertEquals(PENDING, rows.joinToString("\n"))
    }

    private fun seeded(case: Case, type: ReminderActionType): EngineFixture {
        val sounding = case.phase == EntryPhase.SOUNDING
        val trigger = if (case.phase == EntryPhase.SCHEDULED) T0 + 60_000 else T0 - 1_000
        val target = entry(
            tipo = case.tipo,
            venc = (trigger - T0) / 1000 + S0,
            trigger = trigger,
            phase = case.phase,
            started = if (sounding) T0 else 0L,
            ended = if (case.phase == EntryPhase.DONE) T0 else 0L,
        )
        val blocker = entry(
            oc = "0",
            venc = S0 - 1,
            trigger = T0 - 1_000,
            phase = EntryPhase.SOUNDING,
            started = T0,
        )
        val entries = if (sounding) arrayOf(target) else arrayOf(blocker, target)
        val state = stateOf(*entries, pending = listOf(action(venc = target.vencimiento, type = type)))
        val f = EngineFixture(state = state, conversation = { case.phase == EntryPhase.DEFERRED })
        assertEquals("$case", case.phase, f.scheduledFor("a").phase)
        return f
    }

    private companion object {
        val SOON = """
            ALA SCHEDULED AUSENTE: = - can
            ALA SCHEDULED IGUAL: = S v60 t60 al60@60
            ALA SCHEDULED IGUAL_SONANDO: = R v60 t60 d1 can play vis aviso
            ALA SCHEDULED MAYOR: = S v3660 t3660 al3660@3660 can
            ALA SCHEDULED MENOR: = S v30 t30 al30@30 can
            ALA QUEUED AUSENTE: X v-1 t-1 d0 e1 | - can | - can | Q v-1 t-1 d0
            ALA QUEUED IGUAL: = Q v-1 t-1 d0
            ALA QUEUED IGUAL_SONANDO: = Q v-1 t-1 d0
            ALA QUEUED MAYOR: = S v3599 t3599 al3599@3599
            ALA QUEUED MENOR: = Q v-31 t-31
            ALA SOUNDING AUSENTE: X v-1 t-1 d0 e1 stop aviso | X v-1 t-1 d0 e1 stop aviso | X v-1 t-1 d0 e1 stop aviso | R v-1 t-1 d0 vis
            ALA SOUNDING IGUAL: = R v-1 t-1 d0 vis
            ALA SOUNDING IGUAL_SONANDO: = R v-1 t-1 d0 vis
            ALA SOUNDING MAYOR: = S v3599 t3599 al3599@3599 stop aviso
            ALA SOUNDING MENOR: = R v-31 t-31 stop play vis aviso
            ALA DONE AUSENTE: = X v-1 t-1 d0 e600
            ALA DONE IGUAL: = X v-1 t-1 d0 e600
            ALA DONE IGUAL_SONANDO: = X v-1 t-1 d0 e600
            ALA DONE MAYOR: = S v3599 t3599 al3599@3599
            ALA DONE MENOR: = X v-1 t-1 d0 e600
            REC SCHEDULED AUSENTE: = - can
            REC SCHEDULED IGUAL: = S v60 t60 al60@60
            REC SCHEDULED IGUAL_SONANDO: = R v60 t60 d1 can play vis aviso
            REC SCHEDULED MAYOR: = S v3660 t3660 al3660@3660 can
            REC SCHEDULED MENOR: = S v30 t30 al30@30 can
            REC QUEUED AUSENTE: X v-1 t-1 d0 e1 | - can | - can | Q v-1 t-1 d0
            REC QUEUED IGUAL: = Q v-1 t-1 d0
            REC QUEUED IGUAL_SONANDO: = Q v-1 t-1 d0
            REC QUEUED MAYOR: = S v3599 t3599 al3599@3599
            REC QUEUED MENOR: = Q v-31 t-31
            REC DEFERRED AUSENTE: X v-1 t-1 d0 e1 | - can | - can | F v-1 t-1 d0
            REC DEFERRED IGUAL: = F v-1 t-1 d0
            REC DEFERRED IGUAL_SONANDO: = F v-1 t-1 d0
            REC DEFERRED MAYOR: = S v3599 t3599 al3599@3599
            REC DEFERRED MENOR: = F v-31 t-31
            REC SOUNDING AUSENTE: X v-1 t-1 d0 e0 stop aviso | X v-1 t-1 d0 e0 stop aviso | X v-1 t-1 d0 e0 stop aviso | X v-1 t-1 d0 e0 stop vis
            REC SOUNDING IGUAL: = X v-1 t-1 d0 e0 stop vis
            REC SOUNDING IGUAL_SONANDO: = X v-1 t-1 d0 e0 stop vis
            REC SOUNDING MAYOR: = S v3599 t3599 al3599@3599 stop aviso
            REC SOUNDING MENOR: = R v-31 t-31 stop play vis aviso
            REC DONE AUSENTE: = X v-1 t-1 d0 e0 aviso
            REC DONE IGUAL: = X v-1 t-1 d0 e0 vis
            REC DONE IGUAL_SONANDO: = X v-1 t-1 d0 e0 vis
            REC DONE MAYOR: = S v3599 t3599 al3599@3599 aviso
            REC DONE MENOR: = X v-1 t-1 d0 e0 vis
        """.trimIndent()
        val LATE = """
            ALA SCHEDULED AUSENTE: - can | - can | - can | R v60 t60 can play vis aviso
            ALA QUEUED AUSENTE: X v-1 t-1 d0 e130 | - can | - can | Q v-1 t-1 d0
            ALA SOUNDING AUSENTE: X v-1 t-1 d0 e130 stop aviso | X v-1 t-1 d0 e130 stop aviso | X v-1 t-1 d0 e130 stop aviso | R v-1 t-1 d0 vis
            ALA DONE AUSENTE: = X v-1 t-1 d0 e600
            REC SCHEDULED AUSENTE: - can | - can | - can | R v60 t60 can play vis aviso
            REC QUEUED AUSENTE: Q v-1 t-1 d0 | - can | - can | Q v-1 t-1 d0
            REC DEFERRED AUSENTE: R v-1 t-1 d0 play vis aviso | - can | - can | R v-1 t-1 d0 play vis aviso
            REC SOUNDING AUSENTE: X v-1 t-1 d0 e0 stop aviso | X v-1 t-1 d0 e0 stop aviso | X v-1 t-1 d0 e0 stop aviso | X v-1 t-1 d0 e0 stop vis
            REC DONE AUSENTE: X v-1 t-1 d0 e0 vis | X v-1 t-1 d0 e0 aviso | X v-1 t-1 d0 e0 aviso | X v-1 t-1 d0 e0 vis
        """.trimIndent()
        val PENDING = """
            ALA SCHEDULED VISTO AUSENTE: S v60 t60 al60@60
            ALA SCHEDULED VISTO IGUAL: S v60 t60 al60@60
            ALA SCHEDULED VISTO IGUAL_SONANDO: Q v60 t60 d1 can
            ALA SCHEDULED VISTO MAYOR: S v3660 t3660 al3660@3660 can
            ALA SCHEDULED VISTO MENOR: S v30 t30 al30@30 can
            ALA SCHEDULED POSPONER AUSENTE: S v60 t60 al60@60
            ALA SCHEDULED POSPONER IGUAL: S v60 t60 al60@60
            ALA SCHEDULED POSPONER IGUAL_SONANDO: S v60 t60 al60@60
            ALA SCHEDULED POSPONER MAYOR: S v60 t60 al60@60
            ALA SCHEDULED POSPONER MENOR: S v60 t60 al60@60
            ALA QUEUED VISTO AUSENTE: Q v-1 t-1
            ALA QUEUED VISTO IGUAL: Q v-1 t-1
            ALA QUEUED VISTO IGUAL_SONANDO: Q v-1 t-1
            ALA QUEUED VISTO MAYOR: S v3599 t3599 al3599@3599
            ALA QUEUED VISTO MENOR: Q v-31 t-31
            ALA QUEUED POSPONER AUSENTE: Q v-1 t-1
            ALA QUEUED POSPONER IGUAL: Q v-1 t-1
            ALA QUEUED POSPONER IGUAL_SONANDO: Q v-1 t-1
            ALA QUEUED POSPONER MAYOR: Q v-1 t-1
            ALA QUEUED POSPONER MENOR: Q v-1 t-1
            ALA SOUNDING VISTO AUSENTE: R v-1 t-1 vis
            ALA SOUNDING VISTO IGUAL: R v-1 t-1 vis
            ALA SOUNDING VISTO IGUAL_SONANDO: R v-1 t-1 vis
            ALA SOUNDING VISTO MAYOR: S v3599 t3599 al3599@3599 stop aviso
            ALA SOUNDING VISTO MENOR: R v-31 t-31 stop play vis aviso
            ALA SOUNDING POSPONER AUSENTE: R v-1 t-1 vis
            ALA SOUNDING POSPONER IGUAL: R v-1 t-1 vis
            ALA SOUNDING POSPONER IGUAL_SONANDO: R v-1 t-1 vis
            ALA SOUNDING POSPONER MAYOR: R v-1 t-1 vis
            ALA SOUNDING POSPONER MENOR: R v-1 t-1 vis
            ALA DONE VISTO AUSENTE: X v-1 t-1 e0
            ALA DONE VISTO IGUAL: X v-1 t-1 e0
            ALA DONE VISTO IGUAL_SONANDO: X v-1 t-1 e0
            ALA DONE VISTO MAYOR: X v-1 t-1 e0
            ALA DONE VISTO MENOR: X v-1 t-1 e0
            ALA DONE POSPONER AUSENTE: X v-1 t-1 e0
            ALA DONE POSPONER IGUAL: X v-1 t-1 e0
            ALA DONE POSPONER IGUAL_SONANDO: X v-1 t-1 e0
            ALA DONE POSPONER MAYOR: X v-1 t-1 e0
            ALA DONE POSPONER MENOR: X v-1 t-1 e0
            REC SCHEDULED VISTO AUSENTE: S v60 t60 al60@60
            REC SCHEDULED VISTO IGUAL: S v60 t60 al60@60
            REC SCHEDULED VISTO IGUAL_SONANDO: Q v60 t60 d1 can
            REC SCHEDULED VISTO MAYOR: S v3660 t3660 al3660@3660 can
            REC SCHEDULED VISTO MENOR: S v30 t30 al30@30 can
            REC SCHEDULED POSPONER AUSENTE: S v60 t60 al60@60
            REC SCHEDULED POSPONER IGUAL: S v60 t60 al60@60
            REC SCHEDULED POSPONER IGUAL_SONANDO: S v60 t60 al60@60
            REC SCHEDULED POSPONER MAYOR: S v60 t60 al60@60
            REC SCHEDULED POSPONER MENOR: S v60 t60 al60@60
            REC QUEUED VISTO AUSENTE: Q v-1 t-1
            REC QUEUED VISTO IGUAL: Q v-1 t-1
            REC QUEUED VISTO IGUAL_SONANDO: Q v-1 t-1
            REC QUEUED VISTO MAYOR: S v3599 t3599 al3599@3599
            REC QUEUED VISTO MENOR: Q v-31 t-31
            REC QUEUED POSPONER AUSENTE: Q v-1 t-1
            REC QUEUED POSPONER IGUAL: Q v-1 t-1
            REC QUEUED POSPONER IGUAL_SONANDO: Q v-1 t-1
            REC QUEUED POSPONER MAYOR: Q v-1 t-1
            REC QUEUED POSPONER MENOR: Q v-1 t-1
            REC DEFERRED VISTO AUSENTE: F v-1 t-1
            REC DEFERRED VISTO IGUAL: F v-1 t-1
            REC DEFERRED VISTO IGUAL_SONANDO: F v-1 t-1
            REC DEFERRED VISTO MAYOR: S v3599 t3599 al3599@3599
            REC DEFERRED VISTO MENOR: Q v-31 t-31
            REC DEFERRED POSPONER AUSENTE: F v-1 t-1
            REC DEFERRED POSPONER IGUAL: F v-1 t-1
            REC DEFERRED POSPONER IGUAL_SONANDO: F v-1 t-1
            REC DEFERRED POSPONER MAYOR: F v-1 t-1
            REC DEFERRED POSPONER MENOR: F v-1 t-1
            REC DONE VISTO AUSENTE: X v-1 t-1 e0
            REC DONE VISTO IGUAL: X v-1 t-1 e0
            REC DONE VISTO IGUAL_SONANDO: X v-1 t-1 e0
            REC DONE VISTO MAYOR: X v-1 t-1 e0
            REC DONE VISTO MENOR: X v-1 t-1 e0
            REC DONE POSPONER AUSENTE: X v-1 t-1 e0
            REC DONE POSPONER IGUAL: X v-1 t-1 e0
            REC DONE POSPONER IGUAL_SONANDO: X v-1 t-1 e0
            REC DONE POSPONER MAYOR: X v-1 t-1 e0
            REC DONE POSPONER MENOR: X v-1 t-1 e0
        """.trimIndent()
    }
}
