package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Test

class ReminderEngineReanchorFallbackTest {
    @Test
    fun `reanchor of a non absolute scheduled entry without elapsed anchor falls back to wall time`() {
        val state = ReminderState(
            entries = listOf(
                entry(trigger = T0 + 1_000_000, phase = EntryPhase.SCHEDULED),
                entry(trigger = T0 + 1_000_000, phase = EntryPhase.SOUNDING, started = T0),
            ),
            savedElapsedRealtimeMs = 0L,
        )
        val f = EngineFixture(state = state)
        expireSound(f)
        f.engine.reanchorAfterClockChange()
        val scheduled = f.store.state.entries.first { it.phase == EntryPhase.SCHEDULED }
        assertEquals(T0 + 1_000_000, scheduled.triggerAtMillis)
    }

    @Test
    fun `reanchor of a duplicate sounding entry without elapsed anchor uses its stored trigger`() {
        val state = ReminderState(
            entries = listOf(
                entry(trigger = T0 + 1_000_000, phase = EntryPhase.SOUNDING, started = T0),
                entry(trigger = T0 + 1_000_000, phase = EntryPhase.SOUNDING, started = T0),
            ),
            savedElapsedRealtimeMs = 0L,
        )
        val f = EngineFixture(state = state)
        expireSound(f)
        f.engine.reanchorAfterClockChange()
        val sounding = f.store.state.entries.last { it.phase == EntryPhase.SOUNDING }
        assertEquals(T0 + 1_000_000, sounding.triggerAtMillis)
    }

    @Test
    fun `clock jump with an empty state still persists the offset`() {
        val f = EngineFixture()
        f.clock.jump(5_000)
        f.engine.stateSnapshot()
        assertEquals(-5_000L, f.store.state.serverOffsetMs)
    }
}
