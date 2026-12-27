package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderEngineDuplicateSoundTest {
    @Test
    fun `a wall jump after the duplicate sound expired exercises the missing absolute anchor`() {
        val f = EngineFixture(state = duplicateState(T0 + 1_000_000))
        expireSound(f)
        f.clock.jump(5_000)
        val state = f.engine.stateSnapshot()
        val scheduled = state.entries.first { it.phase == EntryPhase.SCHEDULED }
        assertEquals(T0 + 1_000_000, scheduled.triggerAtMillis)
    }

    @Test
    fun `reanchor after the duplicate sound expired uses the wall fallback when the anchor vanished`() {
        val f = EngineFixture(state = duplicateState(T0 + 1_000_000))
        expireSound(f)
        f.engine.reanchorAfterClockChange()
        val scheduled = f.store.state.entries.first { it.phase == EntryPhase.SCHEDULED }
        assertEquals(T0 + 1_000_000, scheduled.triggerAtMillis)
        assertEquals(T0 + 1_000_000, f.alarms.scheduled[scheduled.key])
    }

    @Test
    fun `reanchor with no sound or anchor for a surviving duplicate sounding entry uses its own trigger`() {
        val f = EngineFixture(state = duplicateState(T0 + 1_000_000))
        expireSound(f)
        f.engine.reanchorAfterClockChange()
        val sounding = f.store.state.entries.last { it.phase == EntryPhase.SOUNDING }
        assertEquals(T0 + 1_000_000, sounding.triggerAtMillis)
    }

    @Test
    fun `stopping absent sounding entries with shared occurrence also stops after the sound is already gone`() {
        val initial = ReminderState(
            entries = listOf(
                entry(oc = "a", venc = S0 - 1, trigger = T0 - 1_000, phase = EntryPhase.SOUNDING, started = T0 - 1_000),
                entry(oc = "b", venc = S0 - 1, trigger = T0 - 1_000, phase = EntryPhase.SOUNDING, started = T0 - 1_000),
                entry(oc = "a", venc = S0 - 1, trigger = T0 - 1_000, phase = EntryPhase.SOUNDING, started = T0 - 1_000),
            ),
        )
        val f = EngineFixture(state = initial)
        f.engine.applyPoll(f.engine.beginPoll(), RemindersFetch.Ok(ReminderSnapshot(S0, emptyList())))
        assertTrue(f.store.state.entries.all { it.phase == EntryPhase.DONE })
    }
}
