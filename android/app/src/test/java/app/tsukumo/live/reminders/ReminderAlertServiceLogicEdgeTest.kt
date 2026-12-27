package app.tsukumo.live.reminders

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderAlertServiceLogicEdgeTest {
    private class FakeHost : ReminderAlertServiceHost {
        val events = mutableListOf<String>()
        val visible = mutableListOf<ActiveAlert>()
        val activeKeys = mutableSetOf<ReminderKey>()
        val timeouts = mutableListOf<Pair<Long, () -> Unit>>()
        var promoted = true
        var cancelledTimeouts = 0

        override fun acquireWake(timeoutMs: Long) { events += "wake:$timeoutMs" }
        override fun releaseWake() { events += "release" }
        override fun startForegroundAlert(alert: ActiveAlert): Boolean {
            events += "fg:${alert.key.ocurrencia}"
            if (!promoted) return false
            activeKeys += alert.key
            return true
        }
        override fun startForegroundDiscreet() { events += "discreet" }
        override fun postAlert(alert: ActiveAlert) { events += "post:${alert.key.ocurrencia}" }
        override fun cancelAlert(key: ReminderKey) { events += "cancel:${key.ocurrencia}" }
        override fun isNotificationActive(alert: ActiveAlert): Boolean = alert.key in activeKeys
        override fun stopForeground() { events += "stopFg" }
        override fun stopSelfResult(startId: Int) { events += "stopSelf:$startId" }
        override fun scheduleTimeout(delayMs: Long, action: () -> Unit): () -> Unit {
            events += "timeout:$delayMs"
            timeouts += delayMs to action
            return { cancelledTimeouts++ }
        }
        override fun postToMain(action: () -> Unit) = action()
        override fun visibleAlerts(): List<ActiveAlert> = visible
    }

    private fun alert(ocurrencia: String): ActiveAlert = ActiveAlert(
        key = ReminderKey(ocurrencia, 1L),
        tipo = ReminderType.ALARMA,
        texto = ocurrencia,
        quiet = false,
        startedAtMillis = 0L,
    )

    private class FakeRuntime : ReminderAlarmRuntime {
        var callback: ((List<ActiveAlert>) -> Unit)? = null
        var calls = 0
        override fun onLocalAlarm(key: ReminderKey, onResult: (List<ActiveAlert>) -> Unit) {
            calls++
            callback = onResult
        }
    }

    @Test
    fun `show null alert and alarm with null key stop discreetly`() {
        val host = FakeHost()
        val logic = ReminderAlertServiceLogic(host)
        logic.onShow(1, null)
        assertTrue(host.events.contains("wake:15000"))
        assertTrue(host.events.contains("discreet"))
        assertTrue(host.events.contains("release"))
        assertTrue(host.events.contains("stopSelf:1"))

        host.events.clear()
        logic.onAlarm(2, null, FakeRuntime())
        assertTrue(host.events.contains("discreet"))
        assertTrue(host.events.contains("stopSelf:2"))
    }

    @Test
    fun `hide and unknown stop the service unless an alarm is pending`() {
        val host = FakeHost()
        val logic = ReminderAlertServiceLogic(host)
        val first = alert("a")
        host.visible += first
        logic.onShow(1, first)
        host.events.clear()
        logic.onHide(2)
        assertTrue(host.events.contains("release"))
        assertTrue(host.events.contains("stopFg"))
        assertTrue(host.events.contains("stopSelf:2"))

        host.events.clear()
        logic.onUnknown(3)
        assertTrue(host.events.toString(), host.events.contains("discreet"))
        assertTrue(host.events.toString(), host.events.contains("stopSelf:3"))

        host.events.clear()
        val key = ReminderKey("b", 1L)
        val runtime = FakeRuntime()
        logic.onAlarm(4, key, runtime)
        host.events.clear()
        logic.onHide(5)
        assertTrue(host.events.contains("discreet"))
        assertFalse(host.events.contains("stopSelf:5"))
        assertTrue(runtime.calls == 1)
    }

    @Test
    fun `alarm without a visible alert cancels its timeout and stops discreetly`() {
        val host = FakeHost()
        val logic = ReminderAlertServiceLogic(host)
        val runtime = FakeRuntime()
        logic.onAlarm(1, ReminderKey("a", 1L), runtime)
        runtime.callback!!(emptyList())
        assertTrue(host.cancelledTimeouts == 1)
        assertTrue(host.events.contains("stopSelf:1"))
    }

    @Test
    fun `alarm timeout closes the pending alarm once and keeps the wake`() {
        val host = FakeHost()
        val logic = ReminderAlertServiceLogic(host)
        val runtime = FakeRuntime()
        logic.onAlarm(1, ReminderKey("a", 1L), runtime)
        val timeout = host.timeouts.single().second
        host.events.clear()
        timeout()
        assertTrue(host.events.contains("discreet"))
        assertTrue(host.events.contains("stopSelf:1"))
        assertTrue(host.cancelledTimeouts == 0)

        // A late callback after the timeout is ignored.
        runtime.callback!!(emptyList())
        assertTrue(host.cancelledTimeouts == 0)

        // keepPreSoundWake was set, so destroy does not release the wake.
        host.events.clear()
        logic.onDestroy()
        assertFalse(host.events.contains("release"))
    }

    @Test
    fun `showing a second alert preserves the old foreground or cancels it on promotion`() {
        val host = FakeHost()
        val logic = ReminderAlertServiceLogic(host)
        val first = alert("a")
        val second = alert("b")

        host.visible += first
        logic.onShow(1, first)
        host.events.clear()
        logic.onShow(2, second)
        assertTrue(host.events.contains("fg:a"))
        assertTrue(host.events.contains("post:b"))
        assertFalse(host.events.contains("fg:b"))

        host.visible.clear()
        host.events.clear()
        logic.onShow(3, alert("c"))
        assertTrue(host.events.contains("fg:c"))
        assertTrue(host.events.contains("cancel:a"))
    }

    @Test
    fun `a refused promotion posts the alert and falls back to discreet`() {
        val host = FakeHost()
        val logic = ReminderAlertServiceLogic(host)
        host.promoted = false
        val first = alert("a")
        logic.onShow(1, first)
        assertTrue(host.events.contains("post:a"))
        assertTrue(host.events.contains("discreet"))
        assertTrue(host.events.contains("stopSelf:1"))
    }

    @Test
    fun `re-showing the same alert and a stale active notification take the fallback paths`() {
        val host = FakeHost()
        val logic = ReminderAlertServiceLogic(host)
        val first = alert("a")
        host.visible += first
        logic.onShow(1, first)
        host.events.clear()
        logic.onShow(2, first)
        assertTrue(host.events.contains("fg:a"))
        assertFalse(host.events.contains("cancel:a"))

        host.activeKeys.remove(first.key)
        host.events.clear()
        logic.onShow(3, null)
        assertTrue(host.events.contains("discreet"))
        assertTrue(host.events.contains("stopSelf:3"))

        host.events.clear()
        logic.onDestroy()
        assertTrue(host.events.contains("release"))
    }

    @Test
    fun `a visible but inactive previous alert does not keep the foreground`() {
        val host = FakeHost()
        val logic = ReminderAlertServiceLogic(host)
        val first = alert("a")
        host.visible += first
        logic.onShow(1, first)
        host.activeKeys.remove(first.key)
        host.events.clear()
        logic.onShow(2, alert("b"))
        assertTrue(host.events.contains("fg:b"))
        assertTrue(host.events.contains("cancel:a"))
    }

    @Test
    fun `discreet stop keeps the active notification when it is still visible`() {
        val host = FakeHost()
        val logic = ReminderAlertServiceLogic(host)
        val first = alert("a")
        host.visible += first
        logic.onShow(1, first)
        host.events.clear()
        logic.onShow(2, null)
        assertTrue(host.events.contains("fg:a"))
        assertFalse(host.events.contains("discreet"))
    }
}
