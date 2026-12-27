package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderEngineUserActionSourceTest {
    @Test
    fun `userAction can rebuild a source from an active sound after the entry disappeared`() {
        val initial = stateOf(
            entry(oc = "a", venc = S0 + 60, trigger = T0 + 60_000, phase = EntryPhase.SCHEDULED),
            entry(oc = "a", venc = S0 - 1, trigger = T0 - 1_000, phase = EntryPhase.SOUNDING, started = T0 - 1_000),
        )
        val f = EngineFixture(state = initial)
        assertEquals(listOf("a"), f.player.played.map { it.key.ocurrencia })
        f.engine.onActionOutcome(action(oc = "a", type = ReminderActionType.POSPONER), ReminderActionOutcome.Gone)
        assertTrue(f.store.state.entries.isEmpty())
        assertTrue(f.engine.visibleAlerts().isNotEmpty())
        f.engine.userAction(ReminderKey("a", S0 - 1), ReminderActionType.POSPONER)
        assertEquals("a", f.store.state.entries.first { it.ocurrencia == "a" }.ocurrencia)
        assertEquals(1, f.player.stops)
        assertTrue(f.store.state.pendingActions.any { it.type == ReminderActionType.POSPONER })
    }

    @Test
    fun `userAction can rebuild a source from a visible alert when another sound is active`() {
        val initial = stateOf(
            entry(oc = "a", venc = S0 + 60, trigger = T0 + 60_000, phase = EntryPhase.SCHEDULED),
            entry(oc = "a", venc = S0 - 1, trigger = T0 - 1_000, phase = EntryPhase.SOUNDING, started = T0 - 1_000),
            entry(oc = "b", venc = S0 - 1, trigger = T0 - 1_000, phase = EntryPhase.SOUNDING, started = T0 - 1_000),
        )
        val f = EngineFixture(state = initial)
        assertTrue(f.engine.visibleAlerts().any { it.key.ocurrencia == "a" })
        f.engine.onActionOutcome(action(oc = "a", type = ReminderActionType.POSPONER), ReminderActionOutcome.Gone)
        assertTrue(f.engine.visibleAlerts().any { it.key.ocurrencia == "a" })
        f.engine.userAction(ReminderKey("a", S0 - 1), ReminderActionType.POSPONER)
        assertEquals("a", f.store.state.entries.first { it.ocurrencia == "a" }.ocurrencia)
        assertEquals(0, f.player.stops)
        assertTrue(f.engine.visibleAlerts().any { it.key.ocurrencia == "b" })
        assertTrue(f.engine.visibleAlerts().none { it.key.ocurrencia == "a" })
    }

    @Test
    fun `posponer on a duplicate done entry with an active sound still proceeds`() {
        val initial = stateOf(
            entry(oc = "a", venc = S0 - 1, phase = EntryPhase.DONE, ended = T0),
            entry(oc = "a", venc = S0 - 1, trigger = T0 - 1_000, phase = EntryPhase.SOUNDING, started = T0 - 1_000),
        )
        val f = EngineFixture(state = initial)
        f.engine.userAction(ReminderKey("a", S0 - 1), ReminderActionType.POSPONER)
        assertTrue(f.store.state.pendingActions.any { it.type == ReminderActionType.POSPONER })
    }
}
