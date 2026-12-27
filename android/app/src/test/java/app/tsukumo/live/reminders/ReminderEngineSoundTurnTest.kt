package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderEngineSoundTurnTest {
    @Test
    fun `two reminders at the same time both sound once without anyone touching the tablet`() {
        val f = EngineFixture()
        val a = testRemote("a", ReminderType.RECORDATORIO, "uno")
        val b = testRemote("b", ReminderType.RECORDATORIO, "dos")
        f.apply(TEST_BASE_SERVER, a, b)

        f.clock.advance(60_000)
        f.engine.onLocalAlarm(a.key)
        f.engine.onLocalAlarm(b.key)
        assertEquals(listOf(a.key), f.player.played.map { it.key })

        f.clock.advance(ReminderEngine.REMINDER_TONE_MS)
        f.engine.tick()
        assertEquals(listOf(a.key, b.key), f.player.played.map { it.key })

        f.clock.advance(ReminderEngine.REMINDER_TONE_MS)
        f.engine.tick()
        assertTrue(f.engine.visibleAlerts().map { it.key }.containsAll(listOf(a.key, b.key)))
        assertEquals(listOf(a.key, b.key), f.player.played.map { it.key })

        f.clock.advance(10 * 60_000L)
        f.engine.tick()
        assertEquals(listOf(a.key, b.key), f.player.played.map { it.key })
    }

    @Test
    fun `an alarm takes the sound turn from a reminder tone and the reminder stays visible`() {
        val f = EngineFixture()
        val r = testRemote("r", ReminderType.RECORDATORIO, "recado")
        val a = testRemote("a", ReminderType.ALARMA, "despertar")
        f.apply(TEST_BASE_SERVER, r, a)
        f.clock.advance(60_000)

        f.engine.onLocalAlarm(r.key)
        assertEquals(listOf(r.key), f.player.played.map { it.key })
        f.engine.onLocalAlarm(a.key)
        assertEquals(listOf(r.key, a.key), f.player.played.map { it.key })
        assertEquals(a.key, f.engine.activeAlert()!!.key)
        assertTrue(f.engine.visibleAlerts().any { it.key == r.key })
        assertTrue(f.engine.visibleAlerts().any { it.key == a.key })
    }

    @Test
    fun `an alarm waiting in the queue goes before a reminder waiting in the queue`() {
        val f = EngineFixture()
        val current = testRemote("actual", ReminderType.ALARMA, "suena",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        f.apply(TEST_BASE_SERVER, current)
        val reminder = testRemote("a-recado", ReminderType.RECORDATORIO, "agua",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        val alarm = testRemote("z-alarma", ReminderType.ALARMA, "despertar",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        f.apply(TEST_BASE_SERVER, current, reminder, alarm)
        assertEquals(listOf(current.key), f.player.played.map { it.key })

        f.clock.advance(ReminderEngine.MAX_ALERT_MS + 1)
        f.engine.tick()
        assertEquals(listOf(current.key, alarm.key), f.player.played.map { it.key })
    }

    @Test
    fun `a reminder due during a long alarm sounds after it even when Core stopped listing it`() {
        val f = EngineFixture()
        val alarm = testRemote("alarma", ReminderType.ALARMA, "despertar",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        f.apply(TEST_BASE_SERVER, alarm)
        assertEquals(listOf(alarm.key), f.player.played.map { it.key })

        val reminder = testRemote("recado", ReminderType.RECORDATORIO, "agua",
            vencimiento = TEST_BASE_SERVER + 60)
        f.apply(TEST_BASE_SERVER, alarm, reminder)
        f.clock.advance(60_000)
        f.engine.onLocalAlarm(reminder.key)
        assertEquals(1, f.player.played.size)

        f.clock.advance(240_000)
        f.apply(TEST_BASE_SERVER + 300, alarm)
        f.clock.advance((10 * 60_000L) - 300_000L)
        f.engine.tick()
        assertEquals(listOf(alarm.key, reminder.key), f.player.played.map { it.key })
    }

    @Test
    fun `an alarm thirty seconds after an unattended reminder sounds on time with Core up and down`() {
        for (coreUp in listOf(true, false)) {
            val f = EngineFixture()
            val r = testRemote("r", ReminderType.RECORDATORIO, "recado",
                vencimiento = TEST_BASE_SERVER + 60)
            val a = testRemote("a", ReminderType.ALARMA, "despertar",
                vencimiento = TEST_BASE_SERVER + 90)
            f.apply(TEST_BASE_SERVER, r, a)
            f.clock.advance(60_000)
            f.engine.onLocalAlarm(r.key)
            assertEquals(listOf(r.key), f.player.played.map { it.key })

            f.clock.advance(30_000)
            if (coreUp) {
                f.apply(TEST_BASE_SERVER + 90, a)
            } else {
                f.engine.onLocalAlarm(a.key)
            }
            assertEquals("coreUp=$coreUp", listOf(r.key, a.key), f.player.played.map { it.key })
            assertEquals(TEST_BASE_NOW + 90_000, f.engine.activeAlert()!!.startedAtMillis)
        }
    }

    @Test
    fun `a new arrival frees an exhausted sound turn before waiting`() {
        val f = EngineFixture()
        val a = testRemote("a", ReminderType.ALARMA, "uno",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        f.apply(TEST_BASE_SERVER, a)
        assertEquals(listOf(a.key), f.player.played.map { it.key })

        f.clock.advance(ReminderEngine.MAX_ALERT_MS + 1)
        val b = testRemote("b", ReminderType.ALARMA, "dos",
            vencimiento = TEST_BASE_SERVER + 600, estado = ReminderStatus.SONANDO)
        f.apply(TEST_BASE_SERVER + 600, b)
        assertEquals(listOf(a.key, b.key), f.player.played.map { it.key })
        assertEquals(b.key, f.engine.activeAlert()!!.key)
    }

    @Test
    fun `passing from one alarm to the next never reports an empty notification list`() {
        val store = TestStore()
        val clock = TestClock(TEST_BASE_NOW)
        val elapsed = TestElapsed()
        clock.linkedElapsed = elapsed
        val alarms = TestAlarms()
        val player = TestPlayer()
        val snapshots = mutableListOf<List<ActiveAlert>>()
        val engine = ReminderEngine(
            store = store,
            clock = { clock.now },
            elapsedClock = { elapsed.now },
            alarms = alarms,
            player = player,
            onAlertsChanged = { snapshots += it },
        )
        val a = testRemote("a", ReminderType.ALARMA, "uno",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        val b = testRemote("b", ReminderType.ALARMA, "dos",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        engine.applyPoll(
            engine.beginPoll(),
            RemindersFetch.Ok(ReminderSnapshot(TEST_BASE_SERVER, listOf(a, b))),
        )
        snapshots.clear()
        clock.advance(ReminderEngine.MAX_ALERT_MS + 1)
        engine.tick()
        assertTrue("avisos=$snapshots", snapshots.none { it.isEmpty() })
        assertEquals(listOf(b.key), snapshots.last().map { it.key })
        assertEquals(listOf(a.key, b.key), player.played.map { it.key })
    }
}
