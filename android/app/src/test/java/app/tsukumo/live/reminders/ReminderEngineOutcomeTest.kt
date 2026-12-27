package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderEngineOutcomeTest {
    @Test
    fun `outcome of an action that is not pending still leaves or applies state safely`() {
        val f = EngineFixture()
        val ghost = action(oc = "ghost", type = ReminderActionType.VISTO)
        f.engine.onActionOutcome(ghost, ReminderActionOutcome.Done())
        assertEquals(0, f.store.state.pendingActions.size)
        f.engine.onActionOutcome(ghost, ReminderActionOutcome.Retry)
        assertTrue(f.store.state.pendingActions.isEmpty())
    }

    @Test
    fun `superseded action with unauthorized outcome is still handled and pauses actions`() {
        val f = EngineFixture()
        val r = testRemote("a", vencimiento = S0 - 1, estado = ReminderStatus.SONANDO)
        f.applyList(S0, r)
        val key = f.engine.visibleAlerts().single().key
        f.engine.userAction(key, ReminderActionType.POSPONER)
        val old = f.engine.takeRunnableActions().single()
        // a replacement with a different action id on the same occurrence supersedes the in-flight one
        f.engine.userAction(ReminderKey("a", S0 + 61), ReminderActionType.VISTO)
        f.engine.onActionOutcome(old, ReminderActionOutcome.Unauthorized)
        assertTrue(f.store.state.actionsPaused)
    }

    @Test
    fun `unauthorized outcome when already paused keeps the paused state`() {
        val f = EngineFixture(state = stateOf(paused = true, pending = listOf(action())))
        val saves = f.store.saves
        f.engine.onActionOutcome(action(), ReminderActionOutcome.Unauthorized)
        assertTrue(f.store.state.actionsPaused)
        assertEquals(saves, f.store.saves)
        assertEquals(1, f.store.state.pendingActions.size)
    }

    @Test
    fun `gone posponer handles missing, done, sounding and scheduled entries`() {
        val ghost = action(oc = "ghost", type = ReminderActionType.POSPONER)
        val missing = EngineFixture()
        missing.engine.onActionOutcome(ghost, ReminderActionOutcome.Gone)
        assertTrue(missing.store.state.entries.isEmpty())

        val done = EngineFixture(state = stateOf(entry(oc = "a", phase = EntryPhase.DONE, ended = T0)))
        done.engine.onActionOutcome(action(oc = "a", type = ReminderActionType.POSPONER), ReminderActionOutcome.Gone)
        assertEquals(EntryPhase.DONE, done.scheduledFor("a").phase)

        val sounding = EngineFixture()
        val r = testRemote("a", vencimiento = S0, estado = ReminderStatus.SONANDO)
        sounding.applyList(S0, r)
        sounding.engine.onActionOutcome(action(oc = "a", type = ReminderActionType.POSPONER), ReminderActionOutcome.Gone)
        assertEquals(EntryPhase.DONE, sounding.scheduledFor("a").phase)
        assertEquals(1, sounding.player.stops)
        assertTrue(sounding.engine.visibleAlerts().isEmpty())

        val scheduled = EngineFixture(state = stateOf(entry(oc = "a", venc = S0 + 60)))
        scheduled.engine.onActionOutcome(action(oc = "a", type = ReminderActionType.POSPONER), ReminderActionOutcome.Gone)
        assertTrue(scheduled.store.state.entries.isEmpty())
        assertTrue(scheduled.alarms.cancelled.isNotEmpty())
    }

    @Test
    fun `gone posponer removes a lingering visible done reminder`() {
        val f = EngineFixture()
        val r = testRemote("a", ReminderType.RECORDATORIO, vencimiento = S0)
        f.applyList(S0, r)
        f.elapsed.advance(ReminderEngine.REMINDER_TONE_MS)
        f.clock.advance(ReminderEngine.REMINDER_TONE_MS)
        f.engine.tick()
        assertTrue(f.engine.visibleAlerts().isNotEmpty())
        f.engine.onActionOutcome(action(oc = "a", type = ReminderActionType.POSPONER), ReminderActionOutcome.Gone)
        assertTrue(f.engine.visibleAlerts().isEmpty())
    }

    @Test
    fun `done posponer with missing vencimiento ignores adoption and handles each phase`() {
        val nullV = EngineFixture(state = stateOf(entry(oc = "a", venc = S0 + 60)))
        nullV.engine.onActionOutcome(action(oc = "a", type = ReminderActionType.POSPONER), ReminderActionOutcome.Done(null))
        assertEquals(S0 + 60, nullV.scheduledFor("a").vencimiento)

        val zeroV = EngineFixture(state = stateOf(entry(oc = "a", venc = S0 + 60)))
        zeroV.engine.onActionOutcome(action(oc = "a", type = ReminderActionType.POSPONER), ReminderActionOutcome.Done(0L))
        assertEquals(S0 + 60, zeroV.scheduledFor("a").vencimiento)

        val adopted = EngineFixture(state = stateOf(entry(oc = "a", venc = S0 + 60, trigger = T0 + 60_000)))
        adopted.engine.onActionOutcome(action(oc = "a", type = ReminderActionType.POSPONER), ReminderActionOutcome.Done(S0 + 120))
        assertEquals(S0 + 120, adopted.scheduledFor("a").vencimiento)
        assertEquals(T0 + 120_000, adopted.scheduledFor("a").triggerAtMillis)
        assertTrue(adopted.alarms.cancelled.isNotEmpty())
        assertEquals(T0 + 120_000, adopted.alarms.scheduled[adopted.scheduledFor("a").key])

        val done = EngineFixture(state = stateOf(entry(oc = "a", venc = S0 + 60, phase = EntryPhase.DONE, ended = T0)))
        done.engine.onActionOutcome(action(oc = "a", type = ReminderActionType.POSPONER), ReminderActionOutcome.Done(S0 + 120))
        assertEquals(S0 + 60, done.scheduledFor("a").vencimiento)

        val same = EngineFixture(state = stateOf(entry(oc = "a", venc = S0 + 60, trigger = T0 + 60_000)))
        same.engine.onActionOutcome(action(oc = "a", type = ReminderActionType.POSPONER), ReminderActionOutcome.Done(S0 + 60))
        assertEquals(S0 + 60, same.scheduledFor("a").vencimiento)
        assertEquals(T0 + 60_000, same.scheduledFor("a").triggerAtMillis)
    }

    @Test
    fun `done posponer adopts queued deferred and sounding entries`() {
        val queued = EngineFixture(state = stateOf(entry(oc = "a", venc = S0 + 60, trigger = T0 + 60_000, phase = EntryPhase.QUEUED)), conversation = { true })
        queued.engine.onActionOutcome(action(oc = "a", type = ReminderActionType.POSPONER), ReminderActionOutcome.Done(S0 + 120))
        assertEquals(S0 + 120, queued.scheduledFor("a").vencimiento)

        val deferred = EngineFixture(state = stateOf(
            entry(oc = "a", tipo = ReminderType.RECORDATORIO, venc = S0 + 60, trigger = T0 + 60_000, phase = EntryPhase.DEFERRED, dueAt = T0 + 60_000),
        ), conversation = { true })
        deferred.engine.onActionOutcome(action(oc = "a", type = ReminderActionType.POSPONER), ReminderActionOutcome.Done(S0 - 1))
        assertEquals(S0 - 1, deferred.scheduledFor("a").vencimiento)
        assertTrue(deferred.scheduledFor("a").phase != EntryPhase.DONE)

        val sounding = EngineFixture()
        sounding.applyList(S0, testRemote("a", vencimiento = S0, estado = ReminderStatus.SONANDO))
        sounding.engine.onActionOutcome(action(oc = "a", type = ReminderActionType.POSPONER), ReminderActionOutcome.Done(S0 + 120))
        assertEquals(S0 + 120, sounding.scheduledFor("a").vencimiento)
        assertEquals(EntryPhase.SOUNDING, sounding.scheduledFor("a").phase)
    }

    @Test
    fun `posponer done adopts an already due trigger into queued without an elapsed anchor until processed`() {
        val f = EngineFixture(state = stateOf(
            entry(oc = "a", tipo = ReminderType.RECORDATORIO, venc = S0 + 60, trigger = T0 + 60_000, phase = EntryPhase.SCHEDULED),
        ), conversation = { true })
        f.engine.onActionOutcome(action(oc = "a", type = ReminderActionType.VISTO), ReminderActionOutcome.Done())
        val posponer = action(oc = "a", type = ReminderActionType.POSPONER)
        f.engine.onActionOutcome(posponer, ReminderActionOutcome.Done(S0 - 10))
        val e = f.scheduledFor("a")
        assertEquals(S0 - 10, e.vencimiento)
        assertEquals(EntryPhase.DEFERRED, e.phase)
        // reanchor of a deferred entry without an elapsed anchor leaves it unchanged
        f.engine.reanchorAfterClockChange()
        assertEquals(e, f.scheduledFor("a"))

        // absence of that anchor-less deferred entry exercises the wall-clock absence path
        f.elapsed.advance(100)
        f.clock.advance(100)
        f.engine.applyPoll(f.engine.beginPoll(), RemindersFetch.Ok(ReminderSnapshot(S0, emptyList())))
        assertTrue(f.store.state.entries.isNotEmpty())
        f.elapsed.advance(200_000)
        f.clock.advance(200_000)
        f.engine.applyPoll(f.engine.beginPoll(), RemindersFetch.Ok(ReminderSnapshot(S0 + 200, emptyList())))
        assertTrue(f.store.state.entries.isNotEmpty())
    }

    @Test
    fun `retry of a posponer drops it when another visto for the same occurrence is pending`() {
        val f = EngineFixture(state = stateOf(
            pending = listOf(
                action(oc = "a", type = ReminderActionType.VISTO),
                action(oc = "a", type = ReminderActionType.POSPONER),
            ),
        ))
        val posponer = f.store.state.pendingActions.first { it.type == ReminderActionType.POSPONER }
        f.engine.onActionOutcome(posponer, ReminderActionOutcome.Retry)
        assertTrue(f.store.state.pendingActions.none { it.type == ReminderActionType.POSPONER })
        assertTrue(f.store.state.pendingActions.any { it.type == ReminderActionType.VISTO })

        val g = EngineFixture(state = stateOf(pending = listOf(action(oc = "a", type = ReminderActionType.VISTO))))
        g.engine.onActionOutcome(action(oc = "a", type = ReminderActionType.POSPONER), ReminderActionOutcome.Retry)
        assertEquals(1, g.store.state.pendingActions.size)
    }

    @Test
    fun `retry of a visto action checks its own action id and increments attempts`() {
        val f = EngineFixture(state = stateOf(pending = listOf(action(oc = "a", type = ReminderActionType.VISTO))))
        val visto = f.store.state.pendingActions.single()
        f.engine.onActionOutcome(visto, ReminderActionOutcome.Retry)
        val pending = f.store.state.pendingActions.single()
        assertEquals(1, pending.attempts)
        assertEquals(T0 + ReminderEngine.ACTION_RETRY_BASE_MS, pending.nextAttemptAtMillis)
    }

    @Test
    fun `a successful outcome for an unknown visto action still prunes old entries`() {
        val initial = stateOf(
            entry(oc = "viejo", phase = EntryPhase.DONE, ended = T0),
            entry(oc = "a", venc = S0 + 60),
        )
        val f = EngineFixture(state = initial)
        f.clock.advance(49L * 60 * 60 * 1000)
        f.elapsed.advance(49L * 60 * 60 * 1000)
        f.engine.onActionOutcome(action(oc = "ghost", type = ReminderActionType.VISTO), ReminderActionOutcome.Done())
        assertTrue(f.store.state.entries.none { it.ocurrencia == "viejo" })
    }

    @Test
    fun `done posponer does not cancel the alarm of an adopted entry that was not scheduled`() {
        val waiting = entry(oc = "a", tipo = ReminderType.RECORDATORIO, phase = EntryPhase.DEFERRED)
        val f = EngineFixture(state = stateOf(waiting), conversation = { true })
        f.alarms.cancelled.clear()
        f.engine.onActionOutcome(action(type = ReminderActionType.POSPONER), ReminderActionOutcome.Done(S0 + 120))
        assertEquals(S0 + 120, f.scheduledFor("a").vencimiento)
        assertFalse(waiting.key in f.alarms.cancelled)
    }
}
