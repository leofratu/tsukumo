package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderAlertPublisherEdgeTest {
    @Test
    fun `alarm runtime defaults visible alerts to empty and delivery skips quick check while listening`() {
        val runtime = object : ReminderAlarmRuntime {
            override fun onLocalAlarm(key: ReminderKey, onResult: (List<ActiveAlert>) -> Unit) {
                onResult(emptyList())
            }
        }
        assertTrue(runtime.visibleAlerts().isEmpty())

        val calls = mutableListOf<String>()
        val delivery = ReminderAlarmDelivery(
            quickCheck = { calls += "quick:${it.ocurrencia}" },
            deliver = { key, onResult ->
                calls += "deliver:${key.ocurrencia}"
                onResult(emptyList())
            },
        )
        delivery.onLocalAlarm(isListening = true, key = ReminderKey("a", 1)) {}
        delivery.onLocalAlarm(isListening = false, key = ReminderKey("b", 2)) {}
        assertEquals(listOf("deliver:a", "quick:b", "deliver:b"), calls)

        val throwing = ReminderAlarmDelivery(
            quickCheck = { throw IllegalStateException("offline") },
            deliver = { _, onResult -> calls += "delivered"; onResult(emptyList()) },
        )
        throwing.onLocalAlarm(isListening = false, key = ReminderKey("c", 3)) {}
        assertEquals("delivered", calls.last())
    }

    @Test
    fun `publisher replaces posts and hides or broadcasts depending on the alert list`() {
        val events = mutableListOf<String>()
        val publisher = ReminderAlertPublisher(
            postAlert = { events += "post:${it.key.ocurrencia}" },
            cancelAlert = { events += "cancel:${it.ocurrencia}" },
            showService = { events += "show:${it.key.ocurrencia}" },
            hideService = { events += "hide" },
            broadcastAlert = { events += "bc:${it?.key?.ocurrencia}" },
        )
        val a = ActiveAlert(ReminderKey("a", 1), ReminderType.ALARMA, "a", quiet = false, startedAtMillis = 0)
        val b = ActiveAlert(ReminderKey("b", 2), ReminderType.ALARMA, "b", quiet = false, startedAtMillis = 0)
        publisher.apply(listOf(a))
        publisher.apply(listOf(b))
        publisher.apply(emptyList())
        publisher.broadcastOnly(a)
        assertEquals(
            listOf(
                "post:a", "show:a", "bc:a",
                "cancel:a", "post:b", "show:b", "bc:b",
                "cancel:b", "hide", "bc:null",
                "bc:a",
            ),
            events,
        )
    }
}
