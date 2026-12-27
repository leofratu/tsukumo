package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderEngineExpiryTest {
    @Test
    fun `next tick delay covers sounding reminder, sounding alarm, deferred and queued entries`() {
        val reminder = EngineFixture()
        reminder.applyList(S0, testRemote("a", ReminderType.RECORDATORIO, vencimiento = S0, estado = ReminderStatus.SONANDO))
        assertEquals(ReminderEngine.REMINDER_TONE_MS, reminder.engine.nextTickDelayMs())

        val alarm = EngineFixture()
        alarm.applyList(S0, testRemote("a", ReminderType.ALARMA, vencimiento = S0, estado = ReminderStatus.SONANDO))
        assertEquals(ReminderEngine.MAX_ALERT_MS, alarm.engine.nextTickDelayMs())

        var conversation = true
        val deferred = EngineFixture(
            state = stateOf(entry(oc = "a", tipo = ReminderType.RECORDATORIO, venc = S0 + 60, trigger = T0 + 1_000, phase = EntryPhase.DEFERRED, dueAt = T0 + 1_000)),
            conversation = { conversation },
        )
        assertEquals(61_000L, deferred.engine.nextTickDelayMs())
        conversation = false
        assertEquals(0L, deferred.engine.nextTickDelayMs())

        val queued = EngineFixture()
        queued.applyList(
            S0,
            testRemote("a", vencimiento = S0, estado = ReminderStatus.SONANDO),
            testRemote("b", vencimiento = S0, estado = ReminderStatus.SONANDO),
        )
        assertEquals(EntryPhase.QUEUED, queued.scheduledFor("b").phase)
        assertEquals(ReminderEngine.MAX_ALERT_MS, queued.engine.nextTickDelayMs())

        val empty = EngineFixture()
        assertNull(empty.engine.nextTickDelayMs())
    }

    @Test
    fun `next tick delay includes pending action backoff and ignores paused or due actions`() {
        val f = EngineFixture(state = stateOf(
            pending = listOf(action(type = ReminderActionType.VISTO, queued = T0, next = T0 + 5_000)),
        ))
        assertEquals(5_000L, f.engine.nextTickDelayMs())

        val due = EngineFixture(state = stateOf(
            pending = listOf(action(type = ReminderActionType.VISTO, queued = T0, next = T0)),
        ))
        assertNull(due.engine.nextTickDelayMs())

        val paused = EngineFixture(state = stateOf(
            pending = listOf(action(type = ReminderActionType.VISTO, queued = T0, next = T0 + 5_000)),
            paused = true,
        ))
        assertNull(paused.engine.nextTickDelayMs())
    }

    @Test
    fun `absence of a sounding recordatorio applies the sounding margin and anchors`() {
        val f = EngineFixture()
        f.applyList(S0, testRemote("a", ReminderType.RECORDATORIO, vencimiento = S0 - 1, estado = ReminderStatus.SONANDO))
        f.elapsed.advance(100)
        f.clock.advance(100)
        f.engine.applyPoll(f.engine.beginPoll(), RemindersFetch.Ok(ReminderSnapshot(S0, emptyList())))
        assertEquals(EntryPhase.DONE, f.scheduledFor("a").phase)
        assertEquals(T0, f.scheduledFor("a").endedAtMillis)
    }

    @Test
    fun `recordatorio tone expiry ignores a duplicate first entry and withdraws pending posponer`() {
        val duplicate = EngineFixture(state = stateOf(
            entry(oc = "a", venc = S0 - 1, phase = EntryPhase.DONE, ended = T0),
            entry(oc = "a", tipo = ReminderType.RECORDATORIO, venc = S0 - 1, trigger = T0, phase = EntryPhase.QUEUED, dueAt = T0),
        ))
        duplicate.elapsed.advance(ReminderEngine.REMINDER_TONE_MS)
        duplicate.clock.advance(ReminderEngine.REMINDER_TONE_MS)
        duplicate.engine.tick()
        assertTrue(duplicate.player.stops >= 1)

        val withPending = EngineFixture(state = stateOf(
            entry(oc = "a", tipo = ReminderType.RECORDATORIO, venc = S0 - 1, trigger = T0, phase = EntryPhase.QUEUED, dueAt = T0),
            pending = listOf(
                action(oc = "a", venc = S0 - 1, type = ReminderActionType.POSPONER),
                action(oc = "a", venc = S0 - 1, type = ReminderActionType.VISTO),
                action(oc = "otra", venc = S0 - 1, type = ReminderActionType.POSPONER),
            ),
        ))
        withPending.elapsed.advance(ReminderEngine.REMINDER_TONE_MS)
        withPending.clock.advance(ReminderEngine.REMINDER_TONE_MS)
        withPending.engine.tick()
        val remaining = withPending.store.state.pendingActions
        assertEquals(2, remaining.size)
        assertTrue(remaining.any { it.key.ocurrencia == "otra" })
        assertTrue(remaining.any { it.type == ReminderActionType.VISTO })
    }

    @Test
    fun `withdraw of a pending posponer leaves in-flight posponeres untouched`() {
        val f = EngineFixture(state = stateOf(
            entry(oc = "a", tipo = ReminderType.RECORDATORIO, venc = S0 - 1, trigger = T0, phase = EntryPhase.QUEUED, dueAt = T0),
            pending = listOf(action(oc = "a", venc = S0 - 1, type = ReminderActionType.POSPONER)),
        ))
        f.elapsed.advance(ReminderEngine.REMINDER_TONE_MS)
        f.clock.advance(ReminderEngine.REMINDER_TONE_MS)
        f.engine.tick()
        assertTrue(f.store.state.pendingActions.isEmpty())

        val inFlight = EngineFixture(state = stateOf(
            entry(oc = "a", tipo = ReminderType.RECORDATORIO, venc = S0 - 1, trigger = T0, phase = EntryPhase.QUEUED, dueAt = T0),
            pending = listOf(action(oc = "a", venc = S0 - 1, type = ReminderActionType.POSPONER)),
        ))
        inFlight.engine.takeRunnableActions()
        inFlight.elapsed.advance(ReminderEngine.REMINDER_TONE_MS)
        inFlight.clock.advance(ReminderEngine.REMINDER_TONE_MS)
        inFlight.engine.tick()
        assertEquals(1, inFlight.store.state.pendingActions.size)
    }

    @Test
    fun `stopping an absent sounding entry does not stop another occurrence sound or a silent state`() {
        val f = EngineFixture(state = stateOf(
            entry(oc = "a", venc = S0 - 1, trigger = T0, phase = EntryPhase.SOUNDING, started = T0),
            entry(oc = "b", venc = S0 - 1, trigger = T0, phase = EntryPhase.SOUNDING, started = T0),
        ))
        // sound is the last resumed entry (b); removing a from Core must not stop b
        f.engine.applyPoll(f.engine.beginPoll(), RemindersFetch.Ok(ReminderSnapshot(S0, listOf(
            testRemote("b", vencimiento = S0 - 1, estado = ReminderStatus.SONANDO),
        ))))
        f.engine.applyPoll(f.engine.beginPoll(), RemindersFetch.Ok(ReminderSnapshot(S0, listOf(
            testRemote("b", vencimiento = S0 - 1, estado = ReminderStatus.SONANDO),
        ))))
        assertEquals("b", f.engine.activeAlert()!!.key.ocurrencia)
        assertTrue(f.engine.visibleAlerts().any { it.key.ocurrencia == "b" })
        assertTrue(f.engine.visibleAlerts().none { it.key.ocurrencia == "a" })
    }

    @Test
    fun `persisting through a failing or refusing store still updates the in-memory state`() {
        for (throwIt in listOf(false, true)) {
            val store = failingStore(throwIt)
            val alarms = TestAlarms()
            val player = TestPlayer()
            val engine = ReminderEngine(
                store = store,
                clock = { T0 },
                elapsedClock = { 0L },
                alarms = alarms,
                player = player,
            )
            val r = testRemote(vencimiento = S0 - 1, estado = ReminderStatus.SONANDO)
            engine.applyPoll(engine.beginPoll(), RemindersFetch.Ok(ReminderSnapshot(S0, listOf(r))))
            assertEquals(1, engine.visibleAlerts().size)
            assertEquals(EntryPhase.SOUNDING, engine.stateSnapshot().entries.single().phase)
        }
    }

    @Test
    fun `sounded entries are kept until forty-eight hours and pruned afterwards`() {
        val store = TestStore()
        val clock = TestClock(TEST_BASE_NOW)
        val elapsed = TestElapsed()
        val first = EngineFixture(store = store, clock = clock, elapsed = elapsed)
        val r = testRemote("r", ReminderType.RECORDATORIO, "recado",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        first.apply(TEST_BASE_SERVER, r)
        assertEquals(1, first.player.played.size)

        clock.advance(47 * 60 * 60 * 1000L)
        val second = EngineFixture(store = store, clock = clock, elapsed = elapsed)
        val again = testRemote("r", ReminderType.RECORDATORIO, "recado",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        second.apply(TEST_BASE_SERVER + 47 * 3600, again)
        assertTrue(second.player.played.isEmpty())
        assertTrue(store.state.entries.any { it.phase == EntryPhase.DONE })

        clock.advance(60 * 60 * 1000L + 1)
        second.engine.tick()
        assertFalse(store.state.entries.any { it.phase == EntryPhase.DONE })
    }

    @Test
    fun `an expired recordatorio ends when it started sounding`() {
        val f = EngineFixture()
        f.applyList(S0, testRemote("a", ReminderType.RECORDATORIO, vencimiento = S0 - 1, estado = ReminderStatus.SONANDO))
        assertEquals(EntryPhase.SOUNDING, f.scheduledFor("a").phase)
        f.clock.advance(ReminderEngine.MAX_ALERT_MS)
        f.engine.tick()
        assertEquals(EntryPhase.DONE, f.scheduledFor("a").phase)
        assertEquals(T0, f.scheduledFor("a").endedAtMillis)
    }
}
