package app.tsukumo.live.reminders

import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderAlertServiceHidePendingAlarmTest {
    private class H : ReminderAlertServiceHost {
        val log = mutableListOf<String>()
        var wake = false
        override fun acquireWake(timeoutMs: Long) { wake = true; log += "wake" }
        override fun releaseWake() { wake = false; log += "nowake" }
        override fun startForegroundAlert(alert: ActiveAlert): Boolean { log += "fg"; return true }
        override fun startForegroundDiscreet() { log += "fgd" }
        override fun postAlert(alert: ActiveAlert) { log += "post" }
        override fun cancelAlert(key: ReminderKey) {}
        override fun isNotificationActive(alert: ActiveAlert) = true
        override fun stopForeground() { log += "stopfg" }
        override fun stopSelfResult(startId: Int) { log += "stop$startId" }
        override fun scheduleTimeout(delayMs: Long, action: () -> Unit): () -> Unit = {}
        override fun postToMain(action: () -> Unit) = action()
        override fun visibleAlerts(): List<ActiveAlert> = emptyList()
    }

    /** H3: HIDE entre startForegroundService(ALARM) y su respuesta. */
    @Test fun `hide with an alarm pending still starts foreground for it`() {
        val h = H()
        val l = ReminderAlertServiceLogic(h)
        l.onShow(1, ActiveAlert(ReminderKey("a", 1), ReminderType.ALARMA, "a", false, 0))
        var cb: ((List<ActiveAlert>) -> Unit)? = null
        val rt = object : ReminderAlarmRuntime {
            override fun onLocalAlarm(key: ReminderKey, onResult: (List<ActiveAlert>) -> Unit) { cb = onResult }
        }
        l.onAlarm(2, ReminderKey("b", 2), rt)
        h.log.clear()
        l.onHide(3)
        println("H3 $${h.log} wake=${h.wake}")
        assertTrue("se detiene sin startForeground para el pedido 2: ${h.log}", h.log.any { it.startsWith("fg") })
    }
}
