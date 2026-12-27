package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderEngineRunnableActionTest {
    @Test
    fun `a second take of runnable actions leaves the in-flight posponer filtered out`() {
        val f = EngineFixture(state = stateOf(
            entry(oc = "a", venc = S0 + 60, trigger = T0 + 60_000, phase = EntryPhase.SCHEDULED),
            pending = listOf(action(oc = "a", type = ReminderActionType.POSPONER)),
        ))
        assertEquals(1, f.engine.takeRunnableActions().size)
        assertTrue(f.engine.takeRunnableActions().isEmpty())
        assertEquals(1, f.store.state.pendingActions.size)
    }

    @Test
    fun `done posponer with a positive vencimiento and no entry leaves state untouched`() {
        val f = EngineFixture()
        f.engine.onActionOutcome(action(oc = "ghost", type = ReminderActionType.POSPONER), ReminderActionOutcome.Done(S0 + 120))
        assertTrue(f.store.state.entries.isEmpty())
        assertTrue(f.alarms.scheduled.isEmpty())
    }
}
