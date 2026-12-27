package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderEngineLocalAlarmTest {
    @Test
    fun `local alarm on an entry that is not scheduled processes the queue`() {
        val f = EngineFixture()
        val r = testRemote("a", vencimiento = S0, estado = ReminderStatus.SONANDO)
        f.applyList(S0, r)
        assertEquals(EntryPhase.SOUNDING, f.scheduledFor("a").phase)
        val saves = f.store.saves
        f.engine.onLocalAlarm(r.key)
        assertEquals(1, f.player.played.size)
        f.elapsed.advance(ReminderEngine.MAX_ALERT_MS)
        f.clock.advance(ReminderEngine.MAX_ALERT_MS)
        f.engine.onLocalAlarm(r.key)
        assertEquals(EntryPhase.DONE, f.scheduledFor("a").phase)
        assertEquals(1, f.player.stops)
        assertTrue(f.store.saves > saves)
    }

    @Test
    fun `local alarm early with a mismatched dueAt rewrites the entry once`() {
        val initial = stateOf(entry(venc = S0 + 60, trigger = T0 + 60_000, dueAt = T0 + 10_000, phase = EntryPhase.SCHEDULED))
        val f = EngineFixture(state = initial)
        f.engine.onLocalAlarm(f.scheduledFor("a").key)
        assertEquals(T0 + 60_000, f.scheduledFor("a").triggerAtMillis)
        assertEquals(T0 + 60_000, f.scheduledFor("a").dueAtMillis)

        val g = EngineFixture(state = stateOf(entry(venc = S0 + 60, trigger = T0 + 60_000, dueAt = T0 + 60_000, phase = EntryPhase.SCHEDULED)))
        val saves = g.store.saves
        g.engine.onLocalAlarm(g.scheduledFor("a").key)
        assertEquals(saves, g.store.saves)
        assertEquals(T0 + 60_000, g.scheduledFor("a").triggerAtMillis)
    }

    @Test
    fun `local alarm more than an hour late is dropped unless Core still lists it sounding`() {
        val f = EngineFixture(state = stateOf(entry(venc = S0 + 60, trigger = T0 + 60_000), savedElapsed = 0L))
        f.elapsed.advance(ReminderEngine.MAX_LATE_MS + 2_000_000)
        f.engine.onLocalAlarm(f.scheduledFor("a").key)
        assertEquals(EntryPhase.DONE, f.scheduledFor("a").phase)

        val g = EngineFixture()
        val r = testRemote("a", vencimiento = S0 - 1, estado = ReminderStatus.SONANDO)
        g.applyList(S0, r)
        val alertKey = g.engine.activeAlert()!!.key
        g.engine.userAction(alertKey, ReminderActionType.POSPONER)
        val local = g.scheduledFor("a")
        g.clock.advance(ReminderEngine.MAX_LATE_MS + 2_000_000)
        val saves = g.store.saves
        g.engine.onLocalAlarm(local.key)
        assertEquals(EntryPhase.DONE, g.store.state.entries.single().phase)
        assertTrue("saves=$saves", g.store.saves > saves)
    }

    @Test
    fun `local alarm prunes old finished entries when it queues a due one`() {
        val initial = stateOf(
            entry(oc = "viejo", phase = EntryPhase.DONE, ended = T0),
            entry(oc = "a", venc = S0 + 3600, trigger = T0 + 3_600_000),
        )
        val f = EngineFixture(state = initial)
        f.clock.advance(49L * 60 * 60 * 1000 + 3_601_000)
        f.elapsed.advance(49L * 60 * 60 * 1000 + 3_601_000)
        f.engine.onLocalAlarm(f.scheduledFor("a").key)
        assertTrue(f.store.state.entries.none { it.ocurrencia == "viejo" })
    }

    @Test
    fun `an early local alarm is rescheduled and does not sound early`() {
        val f = EngineFixture()
        val r = testRemote("r", ReminderType.ALARMA, "despertar", vencimiento = TEST_BASE_SERVER + 60)
        f.apply(TEST_BASE_SERVER, r)
        f.clock.advance(30_000)
        f.engine.onLocalAlarm(r.key)
        assertTrue(f.player.played.isEmpty())
        assertEquals(TEST_BASE_NOW + 60_000, f.alarms.scheduled[r.key])
        f.clock.advance(30_000)
        f.engine.onLocalAlarm(r.key)
        assertEquals(listOf(r.key), f.player.played.map { it.key })
    }

    @Test
    fun `local alarm on an entry that is not scheduled does not prune`() {
        val old = entry(oc = "viejo", phase = EntryPhase.DONE, ended = T0 - ReminderEngine.PRUNE_AFTER_MS + 500)
        val ringing = entry(oc = "a", venc = S0 - 1, trigger = T0 - 1_000, phase = EntryPhase.SOUNDING, started = T0)
        val f = EngineFixture(state = stateOf(old, ringing))
        f.clock.advance(1_000)
        f.engine.onLocalAlarm(ringing.key)
        assertTrue(f.store.state.entries.any { it.ocurrencia == "viejo" })
    }
}
