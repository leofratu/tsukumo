package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Test

class ReminderEngineAnchorTest {
    private val relative = stateOf(entry(), savedElapsed = 0L)

    @Test
    fun `reanchor reschedules an elapsed anchored alarm without a wall jump`() {
        val f = EngineFixture(state = relative)
        f.alarms.scheduled.clear()
        f.engine.reanchorAfterClockChange()
        assertEquals(T0 + 60_000, f.alarms.scheduled[entry().key])
    }

    @Test
    fun `reanchor of an overdue scheduled entry triggers now and not in the past`() {
        val f = EngineFixture(state = relative)
        f.clock.advance(90_000)
        f.engine.reanchorAfterClockChange()
        assertEquals(T0 + 90_000, f.scheduledFor("a").triggerAtMillis)
        assertEquals(T0 + 90_000, f.alarms.scheduled[entry().key])
    }

    @Test
    fun `a Core confirmation after reboot makes the elapsed anchor rule again`() {
        val f = EngineFixture(state = stateOf(entry(), savedElapsed = 1_000_000L))
        f.apply(S0, testRemote(vencimiento = S0 + 60))
        f.clock.jump(5_000)
        f.engine.stateSnapshot()
        assertEquals(T0 + 65_000, f.scheduledFor("a").triggerAtMillis)
        assertEquals(T0 + 65_000, f.alarms.scheduled[entry().key])
    }

    @Test
    fun `an entry that Core declares due does not keep the anchor of its forgotten alarm`() {
        val later = entry(venc = S0 + 3_600, trigger = T0 + 3_600_000)
        val f = EngineFixture(state = stateOf(later, savedElapsed = 0L))
        f.apply(S0 + 4_100, testRemote(vencimiento = S0 + 3_600))
        f.clock.advance(200_000)
        f.apply(S0 + 4_300)
        assertEquals(EntryPhase.SOUNDING, f.scheduledFor("a").phase)
    }
}
