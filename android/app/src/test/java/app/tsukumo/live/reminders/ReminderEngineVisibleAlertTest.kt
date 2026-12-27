package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderEngineVisibleAlertTest {
    @Test
    fun `reanchor of a sounding entry without its visible alert still updates the sound`() {
        val initial = stateOf(
            entry(oc = "a", tipo = ReminderType.RECORDATORIO, venc = S0 + 60, trigger = T0 + 60_000, phase = EntryPhase.DONE, ended = T0),
            entry(oc = "a", venc = S0 - 1000, trigger = T0 - 1_000_000, phase = EntryPhase.SOUNDING, started = T0 - 1_000),
        )
        val f = EngineFixture(state = initial)
        assertTrue(f.engine.visibleAlerts().isNotEmpty())
        f.engine.applyPoll(f.engine.beginPoll(), RemindersFetch.Ok(ReminderSnapshot(S0, emptyList())))
        // the lingering recordatorio alert was removed while the alarm keeps sounding
        assertTrue(f.engine.activeAlert() != null)
        f.clock.advance(500)
        f.elapsed.advance(1_000)
        f.engine.reanchorAfterClockChange()
        assertEquals(T0 - 2_000, f.engine.activeAlert()!!.startedAtMillis)
    }
}
