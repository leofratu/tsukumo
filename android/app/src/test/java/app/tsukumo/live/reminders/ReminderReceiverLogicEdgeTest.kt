package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReminderReceiverLogicEdgeTest {
    @Test
    fun `receiver logic filters actions and keys`() {
        assertEquals(ReminderActionType.VISTO, ReminderReceiverLogic.actionType(ReminderReceiverLogic.ACTION_VISTO))
        assertEquals(ReminderActionType.POSPONER, ReminderReceiverLogic.actionType(ReminderReceiverLogic.ACTION_POSPONER))
        assertNull(ReminderReceiverLogic.actionType(null))
        assertNull(ReminderReceiverLogic.actionType("otra"))

        var alarms = 0
        ReminderReceiverLogic.onAlarmAction(ReminderReceiverLogic.ACTION_ALARM, ReminderKey("a", 1)) { alarms++ }
        ReminderReceiverLogic.onAlarmAction("otra", ReminderKey("a", 1)) { alarms++ }
        ReminderReceiverLogic.onAlarmAction(ReminderReceiverLogic.ACTION_ALARM, null) { alarms++ }
        assertEquals(1, alarms)

        var changed = 0
        ReminderReceiverLogic.onTimeChanged(ReminderReceiverLogic.ACTION_TIME_SET) { changed++ }
        ReminderReceiverLogic.onTimeChanged(ReminderReceiverLogic.ACTION_TIMEZONE_CHANGED) { changed++ }
        ReminderReceiverLogic.onTimeChanged(null) { changed++ }
        assertEquals(2, changed)

        val seen = mutableListOf<Pair<ReminderKey, ReminderActionType>>()
        ReminderReceiverLogic.onAction(ReminderReceiverLogic.ACTION_VISTO, ReminderKey("a", 1)) { key, type ->
            seen += key to type
        }
        ReminderReceiverLogic.onAction(ReminderReceiverLogic.ACTION_VISTO, null) { _, _ -> seen.clear() }
        ReminderReceiverLogic.onAction("otra", ReminderKey("a", 1)) { _, _ -> seen.clear() }
        assertEquals(listOf(ReminderKey("a", 1) to ReminderActionType.VISTO), seen)
    }

    @Test
    fun `tick scheduler and wake wiring dispatch their callbacks`() {
        val posted = mutableListOf<Long>()
        val scheduler = ReminderTickScheduler()
        scheduler.scheduleTick(null, false) { posted += it }
        scheduler.scheduleTick(0L, true) { posted += it }
        scheduler.scheduleTick(250L, false) { posted += it }
        assertEquals(listOf(5_000L, 250L), posted)

        val calls = mutableListOf<String>()
        val wiring = WakeWordReminderWiring(
            startPolling = { calls += "start" },
            wakeWordDetected = { calls += "wake" },
            conversationIdle = { calls += "idle" },
            stopPolling = { calls += "stop" },
        )
        wiring.onServiceCreated()
        wiring.onWakeWordDetected()
        wiring.onConversationOutcome(keepsConversationOpen = true)
        wiring.onConversationOutcome(keepsConversationOpen = false)
        wiring.onConversationEnded()
        wiring.onServiceDestroyed()
        assertEquals(listOf("start", "wake", "idle", "idle", "stop"), calls)
    }
}
