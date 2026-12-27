package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Test

class ReminderEngineAnchorlessAbsenceTest {
    @Test
    fun `absence of an anchor-less deferred recordatorio evaluates both sides of the wall window`() {
        fun anchorlessDeferred(): EngineFixture {
            val f = EngineFixture(state = stateOf(
                entry(oc = "a", tipo = ReminderType.RECORDATORIO, venc = S0 + 60, trigger = T0 + 60_000, phase = EntryPhase.SCHEDULED),
            ), conversation = { true })
            f.engine.onActionOutcome(action(oc = "a", type = ReminderActionType.POSPONER), ReminderActionOutcome.Done(S0 - 10))
            assertEquals(EntryPhase.DEFERRED, f.store.state.entries.single().phase)
            return f
        }
        val inside = anchorlessDeferred()
        inside.elapsed.advance(100)
        inside.clock.advance(100)
        inside.engine.applyPoll(inside.engine.beginPoll(), RemindersFetch.Ok(ReminderSnapshot(S0, emptyList())))
        assertEquals(EntryPhase.DONE, inside.store.state.entries.single().phase)

        val outside = anchorlessDeferred()
        outside.elapsed.advance(200_000)
        outside.clock.advance(200_000)
        outside.engine.applyPoll(outside.engine.beginPoll(), RemindersFetch.Ok(ReminderSnapshot(S0 + 200, emptyList())))
        assertEquals(EntryPhase.SOUNDING, outside.store.state.entries.single().phase)
    }
}
