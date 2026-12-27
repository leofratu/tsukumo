package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReminderEngineNextTickTest {
    @Test
    fun `next tick delay skips an action whose id is already in flight`() {
        val action = PendingAction(
            ReminderKey("a", S0 + 60), ReminderActionType.POSPONER, 10,
            queuedAtMillis = T0, attempts = 0, nextAttemptAtMillis = T0, targetAtMillis = T0 + 60_000,
        )
        val f = EngineFixture(state = ReminderState(
            entries = listOf(entry(oc = "a", venc = S0 + 60, trigger = T0 + 60_000, phase = EntryPhase.SCHEDULED)),
            pendingActions = listOf(action),
        ))
        assertEquals(1, f.engine.takeRunnableActions().size)
        assertNull(f.engine.nextTickDelayMs())
    }
}
