package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderEnginePollTest {
    @Test
    fun `unauthorized poll pauses actions once and repeated polls do not resave`() {
        val f = EngineFixture()
        val first = f.engine.applyPoll(f.engine.beginPoll(), RemindersFetch.Unauthorized)
        assertEquals(PollApplyResult.IGNORED, first)
        assertTrue(f.store.state.actionsPaused)
        val saves = f.store.saves
        val second = f.engine.applyPoll(f.engine.beginPoll(), RemindersFetch.Unauthorized)
        assertEquals(PollApplyResult.IGNORED, second)
        assertEquals(saves, f.store.saves)
    }

    @Test
    fun `poll of queued and deferred entries absent from Core cancels within and after the absence window`() {
        val recDeferred = stateOf(
            entry(
                oc = "r",
                tipo = ReminderType.RECORDATORIO,
                venc = S0 + 60,
                trigger = T0 + 60_000,
                phase = EntryPhase.DEFERRED,
                dueAt = T0 + 60_000,
            ),
        )
        val g = EngineFixture(state = recDeferred, conversation = { true })
        g.engine.applyPoll(g.engine.beginPoll(), RemindersFetch.Ok(ReminderSnapshot(S0, emptyList())))
        assertEquals(EntryPhase.DONE, g.scheduledFor("r").phase)

        val oldDeferred = stateOf(
            entry(
                oc = "r",
                tipo = ReminderType.RECORDATORIO,
                venc = S0 - 1000,
                trigger = T0 - 1_000_000,
                phase = EntryPhase.DEFERRED,
                dueAt = T0 + 1_000_000,
            ),
        )
        val h = EngineFixture(state = oldDeferred, conversation = { true })
        h.engine.applyPoll(h.engine.beginPoll(), RemindersFetch.Ok(ReminderSnapshot(S0, emptyList())))
        assertEquals(EntryPhase.DEFERRED, h.scheduledFor("r").phase)

        val oldAlarm = stateOf(
            entry(
                oc = "t",
                tipo = ReminderType.TEMPORIZADOR,
                venc = S0 - 1000,
                trigger = T0 - 1_000_000,
                phase = EntryPhase.DEFERRED,
                dueAt = T0 + 1_000_000,
            ),
        )
        val k = EngineFixture(state = oldAlarm, conversation = { true })
        k.engine.applyPoll(k.engine.beginPoll(), RemindersFetch.Ok(ReminderSnapshot(S0, emptyList())))
        assertEquals(EntryPhase.DEFERRED, k.scheduledFor("t").phase)

        val queuedInWindow = stateOf(
            entry(oc = "q", tipo = ReminderType.RECORDATORIO, venc = S0 + 60, trigger = T0 + 30_000, phase = EntryPhase.QUEUED, dueAt = T0 + 30_000),
        )
        val m = EngineFixture(state = queuedInWindow, conversation = { true })
        m.engine.applyPoll(m.engine.beginPoll(), RemindersFetch.Ok(ReminderSnapshot(S0, emptyList())))
        assertEquals(EntryPhase.DONE, m.store.state.entries.single().phase)
    }

    @Test
    fun `poll of a sounding entry absent from Core stops it when within the absence window and after`() {
        val f = EngineFixture()
        val r = testRemote("a", vencimiento = S0 - 1, estado = ReminderStatus.SONANDO)
        f.applyList(S0, r)
        f.elapsed.advance(100)
        f.clock.advance(100)
        f.engine.applyPoll(f.engine.beginPoll(), RemindersFetch.Ok(ReminderSnapshot(S0, emptyList())))
        assertEquals(EntryPhase.DONE, f.scheduledFor("a").phase)
        assertEquals(1, f.player.stops)

        val oldSounding = stateOf(
            entry(
                oc = "r",
                tipo = ReminderType.ALARMA,
                venc = S0 - 1000,
                trigger = T0 - 1_000_000,
                phase = EntryPhase.SOUNDING,
                started = T0 - 1_000,
            ),
        )
        val g = EngineFixture(state = oldSounding)
        g.engine.applyPoll(g.engine.beginPoll(), RemindersFetch.Ok(ReminderSnapshot(S0, emptyList())))
        // outside the absence window the fresh poll absence is not a cancellation yet
        assertEquals(EntryPhase.SOUNDING, g.scheduledFor("r").phase)
        assertEquals(0, g.player.stops)
    }

    @Test
    fun `poll of a scheduled entry absent from Core cancels its alarm`() {
        val f = EngineFixture()
        val r = testRemote()
        f.applyList(S0, r)
        f.engine.applyPoll(f.engine.beginPoll(), RemindersFetch.Ok(ReminderSnapshot(S0 + 1, emptyList())))
        assertTrue(r.key in f.alarms.cancelled)
        assertTrue(f.store.state.entries.none { it.ocurrencia == "a" })
    }

    @Test
    fun `poll of a done recordatorio removes its lingering visible alert only within the window`() {
        val f = EngineFixture()
        val r = testRemote("a", ReminderType.RECORDATORIO, vencimiento = S0)
        f.applyList(S0, r)
        f.elapsed.advance(ReminderEngine.REMINDER_TONE_MS)
        f.clock.advance(ReminderEngine.REMINDER_TONE_MS)
        f.engine.tick()
        val lingering = f.scheduledFor("a")
        assertEquals(EntryPhase.DONE, lingering.phase)
        assertEquals(1, f.engine.visibleAlerts().size)
        f.engine.applyPoll(f.engine.beginPoll(), RemindersFetch.Ok(ReminderSnapshot(S0 + 1, emptyList())))
        assertTrue(f.engine.visibleAlerts().isEmpty())

        val g = EngineFixture()
        g.applyList(S0, r)
        g.elapsed.advance(ReminderEngine.REMINDER_TONE_MS)
        g.clock.advance(ReminderEngine.REMINDER_TONE_MS)
        g.engine.tick()
        assertEquals(1, g.engine.visibleAlerts().size)
        g.engine.applyPoll(g.engine.beginPoll(), RemindersFetch.Ok(ReminderSnapshot(S0 + 500, emptyList())))
        assertEquals(1, g.engine.visibleAlerts().size)
    }

    @Test
    fun `poll of a done entry adopts a new cycle only when newer and not blocked`() {
        val f = EngineFixture()
        val r = testRemote("a", vencimiento = S0)
        f.applyList(S0, r)
        f.engine.tick()
        f.clock.advance(1_000)
        f.elapsed.advance(600_000)
        f.engine.tick()
        assertEquals(EntryPhase.DONE, f.scheduledFor("a").phase)
        val renewed = testRemote("a", vencimiento = S0 + 60)
        f.applyList(S0 + 10, renewed)
        assertEquals(S0 + 60, f.scheduledFor("a").vencimiento)
        assertEquals(EntryPhase.SCHEDULED, f.scheduledFor("a").phase)
    }

    @Test
    fun `poll of a done entry does not adopt a cycle blocked by pending posponer or visto`() {
        for (type in listOf(ReminderActionType.POSPONER, ReminderActionType.VISTO)) {
            val done = entry(oc = "a", venc = S0, phase = EntryPhase.DONE, ended = T0 - 1_000)
            val f = EngineFixture(state = stateOf(done, pending = listOf(action(oc = "a", venc = S0, type = type))))
            val renewed = testRemote("a", vencimiento = S0 + 60)
            f.applyList(S0 + 1, renewed)
            assertEquals(EntryPhase.DONE, f.scheduledFor("a").phase)
            assertEquals(S0, f.scheduledFor("a").vencimiento)
        }
    }

    @Test
    fun `poll of a done entry does not adopt a cycle not beyond postponedThrough`() {
        val done = entry(oc = "a", venc = S0, phase = EntryPhase.DONE, ended = T0 - 1_000, postponed = S0 + 100)
        val f = EngineFixture(state = stateOf(done))
        f.applyList(S0 + 1, testRemote("a", vencimiento = S0 + 60))
        assertEquals(EntryPhase.DONE, f.scheduledFor("a").phase)
        assertEquals(S0 + 100, f.scheduledFor("a").postponedThrough)
    }

    @Test
    fun `poll of a pending postpone keeps the entry untouched even when Core lists it`() {
        val f = EngineFixture(state = stateOf(
            entry(oc = "a", venc = S0 + 60),
            pending = listOf(action(oc = "a", venc = S0 + 60, type = ReminderActionType.POSPONER)),
        ))
        val r = testRemote("a", vencimiento = S0 + 60)
        f.applyList(S0, r)
        assertTrue(f.scheduledFor("a").key in f.alarms.scheduled)
        assertEquals(S0 + 60, f.scheduledFor("a").vencimiento)
    }
}
