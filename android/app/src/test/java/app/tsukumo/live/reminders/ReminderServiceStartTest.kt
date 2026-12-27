package app.tsukumo.live.reminders

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderServiceStartTest {
    private class Host : ReminderAlertServiceHost {
        val events = mutableListOf<String>()
        var visible: List<ActiveAlert> = emptyList()
        var activeKeys: MutableSet<ReminderKey> = mutableSetOf()
        var promoted = true

        override fun acquireWake(timeoutMs: Long) {}
        override fun releaseWake() { events += "release" }
        override fun startForegroundAlert(alert: ActiveAlert): Boolean {
            events += "fg:${alert.key.ocurrencia}"
            if (!promoted) return false
            activeKeys += alert.key
            return true
        }
        override fun startForegroundDiscreet() { events += "discreet" }
        override fun postAlert(alert: ActiveAlert) { events += "post:${alert.key.ocurrencia}" }
        override fun cancelAlert(key: ReminderKey) {}
        override fun isNotificationActive(alert: ActiveAlert): Boolean = alert.key in activeKeys
        override fun stopForeground() { events += "stopFg" }
        override fun stopSelfResult(startId: Int) { events += "stopSelf:$startId" }
        override fun scheduleTimeout(delayMs: Long, action: () -> Unit): () -> Unit = {}
        override fun postToMain(action: () -> Unit) = action()
        override fun visibleAlerts(): List<ActiveAlert> = visible
    }

    private fun alert(name: String) = ActiveAlert(
        key = ReminderKey(name, 1L),
        tipo = ReminderType.ALARMA,
        texto = name,
        quiet = false,
        startedAtMillis = 0L,
    )

    private class Runtime : ReminderAlarmRuntime {
        override fun onLocalAlarm(key: ReminderKey, onResult: (List<ActiveAlert>) -> Unit) {}
        override fun visibleAlerts(): List<ActiveAlert> = emptyList()
    }

    @Test
    fun `unknown start fulfills startForeground before stopping when nothing is active`() {
        val host = Host()
        val logic = ReminderAlertServiceLogic(host)
        logic.onUnknown(9)
        val discreet = host.events.indexOf("discreet")
        val stop = host.events.indexOf("stopSelf:9")
        assertTrue(host.events.toString(), discreet >= 0 && stop > discreet)
    }

    @Test
    fun `unknown start keeps the active alert in foreground without stopping`() {
        val host = Host()
        val logic = ReminderAlertServiceLogic(host)
        val active = alert("a")
        host.visible = listOf(active)
        logic.onShow(1, active)
        host.events.clear()
        logic.onUnknown(2)
        assertFalse(host.events.toString(), host.events.contains("discreet"))
        assertFalse(host.events.toString(), host.events.contains("stopSelf:2"))
        assertTrue(host.events.toString(), host.events.contains("fg:a"))
    }

    @Test
    fun `dispatch survives a failing intent action read by going discreet and stopping`() {
        val host = Host()
        val logic = ReminderAlertServiceLogic(host)
        ReminderStartDispatch.dispatch(
            startId = 4,
            readAction = { throw IllegalStateException("intent roto") },
            readAlert = { null },
            readKey = { null },
            runtime = { Runtime() },
            logic = logic,
        )
        assertTrue(host.events.toString(), host.events.contains("discreet"))
        assertTrue(host.events.toString(), host.events.contains("stopSelf:4"))
    }

    @Test
    fun `dispatch survives a failing runtime on an alarm by going discreet and stopping`() {
        val host = Host()
        val logic = ReminderAlertServiceLogic(host)
        ReminderStartDispatch.dispatch(
            startId = 5,
            readAction = { ReminderNotifications.ACTION_ALARM },
            readAlert = { null },
            readKey = { ReminderKey("a", 1L) },
            runtime = { throw IllegalStateException("runtime roto") },
            logic = logic,
        )
        assertTrue(host.events.toString(), host.events.contains("discreet"))
        assertTrue(host.events.toString(), host.events.contains("stopSelf:5"))
    }

    @Test
    fun `dispatch survives a failing alert read on show by going discreet and stopping`() {
        val host = Host()
        val logic = ReminderAlertServiceLogic(host)
        ReminderStartDispatch.dispatch(
            startId = 6,
            readAction = { ReminderNotifications.ACTION_SHOW },
            readAlert = { throw IllegalStateException("extras rotos") },
            readKey = { null },
            runtime = { Runtime() },
            logic = logic,
        )
        assertTrue(host.events.toString(), host.events.contains("discreet"))
        assertTrue(host.events.toString(), host.events.contains("stopSelf:6"))
    }

    @Test
    fun `dispatch survives a failing key read on alarm by going discreet and stopping`() {
        val host = Host()
        val logic = ReminderAlertServiceLogic(host)
        ReminderStartDispatch.dispatch(
            startId = 7,
            readAction = { ReminderNotifications.ACTION_ALARM },
            readAlert = { null },
            readKey = { throw IllegalStateException("clave rota") },
            runtime = { Runtime() },
            logic = logic,
        )
        assertTrue(host.events.toString(), host.events.contains("discreet"))
        assertTrue(host.events.toString(), host.events.contains("stopSelf:7"))
    }
}
