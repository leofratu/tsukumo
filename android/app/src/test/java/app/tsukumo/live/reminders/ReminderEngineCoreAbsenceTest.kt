package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderEngineCoreAbsenceTest {
    private val S = TEST_BASE_SERVER

    @Test
    fun `a queued reminder cancelled in Core within two minutes is dropped before it can sound`() {
        val f = EngineFixture()
        val alarm = testRemote("alarma", ReminderType.ALARMA, "despertar",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        f.apply(TEST_BASE_SERVER, alarm)
        val reminder = testRemote("recado", ReminderType.RECORDATORIO, "agua",
            vencimiento = TEST_BASE_SERVER + 60)
        f.apply(TEST_BASE_SERVER, alarm, reminder)
        f.clock.advance(60_000)
        f.engine.onLocalAlarm(reminder.key)

        f.clock.advance(40_000)
        f.apply(TEST_BASE_SERVER + 100, alarm)
        f.clock.advance((10 * 60_000L) - 100_000L)
        f.engine.tick()
        assertEquals(listOf(alarm.key), f.player.played.map { it.key })
    }

    @Test
    fun `absence of a future reminder unprograms it without marking it done and it sounds when it returns`() {
        val f = EngineFixture()
        val r = testRemote("r", ReminderType.ALARMA, "despertar", vencimiento = TEST_BASE_SERVER + 60)
        f.apply(TEST_BASE_SERVER, r)
        assertEquals(TEST_BASE_NOW + 60_000, f.alarms.scheduled[r.key])

        f.clock.advance(1_000)
        f.apply(TEST_BASE_SERVER + 1)
        assertNull(f.alarms.scheduled[r.key])
        assertTrue(f.store.state.entries.none { it.phase == EntryPhase.DONE })

        f.clock.advance(1_000)
        f.apply(TEST_BASE_SERVER + 2, r)
        assertEquals(TEST_BASE_NOW + 60_000, f.alarms.scheduled[r.key])
        f.clock.advance(60_000)
        f.engine.onLocalAlarm(r.key)
        assertEquals(listOf(r.key), f.player.played.map { it.key })
    }

    @Test
    fun `a queued alarm cancelled in Core after two minutes does not sound`() {
        val f = EngineFixture()
        val a = testRemote("a", ReminderType.ALARMA, "uno",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        val b = testRemote("b", ReminderType.TEMPORIZADOR, "dos",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        f.apply(TEST_BASE_SERVER, a, b)
        assertEquals(listOf(a.key), f.player.played.map { it.key })

        f.clock.advance(180_000)
        f.apply(TEST_BASE_SERVER + 180, a)
        f.clock.advance((10 * 60_000L) - 180_000L + 1)
        f.engine.tick()
        assertEquals(listOf(a.key), f.player.played.map { it.key })
    }

    @Test
    fun `a second alarm at the same time is not cut when Core stops listing it after ten minutes`() {
        val f = EngineFixture()
        val a = testRemote("a", ReminderType.ALARMA, "uno", vencimiento = TEST_BASE_SERVER + 60)
        val b = testRemote("b", ReminderType.ALARMA, "dos", vencimiento = TEST_BASE_SERVER + 60)
        f.apply(TEST_BASE_SERVER, a, b)
        f.clock.advance(60_000)
        f.engine.onLocalAlarm(a.key)
        f.engine.onLocalAlarm(b.key)
        assertEquals(listOf(a.key), f.player.played.map { it.key })

        f.clock.advance(ReminderEngine.MAX_ALERT_MS)
        f.engine.tick()
        assertEquals(listOf(a.key, b.key), f.player.played.map { it.key })
        assertEquals(b.key, f.engine.activeAlert()!!.key)

        f.clock.advance(20_000)
        f.apply(TEST_BASE_SERVER + 680)
        assertEquals("la segunda alarma se cortó al desaparecer de Core", b.key, f.engine.activeAlert()?.key)

        f.clock.advance(580_000)
        f.engine.tick()
        assertNull(f.engine.activeAlert())
        assertEquals(EntryPhase.DONE, f.store.state.entries.first { it.ocurrencia == "b" }.phase)
    }

    @Test
    fun `a sounding alarm still stops when Core drops it before ten minutes`() {
        val f = EngineFixture()
        val a = testRemote("a", ReminderType.ALARMA, "uno", vencimiento = TEST_BASE_SERVER + 60)
        f.apply(TEST_BASE_SERVER, a)
        f.clock.advance(60_000)
        f.engine.onLocalAlarm(a.key)
        assertEquals(1, f.player.played.size)
        f.clock.advance(20_000)
        f.apply(TEST_BASE_SERVER + 80)
        assertNull(f.engine.activeAlert())
        assertEquals(EntryPhase.DONE, f.store.state.entries.single().phase)
    }

    @Test
    fun `a queued reminder dropped by Core at the two minute boundary still sounds after a long alarm`() {
        val clock = TestClock(TEST_BASE_NOW + 500)
        val elapsed = TestElapsed(0)
        val f = EngineFixture(clock = clock, elapsed = elapsed)
        val a = testRemote("a", ReminderType.ALARMA, "alarma", vencimiento = TEST_BASE_SERVER + 60)
        val r = testRemote("r", ReminderType.RECORDATORIO, "recado", vencimiento = TEST_BASE_SERVER + 60)
        f.apply(TEST_BASE_SERVER, a, r)
        clock.advance(59_500)
        f.engine.onLocalAlarm(a.key)
        f.engine.onLocalAlarm(r.key)
        assertEquals(listOf(a.key), f.player.played.map { it.key })
        clock.advance(120_000)
        // Core dejó de listar el recordatorio justo a los dos minutos de su hora
        // mientras la alarma sigue sonando.
        f.apply(
            TEST_BASE_SERVER + 180,
            testRemote("a", ReminderType.ALARMA, "alarma", vencimiento = TEST_BASE_SERVER + 60, estado = ReminderStatus.SONANDO),
        )
        assertEquals(EntryPhase.QUEUED, f.store.state.entries.first { it.ocurrencia == "r" }.phase)
        clock.advance(480_000)
        f.engine.tick()
        assertEquals(listOf(a.key, r.key), f.player.played.map { it.key })
    }

    @Test
    fun `a visible reminder absent from Core inside its window disappears`() {
        val f = EngineFixture()
        val r = testRemote(
            "r",
            ReminderType.RECORDATORIO,
            "recado",
            vencimiento = TEST_BASE_SERVER - 1,
            estado = ReminderStatus.SONANDO,
        )
        f.apply(TEST_BASE_SERVER, r)
        f.clock.advance(ReminderEngine.REMINDER_TONE_MS)
        f.engine.tick()
        assertTrue(f.engine.visibleAlerts().any { it.key.ocurrencia == r.ocurrencia })

        f.apply(TEST_BASE_SERVER)
        assertTrue(f.engine.visibleAlerts().none { it.key.ocurrencia == r.ocurrencia })
    }

    @Test
    fun `absence a few seconds before the end of the window is not a cancellation`() {
        val f = fixture()
        val a = alarm("a", vencimiento = baseServer + 60, estado = ReminderStatus.PENDIENTE)
        f.apply(baseServer, a)
        f.clock.advance(60_000)
        f.engine.onLocalAlarm(a.key)
        assertEquals(1, f.player.played.size)
        // Core deja de listarla 4 s antes de los 10 min que espera la tablet.
        f.clock.advance(596_000)
        f.apply(f.clock.now / 1000)
        assertEquals(a.key, f.engine.activeAlert()?.key)
        f.clock.advance(4_000)
        f.engine.tick()
        assertNull(f.engine.activeAlert())
    }

    @Test
    fun `the absence margin is only applied while sounding`() {
        val state = ReminderState(
            entries = listOf(
                ReminderEntry(
                    ocurrencia = "q",
                    tipo = ReminderType.ALARMA,
                    texto = "diferida",
                    vencimiento = S,
                    triggerAtMillis = TEST_BASE_NOW,
                    phase = EntryPhase.DEFERRED,
                    dueAtMillis = TEST_BASE_NOW + 596_000,
                ),
            ),
        )
        val f = EngineFixture(state = state, conversation = { true })
        f.clock.advance(596_000)
        f.apply(S + 596)
        val entry = f.store.state.entries.single()
        assertEquals(EntryPhase.DONE, entry.phase)
        assertTrue(f.player.played.isEmpty())
    }

    @Test
    fun `a late starting alarm dropped by Core keeps sounding until its ten minutes`() {
        val f = EngineFixture()
        f.clock.advance(15 * 60_000L)
        f.apply(f.sec(), testRemote("a", vencimiento = S, estado = ReminderStatus.SONANDO))
        assertEquals(1, f.player.played.size)
        f.clock.advance(30_000)
        f.apply(f.sec())
        assertEquals(1, f.engine.visibleAlerts().size)
        f.clock.advance(570_000)
        f.engine.tick()
        assertTrue(f.engine.visibleAlerts().isEmpty())
    }

    /** H5: alarma que empieza tarde y desaparece de Core durante el sonido; sigue hasta sus 10 min. */
    @Test fun `an alarm that started late and left Core keeps sounding until ten minutes`() {
        val f = EngineFixture()
        f.clock.advance(15 * 60_000L)
        f.apply(f.sec(), testRemote("a", vencimiento = S, estado = ReminderStatus.SONANDO))
        assertEquals(1, f.player.played.size)
        f.clock.advance(30_000)
        f.apply(f.sec())
        assertEquals(1, f.engine.visibleAlerts().size)
        f.clock.advance(570_000)
        f.engine.tick()
        assertTrue("termina a los 10 min", f.engine.visibleAlerts().isEmpty())
    }
}
