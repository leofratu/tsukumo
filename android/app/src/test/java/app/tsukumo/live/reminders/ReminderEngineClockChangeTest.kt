package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderEngineClockChangeTest {
    private val S = TEST_BASE_SERVER

    @Test
    fun `wall clock jump reanchors an absolute reboot anchor and shifts started and ended times`() {
        val initial = stateOf(
            entry(trigger = T0 + 60_000, started = 123L, ended = 456L),
            savedElapsed = 1_000_000L,
        )
        val f = EngineFixture(state = initial)
        f.clock.jump(5_000)
        f.engine.stateSnapshot()
        val e = f.scheduledFor("a")
        assertEquals(T0 + 60_000, e.triggerAtMillis)
        assertEquals(5_123L, e.startedAtMillis)
        assertEquals(5_456L, e.endedAtMillis)
        assertEquals(T0 + 60_000, f.alarms.scheduled[e.key])
    }

    @Test
    fun `wall clock jump backward keeps the shorter elapsed anchor when it is sooner`() {
        val initial = stateOf(entry(trigger = T0 + 60_000), savedElapsed = 1_000_000L)
        val f = EngineFixture(state = initial)
        f.clock.jump(-10_000)
        f.engine.stateSnapshot()
        val e = f.scheduledFor("a")
        assertEquals(T0 + 50_000, e.triggerAtMillis)
        assertEquals(T0 + 50_000, f.alarms.scheduled[e.key])
    }

    @Test
    fun `wall clock jump past both anchors clamps the remaining time to zero`() {
        val initial = stateOf(
            entry(venc = S0 + 1, trigger = T0 + 1_000),
            savedElapsed = 1_000_000L,
        )
        val f = EngineFixture(state = initial)
        f.elapsed.advance(3_000)
        f.clock.jump(5_000)
        f.engine.stateSnapshot()
        val e = f.scheduledFor("a")
        assertEquals(T0 + 5_000, e.triggerAtMillis)
        assertTrue(e.triggerAtMillis <= f.clock.now)
    }

    @Test
    fun `wall clock jump with elapsed already past the anchor keeps the absolute remaining time`() {
        val initial = stateOf(
            entry(trigger = T0 + 10_000),
            savedElapsed = 1_000_000L,
        )
        val f = EngineFixture(state = initial)
        f.elapsed.advance(15_000)
        f.engine.stateSnapshot()
        val e = f.scheduledFor("a")
        assertEquals(T0 + 10_000, e.triggerAtMillis)
    }

    @Test
    fun `a clock jump with pending actions and no entries still persists the offset`() {
        val initial = stateOf(pending = listOf(action()), offset = 0L)
        val f = EngineFixture(state = initial)
        f.clock.jump(5_000)
        f.engine.stateSnapshot()
        assertEquals(-5_000L, f.store.state.serverOffsetMs)
        assertEquals(T0 + 5_000, f.store.state.pendingActions.single().queuedAtMillis)
    }

    @Test
    fun `a small clock drift under tolerance does not adjust offsets or reanchor the scheduled trigger`() {
        val initial = stateOf(entry(trigger = T0 + 60_000))
        val f = EngineFixture(state = initial)
        f.clock.jump(1_000)
        val saves = f.store.saves
        val snapshot = f.engine.stateSnapshot()
        assertEquals(0L, snapshot.serverOffsetMs)
        assertEquals(T0 + 60_000, snapshot.entries.single().triggerAtMillis)
        assertEquals(saves, f.store.saves)
    }

    @Test
    fun `reanchor keeps an absolute scheduled trigger and reschedules it`() {
        val initial = stateOf(entry(trigger = T0 + 60_000), savedElapsed = 1_000_000L)
        val f = EngineFixture(state = initial)
        f.engine.reanchorAfterClockChange()
        assertEquals(T0 + 60_000, f.scheduledFor("a").triggerAtMillis)
        assertEquals(T0 + 60_000, f.alarms.scheduled[f.scheduledFor("a").key])
    }

    @Test
    fun `reanchor of a sounding alert with a small drift updates sound and visible times`() {
        val initial = stateOf(
            entry(
                venc = S0 - 1,
                trigger = T0 - 1_000,
                phase = EntryPhase.SOUNDING,
                started = T0 - 2_000,
            ),
        )
        val f = EngineFixture(state = initial)
        assertEquals(listOf("a"), f.player.played.map { it.key.ocurrencia })
        f.clock.advance(500)
        f.elapsed.advance(1_000)
        f.engine.reanchorAfterClockChange()
        assertEquals(T0 - 3_000, f.engine.activeAlert()!!.startedAtMillis)
        assertEquals(T0 - 3_000, f.engine.visibleAlerts().single().startedAtMillis)
        assertEquals(T0 - 2_000, f.scheduledFor("a").triggerAtMillis)
        assertEquals(1, f.player.played.size)
    }

    @Test
    fun `reanchor of a sounding alert whose sound belongs to another entry follows trigger changes`() {
        val initial = stateOf(
            entry(oc = "a", venc = S0 - 1, trigger = T0 - 1_000, phase = EntryPhase.SOUNDING, started = T0 - 2_000),
            entry(oc = "b", venc = S0 - 1, trigger = T0 - 1_000, phase = EntryPhase.SOUNDING, started = T0 - 2_000),
        )
        val f = EngineFixture(state = initial)
        f.clock.advance(500)
        f.elapsed.advance(1_000)
        f.engine.reanchorAfterClockChange()
        assertEquals(T0 - 2_000, f.scheduledFor("a").triggerAtMillis)
        f.engine.reanchorAfterClockChange()
        assertEquals(T0 - 2_000, f.scheduledFor("a").triggerAtMillis)
        assertEquals(T0 - 2_000, f.scheduledFor("b").triggerAtMillis)
    }

    @Test
    fun `reanchor of a deferred entry moves its trigger with the elapsed anchor`() {
        val initial = stateOf(
            entry(
                oc = "a",
                tipo = ReminderType.RECORDATORIO,
                venc = S0 + 60,
                trigger = T0 + 100,
                phase = EntryPhase.DEFERRED,
                dueAt = T0 + 100,
            ),
        )
        val f = EngineFixture(state = initial, conversation = { true })
        f.clock.advance(50)
        f.elapsed.advance(50)
        f.engine.reanchorAfterClockChange()
        assertEquals(EntryPhase.DEFERRED, f.scheduledFor("a").phase)
        assertEquals(T0 + 50, f.scheduledFor("a").triggerAtMillis)
    }

    @Test
    fun `time change reanchors scheduled alarms with elapsed time forward and backward`() {
        for (jump in listOf(300_000L, -300_000L)) {
            val f = EngineFixture()
            val r = testRemote("r", ReminderType.ALARMA, "despertar", vencimiento = TEST_BASE_SERVER + 600)
            f.apply(TEST_BASE_SERVER, r)
            assertEquals(TEST_BASE_NOW + 600_000, f.alarms.scheduled[r.key])

            f.clock.jump(jump)
            f.engine.reanchorAfterClockChange()
            assertEquals("jump=$jump", TEST_BASE_NOW + 600_000 + jump, f.alarms.scheduled[r.key])
        }
    }

    @Test
    fun `after a reboot with a bad clock the time correction reanchors from the absolute due`() {
        val savedTrigger = TEST_BASE_NOW + 600_000
        val key = ReminderKey("r", savedTrigger / 1000)
        val state = ReminderState(
            entries = listOf(
                ReminderEntry("r", ReminderType.ALARMA, "despertar", key.vencimiento, savedTrigger, EntryPhase.SCHEDULED),
            ),
        )
        val badClock = TestClock(TEST_BASE_NOW - 3_600_000)
        val elapsed = TestElapsed(0)
        val f = EngineFixture(state = state, clock = badClock, elapsed = elapsed)
        assertEquals(savedTrigger, f.alarms.scheduled[key])

        elapsed.advance(10_000)
        badClock.now = TEST_BASE_NOW + 10_000
        f.engine.reanchorAfterClockChange()
        assertEquals(savedTrigger, f.alarms.scheduled[key])
    }

    @Test
    fun `a queued alarm survives a backward clock jump when Core stops listing it`() {
        val f = EngineFixture()
        val a = testRemote("a", ReminderType.ALARMA, "uno", vencimiento = TEST_BASE_SERVER + 60)
        val b = testRemote("b", ReminderType.ALARMA, "dos", vencimiento = TEST_BASE_SERVER + 60)
        f.apply(TEST_BASE_SERVER, a, b)
        f.clock.advance(60_000)
        f.engine.onLocalAlarm(a.key)
        f.engine.onLocalAlarm(b.key)
        assertEquals(listOf(a.key), f.player.played.map { it.key })
        f.clock.jump(-60L * 60_000)
        f.clock.advance(600_000)
        f.engine.tick()
        f.clock.advance(50_000)
        f.engine.tick()
        // Han pasado 650 s reales: el turno de b sigue vigente aunque la pared
        // esté una hora atrás y Core ya no lo liste.
        assertEquals(listOf(a.key, b.key), f.player.played.map { it.key })
        assertEquals(b.key, f.engine.activeAlert()?.key)
        f.apply(TEST_BASE_SERVER + 710)
        assertEquals(b.key, f.engine.activeAlert()?.key)
    }

    @Test
    fun `a queued alarm survives a clock jump and process restart without losing its due`() {
        val store = TestStore()
        val clock = TestClock(TEST_BASE_NOW)
        val elapsed = TestElapsed(0)
        val first = EngineFixture(store = store, clock = clock, elapsed = elapsed)
        val a = testRemote("a", ReminderType.ALARMA, "uno", vencimiento = TEST_BASE_SERVER + 60)
        val b = testRemote("b", ReminderType.ALARMA, "dos", vencimiento = TEST_BASE_SERVER + 60)
        first.apply(TEST_BASE_SERVER, a, b)
        clock.advance(60_000)
        first.engine.onLocalAlarm(a.key)
        first.engine.onLocalAlarm(b.key)
        assertEquals(listOf(a.key), first.player.played.map { it.key })
        // b queda en cola; salta la pared y el proceso muere.
        clock.jump(-60L * 60_000)
        first.engine.reanchorAfterClockChange()
        val second = EngineFixture(store = store, clock = clock, elapsed = elapsed)
        assertEquals(listOf(a.key), second.player.played.map { it.key })
        // En tiempo real vence el turno de a y suena b, aunque Core ya no lo liste.
        clock.advance(600_000)
        second.engine.tick()
        second.apply(TEST_BASE_SERVER + 660)
        assertEquals(listOf(a.key, b.key), second.player.played.map { it.key })
        second.clock.advance(600_000)
        second.engine.tick()
        assertNull(second.engine.activeAlert())
    }

    @Test
    fun `a forward clock jump before the alarm broadcast neither advances nor discards it`() {
        for (jump in listOf(30L * 60_000, 120L * 60_000)) {
            val f = EngineFixture()
            val r = testRemote("r", ReminderType.ALARMA, "despertar", vencimiento = TEST_BASE_SERVER + 60)
            f.apply(TEST_BASE_SERVER, r)
            f.clock.jump(jump)
            f.engine.onLocalAlarm(r.key)
            assertTrue("jump=$jump played=${f.player.played}", f.player.played.isEmpty())
            assertTrue(f.store.state.entries.none { it.phase == EntryPhase.DONE })
            assertEquals(
                "jump=$jump",
                TEST_BASE_NOW + jump + 60_000,
                f.alarms.scheduled[r.key],
            )
            f.clock.advance(60_000)
            f.elapsed.advance(60_000)
            f.engine.onLocalAlarm(r.key)
            assertEquals("jump=$jump", listOf(r.key), f.player.played.map { it.key })
        }
    }

    @Test
    fun `a backward clock jump before the alarm broadcast keeps the remaining elapsed time`() {
        val f = EngineFixture()
        val r = testRemote("r", ReminderType.ALARMA, "despertar", vencimiento = TEST_BASE_SERVER + 60)
        f.apply(TEST_BASE_SERVER, r)
        f.clock.jump(-30L * 60_000)
        f.engine.onLocalAlarm(r.key)
        assertTrue(f.player.played.isEmpty())
        assertEquals(TEST_BASE_NOW - 29L * 60_000, f.alarms.scheduled[r.key])
        f.clock.advance(60_000)
        f.engine.onLocalAlarm(r.key)
        assertEquals(listOf(r.key), f.player.played.map { it.key })
    }

    @Test
    fun `a reminder sounding through a backward clock jump ends on elapsed and frees the turn`() {
        val f = EngineFixture()
        val r1 = testRemote(
            "r1",
            ReminderType.RECORDATORIO,
            "uno",
            vencimiento = TEST_BASE_SERVER - 1,
            estado = ReminderStatus.SONANDO,
        )
        val r2 = testRemote(
            "r2",
            ReminderType.RECORDATORIO,
            "dos",
            vencimiento = TEST_BASE_SERVER - 1,
            estado = ReminderStatus.SONANDO,
        )
        f.apply(TEST_BASE_SERVER, r1, r2)
        assertEquals(listOf(r1.key), f.player.played.map { it.key })
        f.clock.jump(-60L * 60_000)
        f.elapsed.advance(ReminderEngine.REMINDER_TONE_MS)
        f.engine.tick()
        assertEquals(listOf(r1.key, r2.key), f.player.played.map { it.key })
    }

    @Test
    fun `an alarm sounding through a backward clock jump ends on elapsed`() {
        val f = EngineFixture()
        val a = testRemote(
            "a",
            ReminderType.ALARMA,
            "despertar",
            vencimiento = TEST_BASE_SERVER - 1,
            estado = ReminderStatus.SONANDO,
        )
        f.apply(TEST_BASE_SERVER, a)
        f.clock.jump(-60L * 60_000)
        f.elapsed.advance(ReminderEngine.MAX_ALERT_MS)
        f.engine.tick()
        assertNull(f.engine.activeAlert())
        assertEquals(EntryPhase.DONE, f.store.state.entries.single().phase)
    }

    @Test
    fun `the server clock offset survives a restart when adopting a posponer response`() {
        val store = TestStore()
        val clock = TestClock(TEST_BASE_NOW)
        val elapsed = TestElapsed()
        val first = EngineFixture(store = store, clock = clock, elapsed = elapsed)
        val offsetSec = 300L
        val r = testRemote(
            "r",
            ReminderType.ALARMA,
            "despertar",
            vencimiento = TEST_BASE_SERVER + offsetSec - 1,
            estado = ReminderStatus.SONANDO,
        )
        first.apply(TEST_BASE_SERVER + offsetSec, r)
        first.engine.userAction(r.key, ReminderActionType.POSPONER, 10)
        val local = first.store.state.entries.single()
        assertEquals(EntryPhase.SCHEDULED, local.phase)

        val second = EngineFixture(store = store, clock = clock, elapsed = elapsed)
        val action = second.engine.takeRunnableActions().single()
        val coreV = TEST_BASE_SERVER + offsetSec + 600
        second.engine.onActionOutcome(action, ReminderActionOutcome.Done(coreV))
        val adopted = second.store.state.entries.single()
        assertEquals(coreV, adopted.vencimiento)
        assertEquals(TEST_BASE_NOW + 600_000, adopted.triggerAtMillis)
        assertEquals(TEST_BASE_NOW + 600_000, second.alarms.scheduled[ReminderKey("r", coreV)])
    }

    @Test
    fun `an alarm after reboot survives a wall clock change in either direction`() {
        for (jump in listOf(20L * 60_000, -20L * 60_000)) {
            val saved = TEST_BASE_NOW + 60_000
            val key = ReminderKey("r", saved / 1000)
            val state = ReminderState(
                entries = listOf(
                    ReminderEntry(
                        key.ocurrencia,
                        ReminderType.ALARMA,
                        "despertar",
                        key.vencimiento,
                        saved,
                        EntryPhase.SCHEDULED,
                    ),
                ),
            )
            val clock = TestClock(TEST_BASE_NOW)
            val elapsed = TestElapsed(0)
            val f = EngineFixture(state = state, clock = clock, elapsed = elapsed)
            assertEquals("jump=$jump", saved, f.alarms.scheduled[key])

            clock.advance(10_000)
            clock.jump(jump)
            f.engine.reanchorAfterClockChange()
            val expected = TEST_BASE_NOW + 10_000 + jump + 50_000
            assertEquals("jump=$jump", expected, f.alarms.scheduled[key])

            clock.advance(50_000)
            f.engine.onLocalAlarm(key)
            assertEquals("jump=$jump", listOf(key), f.player.played.map { it.key })
        }
    }

    @Test
    fun `a pending posponer is reanchored by a backward wall clock jump`() {
        val f = EngineFixture()
        val r = testRemote(
            "r",
            ReminderType.ALARMA,
            "despertar",
            vencimiento = TEST_BASE_SERVER + 120,
            estado = ReminderStatus.PENDIENTE,
        )
        f.apply(TEST_BASE_SERVER, r)
        f.engine.userAction(r.key, ReminderActionType.POSPONER, 4)
        val local = f.store.state.entries.single()

        f.clock.jump(-7_200_000)
        f.engine.reanchorAfterClockChange()
        val action = f.engine.takeRunnableActions().single()
        assertEquals(ReminderActionType.POSPONER, action.type)
        assertEquals(
            f.clock.now + 240_000,
            f.alarms.scheduled[ReminderKey(r.ocurrencia, local.vencimiento)],
        )
    }

    @Test
    fun `a clock jump does not make a posponer response sound immediately`() {
        val f = EngineFixture()
        val r = testRemote(
            "r",
            ReminderType.ALARMA,
            "despertar",
            vencimiento = TEST_BASE_SERVER - 1,
            estado = ReminderStatus.SONANDO,
        )
        f.apply(TEST_BASE_SERVER, r)
        f.engine.userAction(r.key, ReminderActionType.POSPONER, 5)
        assertEquals(1, f.player.played.size)

        f.clock.jump(20L * 60_000)
        f.engine.reanchorAfterClockChange()
        val action = f.engine.takeRunnableActions().single()
        val coreV = TEST_BASE_SERVER + 300
        f.engine.onActionOutcome(action, ReminderActionOutcome.Done(coreV))

        assertEquals(1, f.player.played.size)
        val adopted = f.store.state.entries.single()
        assertEquals(EntryPhase.SCHEDULED, adopted.phase)
        assertEquals(coreV, adopted.vencimiento)
        assertTrue(f.alarms.scheduled.containsKey(ReminderKey(r.ocurrencia, coreV)))
    }

    @Test
    fun `a one millisecond difference between clocks does not bump revision save or reschedule`() {
        val key = ReminderKey("r", (baseNow + 60_000) / 1000)
        val state = ReminderState(
            entries = listOf(
                ReminderEntry(
                    ocurrencia = "r",
                    tipo = ReminderType.ALARMA,
                    texto = "despertar",
                    vencimiento = key.vencimiento,
                    triggerAtMillis = baseNow + 60_000,
                    phase = EntryPhase.SCHEDULED,
                ),
            ),
        )
        val f = fixture(state)
        assertEquals(baseNow + 60_000, f.alarms.scheduled[key])
        val saves = f.store.saves
        val token = f.engine.beginPoll()

        f.clock.advance(1_000)
        f.elapsed.now -= 1
        f.engine.tick()
        assertEquals(saves, f.store.saves)
        assertEquals(baseNow + 60_000, f.alarms.scheduled[key])
        val result = f.engine.applyPoll(
            token,
            RemindersFetch.Ok(
                ReminderSnapshot(
                    baseServer + 1,
                    listOf(testRemote("r", vencimiento = key.vencimiento)),
                ),
            ),
        )
        assertEquals(PollApplyResult.APPLIED, result)
    }

    @Test
    fun `a small clock difference does not clear the absolute anchor after reboot`() {
        val key = ReminderKey("r", (baseNow + 60_000) / 1000)
        val state = ReminderState(
            entries = listOf(
                ReminderEntry(
                    ocurrencia = "r",
                    tipo = ReminderType.ALARMA,
                    texto = "despertar",
                    vencimiento = key.vencimiento,
                    triggerAtMillis = baseNow + 60_000,
                    phase = EntryPhase.SCHEDULED,
                ),
            ),
        )
        val clock = TestClock(baseNow - 3_600_000)
        val elapsed = TestElapsed(0)
        val f = fixture(state, clock, elapsed)
        assertEquals(baseNow + 60_000, f.alarms.scheduled[key])

        clock.now += 1_000
        elapsed.now += 999
        f.engine.tick()

        // La corrección de hora reancla desde el absoluto guardado: el ancla
        // no se borró con la diferencia de 1 ms.
        clock.now = baseNow + 10_000
        f.engine.tick()
        assertEquals(baseNow + 60_000, f.alarms.scheduled[key])
    }

    @Test
    fun `a clock only adjustment does not discard a poll in flight`() {
        val f = fixture()
        val r = alarm("r", vencimiento = baseServer + 600, estado = ReminderStatus.PENDIENTE)
        f.apply(baseServer, r)
        val token = f.engine.beginPoll()
        f.clock.jump(300_000)
        f.engine.reanchorAfterClockChange()
        val result = f.engine.applyPoll(
            token,
            RemindersFetch.Ok(ReminderSnapshot(baseServer + 300, listOf(r))),
        )
        assertEquals(PollApplyResult.APPLIED, result)
    }

    @Test
    fun `alarm schedule after wall clock jump is updated`() {
        val f = fixture()
        val r = alarm("r", vencimiento = baseServer + 600, estado = ReminderStatus.PENDIENTE)
        f.apply(baseServer, r)
        val oldTrigger = f.alarms.scheduled.getValue(r.key)
        f.clock.jump(300_000)
        f.engine.tick()
        assertEquals(oldTrigger + 300_000, f.alarms.scheduled[r.key])
    }

    @Test
    fun `sounding alert start time is adjusted after wall clock jump`() {
        val f = fixture()
        val r = alarm("r", vencimiento = baseServer - 1, estado = ReminderStatus.SONANDO)
        f.apply(baseServer, r)
        assertEquals(baseNow, f.engine.activeAlert()?.startedAtMillis)
        f.clock.jump(300_000)
        f.engine.tick()
        assertEquals(baseNow + 300_000, f.engine.activeAlert()?.startedAtMillis)
        assertEquals(baseNow + 300_000, f.store.state.entries.single().startedAtMillis)
    }

    @Test
    fun `a thirty second clock adjustment is not ignored`() {
        val key = ReminderKey("r", S + 60)
        val state = ReminderState(
            entries = listOf(
                ReminderEntry(
                    ocurrencia = "r",
                    tipo = ReminderType.ALARMA,
                    texto = "despertar",
                    vencimiento = key.vencimiento,
                    triggerAtMillis = TEST_BASE_NOW + 60_000,
                    phase = EntryPhase.SCHEDULED,
                ),
            ),
            savedElapsedRealtimeMs = 0L,
        )
        val f = EngineFixture(state = state)
        f.clock.jump(30_000)
        f.engine.tick()
        assertEquals(-30_000L, f.store.state.serverOffsetMs)
        assertEquals(TEST_BASE_NOW + 90_000, f.alarms.scheduled[key])
    }

    @Test
    fun `a pending alarm at its due time is held if only the wall clock moved`() {
        val f = EngineFixture()
        val r = testRemote(
            ocurrencia = "prueba-receptor",
            tipo = ReminderType.ALARMA,
            texto = "receptor",
            vencimiento = TEST_BASE_SERVER + 60,
            estado = ReminderStatus.PENDIENTE,
        )
        f.apply(TEST_BASE_SERVER, r)
        f.clock.jump(60_000)
        f.engine.onLocalAlarm(r.key)
        assertTrue("sonó con solo saltar el reloj de pared", f.player.played.isEmpty())
        assertEquals(
            TEST_BASE_NOW + 120_000,
            f.alarms.scheduled[r.key],
        )
        f.clock.advance(60_000)
        f.elapsed.advance(60_000)
        f.engine.onLocalAlarm(r.key)
        assertEquals(listOf(r.key), f.player.played.map { it.key })
        assertTrue(f.engine.visibleAlerts().any { it.key == r.key })
    }
}
