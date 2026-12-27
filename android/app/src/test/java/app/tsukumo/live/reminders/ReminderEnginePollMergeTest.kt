package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderEnginePollMergeTest {
    @Test
    fun `poll of equal vencimiento updates sounding entries with and without trigger changes`() {
        val initial = stateOf(
            entry(venc = S0 + 60, trigger = T0 + 60_000, phase = EntryPhase.SOUNDING, started = T0 - 1_000),
        )
        val f = EngineFixture(state = initial)
        val r = testRemote("a", ReminderType.TEMPORIZADOR, "nuevo", vencimiento = S0 + 60, estado = ReminderStatus.PENDIENTE)
        f.applyList(S0 + 30, r)
        assertEquals(ReminderType.TEMPORIZADOR, f.scheduledFor("a").tipo)
        assertEquals("nuevo", f.scheduledFor("a").texto)
        assertEquals(T0 + 30_000, f.scheduledFor("a").triggerAtMillis)

        val g = EngineFixture(state = initial)
        g.applyList(S0, testRemote("a", ReminderType.ALARMA, "x", vencimiento = S0 + 60, estado = ReminderStatus.PENDIENTE))
        assertEquals(T0 + 60_000, g.scheduledFor("a").triggerAtMillis)
    }

    @Test
    fun `poll of equal vencimiento updates queued and deferred triggers and text`() {
        for (phase in listOf(EntryPhase.QUEUED, EntryPhase.DEFERRED)) {
            val initial = stateOf(
                entry(oc = "a", tipo = ReminderType.RECORDATORIO, venc = S0 + 60, trigger = T0 + 60_000, phase = phase, dueAt = T0 + 60_000),
            )
            val f = EngineFixture(state = initial, conversation = { true })
            f.applyList(S0 + 30, testRemote("a", ReminderType.RECORDATORIO, "x", vencimiento = S0 + 60, estado = ReminderStatus.PENDIENTE))
            assertEquals(T0 + 30_000, f.scheduledFor("a").triggerAtMillis)
            assertEquals(EntryPhase.DEFERRED, f.scheduledFor("a").phase)

            val g = EngineFixture(state = initial, conversation = { true })
            g.applyList(S0, testRemote("a", ReminderType.RECORDATORIO, "x", vencimiento = S0 + 60, estado = ReminderStatus.PENDIENTE))
            assertEquals(T0 + 60_000, g.scheduledFor("a").triggerAtMillis)
        }
    }

    @Test
    fun `poll of equal vencimiento updates scheduled entries when due or still pending`() {
        for (status in listOf(ReminderStatus.SONANDO, ReminderStatus.VENCIDO, ReminderStatus.PENDIENTE)) {
            val dueEntry = if (status == ReminderStatus.PENDIENTE) {
                entry(oc = "a", venc = S0, trigger = T0 + 60_000, phase = EntryPhase.SCHEDULED)
            } else {
                entry(oc = "a", venc = S0 + 60, trigger = T0 + 60_000, phase = EntryPhase.SCHEDULED)
            }
            val k = EngineFixture(state = stateOf(dueEntry), conversation = { true })
            val dueVenc = if (status == ReminderStatus.PENDIENTE) S0 else S0 + 60
            k.applyList(S0, testRemote("a", ReminderType.TEMPORIZADOR, "n", vencimiento = dueVenc, estado = status))
            assertEquals("estado $status", EntryPhase.SOUNDING, k.scheduledFor("a").phase)
        }
        val futureEntry = entry(oc = "a", venc = S0 + 60, trigger = T0 + 60_000, phase = EntryPhase.SCHEDULED)
        val h = EngineFixture(state = stateOf(futureEntry))
        h.applyList(S0, testRemote("a", ReminderType.TEMPORIZADOR, "n", vencimiento = S0 + 60, estado = ReminderStatus.PENDIENTE))
        assertEquals(EntryPhase.SCHEDULED, h.scheduledFor("a").phase)
        assertEquals(T0 + 60_000, h.scheduledFor("a").triggerAtMillis)
    }

    @Test
    fun `poll of equal vencimiento scheduled with a changed trigger and same text`() {
        val initial = stateOf(entry(oc = "a", tipo = ReminderType.RECORDATORIO, venc = S0 + 60, trigger = T0 + 90_000, phase = EntryPhase.SCHEDULED))
        val f = EngineFixture(state = initial)
        f.applyList(S0, testRemote("a", ReminderType.RECORDATORIO, "x", vencimiento = S0 + 60, estado = ReminderStatus.PENDIENTE))
        assertEquals(T0 + 60_000, f.scheduledFor("a").triggerAtMillis)
        assertEquals(EntryPhase.SCHEDULED, f.scheduledFor("a").phase)
    }

    @Test
    fun `poll with a different vencimiento stops sounding and replaces queued and scheduled entries`() {
        val sounding = EngineFixture()
        val r = testRemote("a", vencimiento = S0 - 1, estado = ReminderStatus.SONANDO)
        sounding.applyList(S0, r)
        sounding.elapsed.advance(100)
        sounding.clock.advance(100)
        sounding.applyList(S0 + 1, testRemote("a", vencimiento = S0 + 120, estado = ReminderStatus.PENDIENTE))
        assertEquals(1, sounding.player.stops)
        assertEquals(S0 + 120, sounding.scheduledFor("a").vencimiento)

        val queued = EngineFixture(conversation = { true })
        val rec = testRemote("q", ReminderType.RECORDATORIO, vencimiento = S0 + 60, estado = ReminderStatus.PENDIENTE)
        queued.applyList(S0, rec)
        queued.applyList(S0 + 1, testRemote("q", ReminderType.RECORDATORIO, vencimiento = S0 + 120, estado = ReminderStatus.PENDIENTE))
        assertEquals(S0 + 120, queued.scheduledFor("q").vencimiento)

        val scheduled = EngineFixture()
        val a1 = testRemote("s", vencimiento = S0 + 60, estado = ReminderStatus.PENDIENTE)
        scheduled.applyList(S0, a1)
        scheduled.applyList(S0 + 1, testRemote("s", vencimiento = S0 + 120, estado = ReminderStatus.PENDIENTE))
        assertTrue(a1.key in scheduled.alarms.cancelled)
        assertEquals(S0 + 120, scheduled.scheduledFor("s").vencimiento)
        assertEquals(EntryPhase.SCHEDULED, scheduled.scheduledFor("s").phase)
    }

    @Test
    fun `poll prunes expired pending actions and entries on its own`() {
        val f = EngineFixture(state = stateOf(pending = listOf(action(type = ReminderActionType.VISTO, queued = T0))))
        f.clock.advance(ReminderEngine.ACTION_EXPIRE_MS + 1_000)
        f.elapsed.advance(ReminderEngine.ACTION_EXPIRE_MS + 1_000)
        f.engine.applyPoll(f.engine.beginPoll(), RemindersFetch.Ok(ReminderSnapshot(S0, emptyList())))
        assertTrue(f.store.state.pendingActions.isEmpty())
    }

    @Test
    fun `new remote pending reminders are scheduled or queued based on their trigger`() {
        val f = EngineFixture()
        f.applyList(S0, testRemote("pendingFuture", vencimiento = S0 + 60, estado = ReminderStatus.PENDIENTE))
        assertEquals(EntryPhase.SCHEDULED, f.scheduledFor("pendingFuture").phase)

        val g = EngineFixture(conversation = { true })
        g.applyList(S0, testRemote("pendingDue", ReminderType.RECORDATORIO, vencimiento = S0 - 1, estado = ReminderStatus.PENDIENTE))
        assertEquals(EntryPhase.DEFERRED, g.scheduledFor("pendingDue").phase)

        val h = EngineFixture(conversation = { true })
        h.applyList(S0, testRemote("vencido", ReminderType.RECORDATORIO, vencimiento = S0 + 60, estado = ReminderStatus.VENCIDO))
        assertEquals(EntryPhase.DEFERRED, h.scheduledFor("vencido").phase)

        val k = EngineFixture(conversation = { true })
        k.applyList(S0, testRemote("sonando", ReminderType.RECORDATORIO, vencimiento = S0 + 60, estado = ReminderStatus.SONANDO))
        assertEquals(EntryPhase.DEFERRED, k.scheduledFor("sonando").phase)
    }
}
