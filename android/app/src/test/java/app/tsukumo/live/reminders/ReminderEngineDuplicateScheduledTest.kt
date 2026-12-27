package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderEngineDuplicateScheduledTest {
    @Test
    fun `local alarm on a duplicate scheduled entry with no anchor and future trigger reschedules it`() {
        val f = EngineFixture(state = duplicateState(T0 + 1_000_000))
        expireSound(f)
        val key = f.store.state.entries.first { it.phase == EntryPhase.SCHEDULED }.key
        f.engine.onLocalAlarm(key)
        assertEquals(T0 + 1_000_000, f.alarms.scheduled[key])
        assertEquals(EntryPhase.SCHEDULED, f.store.state.entries.first().phase)
    }

    @Test
    fun `local alarm on a duplicate scheduled entry with no anchor and old trigger drops it after an hour`() {
        val trigger = T0 - ReminderEngine.MAX_LATE_MS + 100_000
        val f = EngineFixture(state = duplicateState(trigger))
        expireSound(f)
        val key = f.store.state.entries.first { it.phase == EntryPhase.SCHEDULED }.key
        f.engine.onLocalAlarm(key)
        assertEquals(EntryPhase.DONE, f.store.state.entries.first().phase)
        assertTrue(key in f.alarms.cancelled)
    }

    @Test
    fun `local alarm on a duplicate scheduled entry with no anchor within the window queues it`() {
        val f = EngineFixture(state = duplicateState(T0 + 100_000))
        expireSound(f)
        val key = f.store.state.entries.first { it.phase == EntryPhase.SCHEDULED }.key
        f.engine.onLocalAlarm(key)
        assertEquals(EntryPhase.SOUNDING, f.store.state.entries.first().phase)
        assertEquals(2, f.player.played.size)
    }
}
