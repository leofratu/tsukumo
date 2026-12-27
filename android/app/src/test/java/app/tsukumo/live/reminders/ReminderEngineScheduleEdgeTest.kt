package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Test

class ReminderEngineScheduleEdgeTest {
    @Test
    fun `postpone anchors with the elapsed time read after setting the alarm`() {
        val f = EngineFixture()
        val r = testRemote("a", vencimiento = S0 - 1, estado = ReminderStatus.SONANDO)
        f.applyList(S0, r)
        f.alarms.onSchedule = { f.elapsed.advance(7) }
        f.engine.userAction(r.key, ReminderActionType.POSPONER)
        assertAnchoredOnTrigger(f)
    }

    @Test
    fun `adoption anchors with the elapsed time read after setting the alarm`() {
        val f = EngineFixture(state = stateOf(entry(), savedElapsed = 0L))
        f.alarms.onSchedule = { f.elapsed.advance(7) }
        f.engine.onActionOutcome(
            action(type = ReminderActionType.POSPONER),
            ReminderActionOutcome.Done(S0 + 600),
        )
        assertAnchoredOnTrigger(f)
    }

    /** Sin pasar tiempo, reanclar devuelve el disparo solo si el ancla apunta a él. */
    private fun assertAnchoredOnTrigger(f: EngineFixture) {
        f.alarms.onSchedule = null
        val trigger = f.scheduledFor("a").triggerAtMillis
        f.engine.reanchorAfterClockChange()
        assertEquals(trigger, f.scheduledFor("a").triggerAtMillis)
    }

    @Test
    fun `an early local alarm on an entry without anchor does not anchor it`() {
        val trigger = T0 + 1_000_000
        val f = EngineFixture(state = duplicateState(trigger))
        expireSound(f)
        val key = f.scheduledFor("a").key
        f.clock.jump(500)
        f.engine.onLocalAlarm(key)
        f.clock.jump(-500)
        f.engine.onLocalAlarm(key)
        assertEquals(trigger, f.scheduledFor("a").triggerAtMillis)
        assertEquals(trigger, f.alarms.scheduled[key])
    }

    @Test
    fun `the first sound keeps the elapsed anchor the entry already had`() {
        val f = EngineFixture()
        val r = testRemote("a", vencimiento = S0 + 60)
        f.apply(S0, r)
        f.clock.jump(500)
        f.clock.advance(60_000)
        f.engine.onLocalAlarm(r.key)
        assertEquals(EntryPhase.SOUNDING, f.scheduledFor("a").phase)
        f.engine.reanchorAfterClockChange()
        assertEquals(T0 + 60_500, f.scheduledFor("a").triggerAtMillis)
    }

    @Test
    fun `the absence of a queued entry drops the elapsed anchor of its key`() {
        // dueAt lejano: la conversación las sigue difiriendo.
        val deferred = entry(tipo = ReminderType.RECORDATORIO, phase = EntryPhase.DEFERRED, dueAt = T0 + 1_000_000)
        val f = EngineFixture(
            state = stateOf(deferred, deferred, savedElapsed = 0L),
            conversation = { true },
        )
        // Entre ancla + plazo (reloj elapsed) y disparo + plazo (reloj de pared).
        f.clock.jump(500)
        f.clock.advance(60_000 + ReminderEngine.VENCIDO_LIST_MS - 400)
        f.apply(S0 + 180)
        assertEquals(
            listOf(EntryPhase.DONE, EntryPhase.DEFERRED),
            f.store.state.entries.map { it.phase },
        )
    }

    @Test
    fun `between two closures with the same revision the last one listed wins`() {
        assertEquals(EntryPhase.DONE, phaseAfterClosures(ReminderCloseReason.AGOTADO, ReminderCloseReason.CANCELADO))
        assertEquals(EntryPhase.SOUNDING, phaseAfterClosures(ReminderCloseReason.CANCELADO, ReminderCloseReason.AGOTADO))
    }

    private fun phaseAfterClosures(vararg reasons: ReminderCloseReason): EntryPhase {
        val f = EngineFixture()
        val r = testRemote("a", vencimiento = S0, estado = ReminderStatus.SONANDO)
        f.applyList(S0, r)
        val closures = reasons.map { ReminderClosure("a", r.vencimiento, 1, it) }
        f.engine.applyPoll(
            f.engine.beginPoll(),
            RemindersFetch.Ok(ReminderSnapshot(S0, emptyList(), closures)),
        )
        return f.scheduledFor("a").phase
    }
}
