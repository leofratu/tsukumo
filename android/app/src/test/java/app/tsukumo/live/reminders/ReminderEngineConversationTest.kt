package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderEngineConversationTest {
    @Test
    fun `conversation idle without sound leaves state and visible list alone`() {
        val f = EngineFixture()
        f.engine.onConversationIdle()
        assertTrue(f.engine.visibleAlerts().isEmpty())
        assertEquals(0, f.player.quietChanges.size)
    }

    @Test
    fun `conversation idle raises a quiet sounding alert and notifies`() {
        var conversation = true
        val f = EngineFixture(conversation = { conversation })
        val r = testRemote("a", vencimiento = S0, estado = ReminderStatus.SONANDO)
        f.applyList(S0, r)
        assertTrue(f.engine.activeAlert()!!.quiet)
        conversation = false
        f.engine.onConversationIdle()
        assertFalse(f.engine.activeAlert()!!.quiet)
        assertEquals(EntryPhase.SOUNDING, f.scheduledFor("a").phase)
        assertTrue(f.player.quietChanges.isNotEmpty())
    }

    @Test
    fun `conversation idle raises quiet sound even when the first duplicate entry is not sounding`() {
        var conversation = true
        val initial = stateOf(
            entry(oc = "a", venc = S0 - 1, phase = EntryPhase.DONE, ended = T0),
            entry(oc = "a", venc = S0 - 1, trigger = T0 - 1_000, phase = EntryPhase.SOUNDING, started = T0 - 1_000, quiet = true),
        )
        val f = EngineFixture(state = initial, conversation = { conversation })
        assertTrue(f.engine.activeAlert()!!.quiet)
        conversation = false
        f.engine.onConversationIdle()
        assertFalse(f.engine.activeAlert()!!.quiet)
    }

    @Test
    fun `conversation with a hundred queued reminders defers all and exits the safety loop`() {
        val f = EngineFixture(conversation = { true })
        val reminders = (1..100).map { i ->
            testRemote("r$i", ReminderType.RECORDATORIO, vencimiento = S0 - 1, estado = ReminderStatus.PENDIENTE)
        }.toTypedArray()
        f.applyList(S0, *reminders)
        assertEquals(100, f.store.state.entries.size)
        assertTrue(f.store.state.entries.all { it.phase == EntryPhase.DEFERRED })
        assertNull(f.engine.activeAlert())
    }

    @Test
    fun `a recordatorio in conversation defers until the wait expires and alarms start immediately`() {
        val f = EngineFixture(state = stateOf(
            entry(oc = "r", tipo = ReminderType.RECORDATORIO, venc = S0 + 60, trigger = T0 - 70_000, phase = EntryPhase.QUEUED, dueAt = T0 - 70_000),
        ), conversation = { true })
        assertEquals(1, f.player.played.size)
        f.elapsed.advance(70_000)
        f.clock.advance(70_000)
        f.engine.tick()
        assertEquals(EntryPhase.DONE, f.scheduledFor("r").phase)

        val g = EngineFixture(conversation = { true })
        g.applyList(S0, testRemote("t", ReminderType.TEMPORIZADOR, vencimiento = S0, estado = ReminderStatus.SONANDO))
        assertEquals(EntryPhase.SOUNDING, g.scheduledFor("t").phase)
    }

    @Test
    fun `tick while a sound is active keeps waiting and tick with empty state does nothing`() {
        val f = EngineFixture()
        f.applyList(S0, testRemote("a", vencimiento = S0, estado = ReminderStatus.SONANDO))
        f.engine.tick()
        assertEquals(EntryPhase.SOUNDING, f.scheduledFor("a").phase)

        val empty = EngineFixture()
        empty.engine.tick()
        assertTrue(empty.store.state.entries.isEmpty())
    }

    @Test
    fun `Oye Jarvis starts conversation mode before silencing and queued alerts obey it`() {
        val f = EngineFixture()
        val a = testRemote("a", ReminderType.ALARMA, "uno",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        f.apply(TEST_BASE_SERVER, a)
        val b = testRemote("b", ReminderType.ALARMA, "dos",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        val c = testRemote("c", ReminderType.RECORDATORIO, "tres",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        f.apply(TEST_BASE_SERVER, a, b, c)
        assertEquals(1, f.player.played.size)

        f.engine.onWakeWordDetected()
        assertEquals(listOf(a.key, b.key), f.player.played.map { it.key })
        assertTrue(f.player.played[1].quiet)

        f.engine.onConversationIdle()
        assertTrue(f.player.quietChanges.contains(false))
        assertFalse(f.engine.activeAlert()!!.quiet)

        f.engine.userAction(b.key, ReminderActionType.VISTO)
        f.engine.tick()
        assertEquals(listOf(a.key, b.key, c.key), f.player.played.map { it.key })
    }

    @Test
    fun `Oye Jarvis does not mark as seen a reminder that sounded an hour ago`() {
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
        assertTrue(f.engine.visibleAlerts().any { it.key == r.key })
        f.clock.advance(60L * 60_000)
        f.engine.onWakeWordDetected()
        assertTrue(f.store.state.pendingActions.isEmpty())
        assertTrue(f.engine.visibleAlerts().any { it.key == r.key })
    }

    @Test
    fun `Oye Jarvis still marks seen a reminder that sounded within ten minutes`() {
        val f = EngineFixture()
        val r = testRemote(
            "r",
            ReminderType.RECORDATORIO,
            "recado",
            vencimiento = TEST_BASE_SERVER - 1,
            estado = ReminderStatus.SONANDO,
        )
        f.apply(TEST_BASE_SERVER, r)
        f.clock.advance(ReminderEngine.REMINDER_TONE_MS + 1_000)
        f.engine.tick()
        assertTrue(f.engine.visibleAlerts().any { it.key == r.key })
        f.engine.onWakeWordDetected()
        assertEquals(ReminderActionType.VISTO, f.store.state.pendingActions.single().type)
        assertTrue(f.engine.visibleAlerts().isEmpty())
    }
}
