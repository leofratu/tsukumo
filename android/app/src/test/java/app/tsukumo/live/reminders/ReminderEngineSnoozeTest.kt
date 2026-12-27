package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderEngineSnoozeTest {
    @Test
    fun `userAction refuses posponer while a visto is pending or when an unknown key has no source`() {
        val f = EngineFixture(state = stateOf(
            entry(oc = "a", venc = S0 + 60),
            pending = listOf(action(oc = "a", type = ReminderActionType.VISTO)),
        ))
        f.engine.userAction(ReminderKey("a", S0 + 60), ReminderActionType.POSPONER)
        assertTrue(f.store.state.pendingActions.none { it.type == ReminderActionType.POSPONER })

        val g = EngineFixture()
        g.engine.userAction(ReminderKey("ghost", 5), ReminderActionType.POSPONER)
        assertTrue(g.store.state.pendingActions.isEmpty())

        g.engine.userAction(ReminderKey("ghost", 5), ReminderActionType.VISTO)
        assertEquals(1, g.store.state.pendingActions.size)
        g.engine.userAction(ReminderKey("ghost", 5), ReminderActionType.VISTO)
        assertTrue(g.alarms.scheduled.isEmpty())
        assertEquals(1, g.store.state.pendingActions.size)
    }

    @Test
    fun `posponer on a finished but still visible reminder is allowed`() {
        val f = EngineFixture()
        val r = testRemote("a", ReminderType.RECORDATORIO, vencimiento = S0)
        f.applyList(S0, r)
        f.elapsed.advance(ReminderEngine.REMINDER_TONE_MS)
        f.clock.advance(ReminderEngine.REMINDER_TONE_MS)
        f.engine.tick()
        val e = f.scheduledFor("a")
        assertEquals(EntryPhase.DONE, e.phase)
        assertTrue(f.engine.visibleAlerts().any { it.key.ocurrencia == "a" })
        f.engine.userAction(e.key, ReminderActionType.POSPONER)
        assertTrue(f.store.state.pendingActions.any { it.type == ReminderActionType.POSPONER })
    }

    @Test
    fun `userAction prunes old finished entries`() {
        val initial = stateOf(
            entry(oc = "viejo", phase = EntryPhase.DONE, ended = T0),
            entry(oc = "a", venc = S0 + 60),
        )
        val f = EngineFixture(state = initial)
        f.clock.advance(49L * 60 * 60 * 1000)
        f.elapsed.advance(49L * 60 * 60 * 1000)
        f.engine.userAction(ReminderKey("a", S0 + 60), ReminderActionType.VISTO)
        assertTrue(f.store.state.entries.none { it.ocurrencia == "viejo" })
    }

    @Test
    fun `takeRunnableActions expires old pending actions and respects the exact expiry boundary`() {
        val f = EngineFixture(state = stateOf(pending = listOf(action(type = ReminderActionType.VISTO, queued = T0))))
        f.clock.advance(ReminderEngine.ACTION_EXPIRE_MS)
        assertEquals(1, f.engine.takeRunnableActions().size)

        val g = EngineFixture(state = stateOf(pending = listOf(action(oc = "old", type = ReminderActionType.VISTO, queued = T0))))
        g.clock.advance(ReminderEngine.ACTION_EXPIRE_MS + 1)
        assertTrue(g.engine.takeRunnableActions().isEmpty())
        assertTrue(g.store.state.pendingActions.isEmpty())
    }

    @Test
    fun `takeRunnableActions keeps posponeres until their entry is done and removes those for done entries`() {
        val f = EngineFixture(state = stateOf(
            entry(oc = "a", venc = S0 + 60, phase = EntryPhase.SCHEDULED),
            pending = listOf(action(oc = "a", venc = S0 + 60, type = ReminderActionType.POSPONER)),
        ))
        assertEquals(1, f.engine.takeRunnableActions().size)

        val g = EngineFixture(state = stateOf(
            entry(oc = "a", venc = S0 + 60, phase = EntryPhase.DONE, ended = T0),
            pending = listOf(action(oc = "a", venc = S0 + 60, type = ReminderActionType.POSPONER)),
        ))
        assertTrue(g.engine.takeRunnableActions().isEmpty())
        assertTrue(g.store.state.pendingActions.isEmpty())

        val h = EngineFixture(state = stateOf(
            entry(oc = "a", venc = S0 + 60, phase = EntryPhase.SCHEDULED),
            pending = listOf(action(oc = "a", venc = S0 + 60, type = ReminderActionType.VISTO)),
        ))
        assertEquals(1, h.engine.takeRunnableActions().size)
    }

    @Test
    fun `takeRunnableActions with paused actions returns empty before sending`() {
        val f = EngineFixture(state = stateOf(
            pending = listOf(action(type = ReminderActionType.VISTO, queued = T0, target = T0 + 60_000)),
            paused = true,
        ))
        assertTrue(f.engine.takeRunnableActions().isEmpty())
    }

    @Test
    fun `takeRunnableActions computes a posponer whose entry is gone or already has a higher ceiling`() {
        val f = EngineFixture(state = stateOf(
            pending = listOf(action(oc = "ghost", venc = S0 + 60, type = ReminderActionType.POSPONER, target = T0 + 60_000)),
        ))
        val run = f.engine.takeRunnableActions()
        assertEquals(1, run.size)
        assertEquals(1, run.single().minutos)
        assertEquals(T0, run.single().sentAtMillis)

        val g = EngineFixture(state = stateOf(
            entry(oc = "a", venc = S0 + 60, postponed = S0 + 100_000),
            pending = listOf(action(oc = "a", venc = S0 + 60, type = ReminderActionType.POSPONER, target = T0 + 60_000)),
        ))
        val run2 = g.engine.takeRunnableActions()
        assertEquals(1, run2.single().minutos)
        assertEquals(S0 + 100_000, g.scheduledFor("a").postponedThrough)
    }
}
