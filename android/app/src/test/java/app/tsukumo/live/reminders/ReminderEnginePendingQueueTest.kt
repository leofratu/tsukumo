package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderEnginePendingQueueTest {
    @Test
    fun `repeating an action keeps the queued one with its times`() {
        val f = EngineFixture(state = stateOf(entry()))
        val key = ReminderKey("a", S0 + 60)
        f.engine.userAction(key, ReminderActionType.VISTO)
        val first = f.store.state.pendingActions.single()
        f.clock.advance(1_000)
        f.elapsed.advance(1_000)
        f.engine.userAction(key, ReminderActionType.VISTO)

        assertEquals(first, f.store.state.pendingActions.single())
    }

    @Test
    fun `a 401 keeps the replaced postpone marked so its late answer changes nothing`() {
        val f = EngineFixture(state = stateOf(entry()))
        val key = ReminderKey("a", S0 + 60)
        f.engine.userAction(key, ReminderActionType.POSPONER, 10)
        val first = f.engine.takeRunnableActions().single()
        f.clock.advance(1_000)
        f.elapsed.advance(1_000)
        f.engine.userAction(key, ReminderActionType.POSPONER, 5)
        val second = f.engine.takeRunnableActions().single()
        f.engine.onActionOutcome(second, ReminderActionOutcome.Unauthorized)
        f.engine.onActionOutcome(first, ReminderActionOutcome.Gone)

        assertEquals(EntryPhase.SCHEDULED, f.scheduledFor("a").phase)
        assertEquals(second.actionId, f.store.state.pendingActions.single().actionId)
    }

    @Test
    fun `a clock jump moves the three times of a pending action`() {
        val pending = action(queued = T0, next = T0 + 5_000, target = T0 + 60_000)
        val f = EngineFixture(state = stateOf(pending = listOf(pending)))
        f.clock.jump(10_000)
        f.engine.stateSnapshot()

        assertEquals(
            pending.copy(
                queuedAtMillis = T0 + 10_000,
                nextAttemptAtMillis = T0 + 15_000,
                targetAtMillis = T0 + 70_000,
            ),
            f.store.state.pendingActions.single(),
        )
    }

    @Test
    fun `an expired alert withdraws its unsent postpone but not the one in flight`() {
        for (inFlight in listOf(false, true)) {
            val f = EngineFixture(state = stateOf(entry()))
            f.engine.userAction(ReminderKey("a", S0 + 60), ReminderActionType.POSPONER, 1)
            if (inFlight) assertEquals(1, f.engine.takeRunnableActions().size)
            f.clock.advance(60_000)
            f.elapsed.advance(60_000)
            f.fire()
            assertEquals(EntryPhase.SOUNDING, f.scheduledFor("a").phase)
            f.clock.advance(ReminderEngine.MAX_ALERT_MS)
            f.elapsed.advance(ReminderEngine.MAX_ALERT_MS)
            f.engine.tick()

            assertEquals(EntryPhase.DONE, f.scheduledFor("a").phase)
            assertTrue(
                "en vuelo=$inFlight",
                f.store.state.pendingActions.size == if (inFlight) 1 else 0,
            )
            f.engine.takeRunnableActions()
            assertEquals(
                "en vuelo=$inFlight",
                if (inFlight) 1 else 0,
                f.store.state.pendingActions.size,
            )
        }
    }
}
