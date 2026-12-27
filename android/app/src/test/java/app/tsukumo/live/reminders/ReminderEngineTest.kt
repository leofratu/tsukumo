package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderEngineTest {
    @Test
    fun `two reminders at the same time both sound once`() {
        val f = EngineFixture()
        val a = testRemote("a", ReminderType.ALARMA, "uno")
        val b = testRemote("b", ReminderType.TEMPORIZADOR, "dos")

        f.apply(reminders = arrayOf(a, b))
        assertEquals(TEST_BASE_NOW + 60_000, f.alarms.scheduled[a.key])
        assertEquals(TEST_BASE_NOW + 60_000, f.alarms.scheduled[b.key])

        f.clock.advance(60_000)
        f.engine.onLocalAlarm(a.key)
        f.engine.onLocalAlarm(b.key)
        assertEquals(1, f.player.played.size)
        assertEquals(a.key, f.player.played[0].key)

        f.engine.userAction(a.key, ReminderActionType.VISTO)
        assertEquals(2, f.player.played.size)
        assertEquals(b.key, f.player.played[1].key)
        f.engine.userAction(b.key, ReminderActionType.VISTO)
    }

    @Test
    fun `the local trigger corrects a server clock ahead or behind`() {
        for (server in listOf(TEST_BASE_SERVER + 120, TEST_BASE_SERVER - 120)) {
            val f = EngineFixture()
            val r = testRemote(vencimiento = server + 45)
            f.apply(server, r)
            assertEquals(TEST_BASE_NOW + 45_000, f.alarms.scheduled[r.key])
        }
    }

    @Test
    fun `a reminder sounds at its time even when Core is down`() {
        val f = EngineFixture()
        val r = testRemote()
        f.apply(reminders = arrayOf(r))
        f.clock.advance(60_000)
        f.engine.onLocalAlarm(r.key)
        assertEquals(listOf(r.key), f.player.played.map { it.key })
    }

    @Test
    fun `scheduled work survives a restart before it is due`() {
        val store = TestStore()
        val clock = TestClock(TEST_BASE_NOW)
        val elapsed = TestElapsed()
        val first = EngineFixture(store = store, clock = clock, elapsed = elapsed)
        val r = testRemote()
        first.apply(reminders = arrayOf(r))

        val second = EngineFixture(store = store, clock = clock, elapsed = elapsed)
        assertEquals(TEST_BASE_NOW + 60_000, second.alarms.scheduled[r.key])

        clock.advance(60_000)
        second.engine.onLocalAlarm(r.key)
        assertEquals(listOf(r.key), second.player.played.map { it.key })
    }

    @Test
    fun `a reminder that already sounded does not sound again after a restart`() {
        val store = TestStore()
        val clock = TestClock(TEST_BASE_NOW)
        val elapsed = TestElapsed()
        val first = EngineFixture(store = store, clock = clock, elapsed = elapsed)
        val r = testRemote(tipo = ReminderType.RECORDATORIO)
        first.apply(reminders = arrayOf(r))
        clock.advance(60_000)
        first.engine.onLocalAlarm(r.key)
        assertEquals(1, first.player.played.size)
        clock.advance(ReminderEngine.REMINDER_TONE_MS)
        first.engine.tick()

        val second = EngineFixture(store = store, clock = clock, elapsed = elapsed)
        assertTrue(second.alarms.scheduled.isEmpty())

        val seenAgain = testRemote(tipo = ReminderType.RECORDATORIO, estado = ReminderStatus.VENCIDO)
        second.apply(TEST_BASE_SERVER + 61, seenAgain)
        assertTrue("played=${second.player.played}", second.player.played.isEmpty())
    }

    @Test
    fun `cancelled in Core stops the alarm and cancels the local schedule`() {
        val f = EngineFixture()
        val r = testRemote()
        f.apply(reminders = arrayOf(r))
        f.apply(TEST_BASE_SERVER + 1)
        assertTrue(r.key in f.alarms.cancelled)
        assertNull(f.alarms.scheduled[r.key])
    }

    @Test
    fun `cancelled in Core stops a sound already playing`() {
        val f = EngineFixture()
        val r = testRemote(estado = ReminderStatus.SONANDO, vencimiento = TEST_BASE_SERVER - 1)
        f.apply(reminders = arrayOf(r))
        assertEquals(1, f.player.played.size)

        f.apply(TEST_BASE_SERVER + 1)
        assertEquals(1, f.player.stops)
        assertNull(f.engine.activeAlert())
        assertEquals(EntryPhase.DONE, f.store.state.entries.single().phase)
    }

    @Test
    fun `postponed in Core replaces the key with the same occurrence and new due time`() {
        val f = EngineFixture()
        val old = testRemote(ocurrencia = "ab12cd34:9", vencimiento = TEST_BASE_SERVER + 60)
        f.apply(reminders = arrayOf(old))
        f.clock.advance(10_000)
        val postponed = testRemote(
            ocurrencia = old.ocurrencia,
            vencimiento = TEST_BASE_SERVER + 70,
            pospuesto = true,
        )
        f.apply(TEST_BASE_SERVER + 10, postponed)
        assertTrue(old.key in f.alarms.cancelled)
        assertFalse(f.alarms.scheduled.containsKey(old.key))
        assertEquals(TEST_BASE_NOW + 70_000, f.alarms.scheduled[postponed.key])
    }

    @Test
    fun `api visto without network stops the sound and retries without resounding`() {
        val f = EngineFixture()
        val r = testRemote(estado = ReminderStatus.SONANDO, vencimiento = TEST_BASE_SERVER - 1)
        f.apply(reminders = arrayOf(r))
        assertEquals(1, f.player.played.size)

        f.engine.userAction(r.key, ReminderActionType.VISTO)
        assertEquals(1, f.player.stops)
        assertNull(f.engine.activeAlert())
        assertEquals(EntryPhase.DONE, f.store.state.entries.single().phase)
        assertEquals(1, f.store.state.pendingActions.size)

        val first = f.engine.takeRunnableActions()
        assertEquals(1, first.size)
        f.engine.onActionOutcome(first[0], ReminderActionOutcome.Retry)
        assertEquals(1, f.store.state.pendingActions.size)
        assertEquals(1, f.store.state.pendingActions[0].attempts)
        assertTrue(f.engine.takeRunnableActions().isEmpty())
        assertEquals(5000L, f.engine.nextTickDelayMs())

        f.apply(TEST_BASE_SERVER + 1, r)
        assertEquals(1, f.player.played.size)

        f.clock.advance(5000)
        val retry = f.engine.takeRunnableActions()
        assertEquals(1, retry.size)
        f.engine.onActionOutcome(retry[0], ReminderActionOutcome.Done())
        assertTrue(f.store.state.pendingActions.isEmpty())
    }

    @Test
    fun `a late response from an older poll is ignored`() {
        val f = EngineFixture()
        val stable = testRemote(ocurrencia = "estable")
        val older = testRemote(ocurrencia = "viejo")
        f.apply(TEST_BASE_SERVER, stable)
        val oldToken = f.engine.beginPoll()
        val newToken = f.engine.beginPoll()
        // La consulta nueva no cambia nada, así que la revisión se mantiene:
        // solo la generación distingue cuál respuesta es la vigente.
        f.engine.applyPoll(
            newToken,
            RemindersFetch.Ok(ReminderSnapshot(TEST_BASE_SERVER, listOf(stable))),
        )
        f.engine.applyPoll(
            oldToken,
            RemindersFetch.Ok(ReminderSnapshot(TEST_BASE_SERVER, listOf(older))),
        )
        assertEquals(mapOf(stable.key to TEST_BASE_NOW + 60_000), f.alarms.scheduled)
    }

    @Test
    fun `a late response that arrives after visto does not sound again or reschedule`() {
        val f = EngineFixture()
        val r = testRemote(estado = ReminderStatus.SONANDO, vencimiento = TEST_BASE_SERVER - 1)
        val token = f.engine.beginPoll()
        f.engine.applyPoll(token, RemindersFetch.Ok(ReminderSnapshot(TEST_BASE_SERVER, listOf(r))))
        val beforeAction = f.engine.beginPoll()
        f.engine.userAction(r.key, ReminderActionType.VISTO)
        val result = f.engine.applyPoll(
            beforeAction,
            RemindersFetch.Ok(ReminderSnapshot(TEST_BASE_SERVER, listOf(r))),
        )
        assertEquals(PollApplyResult.STALE_REVISION, result)
        assertEquals(1, f.player.played.size)
        assertTrue(f.alarms.scheduled.isEmpty())
    }

    @Test
    fun `an occurrence that arrives already sounding sounds once`() {
        val f = EngineFixture()
        val r = testRemote(estado = ReminderStatus.SONANDO, vencimiento = TEST_BASE_SERVER - 5)
        f.apply(reminders = arrayOf(r))
        assertEquals(1, f.player.played.size)
        assertEquals(r.key, f.player.played[0].key)
        assertFalse(f.player.played[0].quiet)
    }

    @Test
    fun `a reminder waits for an open conversation for at most sixty seconds`() {
        var conversation = true
        val f = EngineFixture(conversation = { conversation })
        val r = testRemote(
            tipo = ReminderType.RECORDATORIO,
            estado = ReminderStatus.SONANDO,
            vencimiento = TEST_BASE_SERVER - 1,
        )
        f.apply(reminders = arrayOf(r))
        assertTrue(f.player.played.isEmpty())
        assertEquals(60_000L, f.engine.nextTickDelayMs())

        f.clock.advance(10_000)
        conversation = false
        f.engine.onConversationIdle()
        assertEquals(1, f.player.played.size)
        assertFalse(f.player.played[0].quiet)
    }

    @Test
    fun `a reminder still deferred sounds when the sixty seconds run out`() {
        val f = EngineFixture(conversation = { true })
        val r = testRemote(
            tipo = ReminderType.RECORDATORIO,
            estado = ReminderStatus.SONANDO,
            vencimiento = TEST_BASE_SERVER - 1,
        )
        f.apply(reminders = arrayOf(r))
        f.clock.advance(59_999)
        f.engine.tick()
        assertTrue(f.player.played.isEmpty())
        f.clock.advance(1)
        f.engine.tick()
        assertEquals(listOf(r.key), f.player.played.map { it.key })
    }

    @Test
    fun `an alarm sounds quietly while a conversation is open`() {
        var conversation = true
        val f = EngineFixture(conversation = { conversation })
        val r = testRemote(
            tipo = ReminderType.ALARMA,
            estado = ReminderStatus.SONANDO,
            vencimiento = TEST_BASE_SERVER - 1,
        )
        f.apply(reminders = arrayOf(r))
        assertEquals(1, f.player.played.size)
        assertTrue(f.player.played[0].quiet)

        conversation = false
        f.engine.onConversationIdle()
        assertEquals(listOf(false), f.player.quietChanges)
        assertFalse(f.engine.activeAlert()!!.quiet)
    }

    @Test
    fun `Oye Jarvis silences the alert and marks it as seen`() {
        val f = EngineFixture()
        val r = testRemote(estado = ReminderStatus.SONANDO, vencimiento = TEST_BASE_SERVER - 1)
        f.apply(reminders = arrayOf(r))
        assertEquals(1, f.player.played.size)

        f.engine.onWakeWordDetected()
        assertEquals(1, f.player.stops)
        assertNull(f.engine.activeAlert())
        assertEquals(EntryPhase.DONE, f.store.state.entries.single().phase)
        val pending = f.store.state.pendingActions.single()
        assertEquals(ReminderActionType.VISTO, pending.type)
        assertEquals(r.key, pending.key)
    }

    @Test
    fun `an alarm stops by itself after ten minutes`() {
        val f = EngineFixture()
        val r = testRemote(estado = ReminderStatus.SONANDO, vencimiento = TEST_BASE_SERVER - 1)
        f.apply(reminders = arrayOf(r))
        f.clock.advance(599_999)
        f.engine.tick()
        assertNotNull(f.engine.activeAlert())
        f.clock.advance(1)
        f.engine.tick()
        assertNull(f.engine.activeAlert())
        assertEquals(1, f.player.stops)
    }
}
