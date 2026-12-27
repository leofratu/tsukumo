package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderEngineRestartTest {
    @Test
    fun `rearm prunes finished entries older than two days`() {
        val old = entry(
            oc = "viejo",
            phase = EntryPhase.DONE,
            ended = T0 - 49L * 60 * 60 * 1000,
        )
        val initial = stateOf(old)
        val f = EngineFixture(state = initial)
        assertTrue(f.store.state.entries.none { it.ocurrencia == "viejo" })
        assertTrue(f.store.saves >= 1)
    }

    @Test
    fun `rearm of a sounding recordatorio matching the current sound keeps it`() {
        val f = EngineFixture()
        val r = testRemote("a", ReminderType.RECORDATORIO, vencimiento = S0 - 1, estado = ReminderStatus.SONANDO)
        f.applyList(S0, r)
        assertEquals(1, f.player.played.size)
        f.engine.rearm()
        assertEquals(1, f.player.played.size)
        assertEquals(EntryPhase.SOUNDING, f.scheduledFor("a").phase)
    }

    @Test
    fun `rearm of a quiet sounding alarm during conversation updates stored quiet`() {
        val initial = stateOf(
            entry(venc = S0 - 1, trigger = T0 - 1_000, phase = EntryPhase.SOUNDING, started = T0 - 1_000, quiet = false),
        )
        val f = EngineFixture(state = initial, conversation = { true })
        assertEquals(1, f.player.played.size)
        assertTrue(f.engine.activeAlert()!!.quiet)
        assertTrue(f.scheduledFor("a").quiet)
    }

    @Test
    fun `rearm of an alarm sounding for more than ten minutes marks it done`() {
        val initial = stateOf(
            entry(venc = S0 - 1, trigger = T0 - 700_000, phase = EntryPhase.SOUNDING, started = T0 - 700_000),
        )
        val f = EngineFixture(state = initial)
        assertTrue(f.player.played.isEmpty())
        assertEquals(EntryPhase.DONE, f.scheduledFor("a").phase)
    }

    @Test
    fun `rearm of a stale scheduled entry marks it done`() {
        val initial = stateOf(
            entry(venc = S0 - 5000, trigger = T0 - 4_000_000, phase = EntryPhase.SCHEDULED),
        )
        val f = EngineFixture(state = initial)
        assertEquals(EntryPhase.DONE, f.scheduledFor("a").phase)
        assertTrue(f.alarms.scheduled.isEmpty())
    }

    @Test
    fun `rearm of a stale queued entry marks it done and withdraws its posponer`() {
        val initial = stateOf(
            entry(venc = S0 - 5000, trigger = T0 - 4_000_000, phase = EntryPhase.QUEUED),
            pending = listOf(action(type = ReminderActionType.POSPONER)),
        )
        val f = EngineFixture(state = initial)
        assertEquals(EntryPhase.DONE, f.scheduledFor("a").phase)
        assertTrue(f.alarms.scheduled.isEmpty())
    }

    @Test
    fun `rearm of a scheduled entry after reboot keeps an absolute anchor`() {
        val initial = stateOf(entry(trigger = T0 + 60_000), savedElapsed = 1_000_000L)
        val f = EngineFixture(state = initial)
        assertEquals(T0 + 60_000, f.alarms.scheduled[f.scheduledFor("a").key])
        assertEquals(T0 + 60_000, f.scheduledFor("a").triggerAtMillis)
    }

    @Test
    fun `rearm of a deferred entry keeps its elapsed anchor and schedules a tick`() {
        val initial = stateOf(
            entry(tipo = ReminderType.RECORDATORIO, venc = S0 + 60, trigger = T0 + 60_000, phase = EntryPhase.DEFERRED, dueAt = T0),
        )
        val f = EngineFixture(state = initial, conversation = { true })
        assertEquals(EntryPhase.DEFERRED, f.scheduledFor("a").phase)
        assertEquals(60_000L, f.engine.nextTickDelayMs())
    }

    @Test
    fun `rearm notifies when a silent rearm left visible alerts pending`() {
        val initial = stateOf(
            entry(venc = S0 - 1, trigger = T0 - 1_000, phase = EntryPhase.SOUNDING, started = T0 - 1_000),
        )
        var notifications = 0
        val store = TestStore(initial)
        val alarms = TestAlarms()
        val player = TestPlayer()
        val engine = ReminderEngine(
            store = store,
            clock = { T0 },
            elapsedClock = { 0L },
            alarms = alarms,
            player = player,
            onAlertsChanged = { notifications++ },
        )
        assertEquals(0, notifications)
        engine.rearm()
        assertEquals(1, notifications)
    }

    @Test
    fun `restart while an alarm sounds resumes it within ten minutes but a reminder does not repeat`() {
        val store = TestStore()
        val clock = TestClock(TEST_BASE_NOW)
        val elapsed = TestElapsed()
        val first = EngineFixture(store = store, clock = clock, elapsed = elapsed)
        val alarm = testRemote("a", ReminderType.ALARMA, "despertar",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        first.apply(TEST_BASE_SERVER, alarm)
        assertEquals(1, first.player.played.size)
        assertEquals(EntryPhase.SOUNDING, store.state.entries.single().phase)
        assertFalse(store.state.entries.single().phase == EntryPhase.DONE)

        clock.advance(5_000)
        val second = EngineFixture(store = store, clock = clock, elapsed = elapsed)
        assertEquals(listOf(alarm.key), second.player.played.map { it.key })
        assertEquals(alarm.key, second.engine.activeAlert()!!.key)
        assertEquals(TEST_BASE_NOW, second.player.played.single().startedAtMillis)

        second.engine.userAction(alarm.key, ReminderActionType.VISTO)
        clock.advance(5_000)
        val third = EngineFixture(store = store, clock = clock, elapsed = elapsed)
        assertTrue(third.player.played.isEmpty())
        assertNull(third.engine.activeAlert())

        val reminderStore = TestStore()
        val reminderClock = TestClock(TEST_BASE_NOW)
        val reminderElapsed = TestElapsed()
        val reminderFirst = EngineFixture(store = reminderStore, clock = reminderClock, elapsed = reminderElapsed)
        val reminder = testRemote("r", ReminderType.RECORDATORIO, "recado",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        reminderFirst.apply(TEST_BASE_SERVER, reminder)
        assertEquals(1, reminderFirst.player.played.size)

        reminderClock.advance(5_000)
        val reminderSecond = EngineFixture(store = reminderStore, clock = reminderClock, elapsed = reminderElapsed)
        assertTrue(reminderSecond.player.played.isEmpty())
        val again = testRemote("r", ReminderType.RECORDATORIO, "recado",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        reminderSecond.apply(TEST_BASE_SERVER + 5, again)
        assertTrue(reminderSecond.player.played.isEmpty())
    }

    @Test
    fun `restart more than ten minutes after an alarm started marks it done without sounding`() {
        val store = TestStore()
        val clock = TestClock(TEST_BASE_NOW)
        val elapsed = TestElapsed()
        val first = EngineFixture(store = store, clock = clock, elapsed = elapsed)
        val alarm = testRemote("a", ReminderType.ALARMA, "despertar",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        first.apply(TEST_BASE_SERVER, alarm)
        assertEquals(1, first.player.played.size)

        clock.advance(ReminderEngine.MAX_ALERT_MS + 1)
        val second = EngineFixture(store = store, clock = clock, elapsed = elapsed)
        assertTrue(second.player.played.isEmpty())
        assertEquals(EntryPhase.DONE, store.state.entries.single().phase)
    }

    @Test
    fun `queued alarms survive a process restart and sound after the current one`() {
        val store = TestStore()
        val clock = TestClock(TEST_BASE_NOW)
        val elapsed = TestElapsed()
        val first = EngineFixture(store = store, clock = clock, elapsed = elapsed)
        val a = testRemote("a", ReminderType.ALARMA, "uno",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        val b = testRemote("b", ReminderType.ALARMA, "dos",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        first.apply(TEST_BASE_SERVER, a, b)
        assertEquals(listOf(a.key), first.player.played.map { it.key })
        assertTrue(store.state.entries.any { it.ocurrencia == "b" && it.phase == EntryPhase.QUEUED })

        clock.advance(5_000)
        val second = EngineFixture(store = store, clock = clock, elapsed = elapsed)
        assertEquals(listOf(a.key), second.player.played.map { it.key })
        assertTrue(second.store.state.entries.any { it.ocurrencia == "b" && it.phase == EntryPhase.QUEUED })

        clock.advance(ReminderEngine.MAX_ALERT_MS - 5_000 + 1)
        second.engine.tick()
        assertEquals(listOf(a.key, b.key), second.player.played.map { it.key })
    }

    @Test
    fun `a deferred reminder survives a process restart and sounds when the conversation is gone`() {
        val store = TestStore()
        val clock = TestClock(TEST_BASE_NOW)
        val elapsed = TestElapsed()
        val first = EngineFixture(store = store, clock = clock, elapsed = elapsed, conversation = { true })
        val r = testRemote("r", ReminderType.RECORDATORIO, "recado",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        first.apply(TEST_BASE_SERVER, r)
        assertTrue(first.player.played.isEmpty())
        assertEquals(EntryPhase.DEFERRED, store.state.entries.single().phase)

        clock.advance(5_000)
        val second = EngineFixture(store = store, clock = clock, elapsed = elapsed, conversation = { false })
        assertEquals(listOf(r.key), second.player.played.map { it.key })
    }

    @Test
    fun `a restored sounding alarm publishes its alert after the runtime assigns the engine`() {
        val key = ReminderKey("a", TEST_BASE_SERVER - 1)
        val state = ReminderState(
            entries = listOf(
                ReminderEntry(
                    ocurrencia = "a",
                    tipo = ReminderType.ALARMA,
                    texto = "despertar",
                    vencimiento = key.vencimiento,
                    triggerAtMillis = TEST_BASE_NOW - 1_000,
                    phase = EntryPhase.SOUNDING,
                    dueAtMillis = TEST_BASE_NOW - 1_000,
                    startedAtMillis = TEST_BASE_NOW - 1_000,
                ),
            ),
        )
        val f = EngineFixture(state = state, store = TestStore(state))
        assertEquals(listOf(key), f.engine.visibleAlerts().map { it.key })
        // El runtime asigna la referencia del motor y recién ahí publica.
        f.engine.rearm()
        assertTrue("avisos publicados=${f.alertsCallbacks}", f.alertsCallbacks >= 1)
    }

    @Test
    fun `a restored queued alarm publishes its alert after the runtime assigns the engine`() {
        val key = ReminderKey("b", TEST_BASE_SERVER - 1)
        val state = ReminderState(
            entries = listOf(
                ReminderEntry(
                    ocurrencia = "b",
                    tipo = ReminderType.ALARMA,
                    texto = "en cola",
                    vencimiento = key.vencimiento,
                    triggerAtMillis = TEST_BASE_NOW - 1_000,
                    phase = EntryPhase.QUEUED,
                    dueAtMillis = TEST_BASE_NOW - 1_000,
                ),
            ),
        )
        val f = EngineFixture(state = state, store = TestStore(state))
        f.engine.rearm()
        assertEquals(listOf(key), f.player.played.map { it.key })
        assertTrue("avisos publicados=${f.alertsCallbacks}", f.alertsCallbacks >= 1)
    }

    @Test
    fun `rearm keeps a reminder started during silent rearm sounding`() {
        val key = ReminderKey("r", TEST_BASE_SERVER)
        val state = ReminderState(
            entries = listOf(
                ReminderEntry(
                    ocurrencia = "r",
                    tipo = ReminderType.RECORDATORIO,
                    texto = "recado",
                    vencimiento = key.vencimiento,
                    triggerAtMillis = TEST_BASE_NOW,
                    phase = EntryPhase.DEFERRED,
                    dueAtMillis = TEST_BASE_NOW,
                ),
            ),
        )
        val f = EngineFixture(state = state)
        assertEquals(1, f.player.played.size)
        f.engine.rearm()

        assertEquals(EntryPhase.SOUNDING, f.store.state.entries.single().phase)
        assertEquals(key, f.engine.activeAlert()?.key)
        assertTrue(f.engine.visibleAlerts().any { it.key == key })
    }
}
