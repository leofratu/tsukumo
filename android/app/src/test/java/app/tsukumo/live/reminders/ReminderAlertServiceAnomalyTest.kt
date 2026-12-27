package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderAlertServiceAnomalyTest {
    private class ServiceDouble : ReminderAlertServiceHost {
        val events = mutableListOf<String>()
        val notifications = mutableSetOf<Int>()
        var visible: List<ActiveAlert> = emptyList()
        var foregroundAlert: ActiveAlert? = null
        var latestStartId = 0
        var destroyed = false
        val timeouts = mutableListOf<Pair<Long, () -> Unit>>()
        var cancelledTimeouts = 0
        var failWakeOnce = false

        val logic = ReminderAlertServiceLogic(this)

        fun show(startId: Int, alert: ActiveAlert?) {
            latestStartId = startId
            logic.onShow(startId, alert)
        }

        fun alarm(startId: Int, key: ReminderKey?, runtime: ReminderAlarmRuntime) {
            latestStartId = startId
            logic.onAlarm(startId, key, runtime)
        }

        fun hide(startId: Int) {
            latestStartId = startId
            logic.onHide(startId)
        }

        fun unknown(startId: Int) {
            latestStartId = startId
            logic.onUnknown(startId)
        }

        override fun acquireWake(timeoutMs: Long) {
            events += "wake:$timeoutMs"
            if (failWakeOnce) {
                failWakeOnce = false
                throw IllegalStateException("wake roto")
            }
        }

        override fun releaseWake() {
            events += "release"
        }

        override fun startForegroundAlert(alert: ActiveAlert): Boolean {
            events += "fg:${alert.key.ocurrencia}"
            notifications -= ReminderAlertServiceLogic.DISCREET_NOTIFICATION_ID
            foregroundAlert = alert
            notifications += ReminderNotifications.notificationId(alert.key)
            return true
        }

        override fun startForegroundDiscreet() {
            events += "discreet"
            foregroundAlert?.let {
                notifications -= ReminderNotifications.notificationId(it.key)
            }
            foregroundAlert = null
            notifications += ReminderAlertServiceLogic.DISCREET_NOTIFICATION_ID
        }

        override fun postAlert(alert: ActiveAlert) {
            events += "post:${alert.key.ocurrencia}"
            notifications += ReminderNotifications.notificationId(alert.key)
        }

        override fun cancelAlert(key: ReminderKey) {
            events += "cancel:${key.ocurrencia}"
            notifications -= ReminderNotifications.notificationId(key)
        }

        override fun isNotificationActive(alert: ActiveAlert): Boolean =
            ReminderNotifications.notificationId(alert.key) in notifications

        override fun stopForeground() {
            events += "stopFg"
            foregroundAlert?.let {
                notifications -= ReminderNotifications.notificationId(it.key)
            }
            notifications -= ReminderAlertServiceLogic.DISCREET_NOTIFICATION_ID
            foregroundAlert = null
        }

        override fun stopSelfResult(startId: Int) {
            events += "stopSelf:$startId"
            if (startId == latestStartId) {
                events += "destroy"
                destroyed = true
                logic.onDestroy()
                notifications.clear()
            }
        }

        override fun scheduleTimeout(delayMs: Long, action: () -> Unit): () -> Unit {
            events += "timeout:$delayMs"
            val index = timeouts.size
            timeouts += delayMs to action
            return {
                events += "cancelTimeout:$index"
                cancelledTimeouts++
            }
        }

        override fun postToMain(action: () -> Unit) {
            action()
        }

        override fun visibleAlerts(): List<ActiveAlert> = visible
    }

    private fun alert(oc: String) = ActiveAlert(
        key = ReminderKey(oc, 100),
        tipo = ReminderType.ALARMA,
        texto = oc,
        quiet = false,
        startedAtMillis = 1_700_000_000_000,
    )

    private class WaitingRuntime : ReminderAlarmRuntime {
        var callback: ((List<ActiveAlert>) -> Unit)? = null
        var calls = 0
        override fun onLocalAlarm(key: ReminderKey, onResult: (List<ActiveAlert>) -> Unit) {
            calls++
            callback = onResult
        }

        override fun visibleAlerts(): List<ActiveAlert> = emptyList()
    }

    private fun assertNoDiscreet(host: ServiceDouble) {
        assertFalse(
            "quedó notificación discreta: ${host.notifications} eventos=${host.events}",
            ReminderAlertServiceLogic.DISCREET_NOTIFICATION_ID in host.notifications,
        )
    }

    @Test
    fun `B2 onUnknown keeps an active alert alive and hiding later stops it`() {
        val host = ServiceDouble()
        val active = alert("a")
        host.visible = listOf(active)
        host.show(1, active)
        host.events.clear()

        host.unknown(2)
        assertTrue(host.events.toString(), host.events.contains("fg:a"))
        assertFalse(host.events.toString(), host.events.contains("discreet"))
        assertFalse(host.events.toString(), host.events.any { it.startsWith("wake:") })
        assertFalse(host.events.toString(), host.events.contains("release"))
        assertFalse(host.events.toString(), host.events.any { it.startsWith("stopSelf") })
        assertFalse(host.destroyed)
        assertNoDiscreet(host)

        host.events.clear()
        host.hide(3)
        assertTrue(host.events.toString(), host.events.contains("stopSelf:3"))
        assertTrue(host.events.toString(), host.events.contains("destroy"))
        assertTrue(host.destroyed)
        assertTrue(host.notifications.isEmpty())
    }

    @Test
    fun `B2 onUnknown keeps a pending alarm awake until its engine result stops it`() {
        val host = ServiceDouble()
        val runtime = WaitingRuntime()
        host.alarm(1, ReminderKey("a", 100), runtime)
        host.events.clear()

        host.unknown(2)
        assertTrue(host.events.toString(), host.events.contains("discreet"))
        assertFalse(host.events.toString(), host.events.contains("stopFg"))
        assertFalse(host.events.toString(), host.events.contains("release"))
        assertFalse(host.events.toString(), host.events.any { it.startsWith("stopSelf") })
        assertFalse(host.destroyed)

        assertTrue(runtime.callback != null)
        runtime.callback!!(emptyList())
        assertTrue(host.events.toString(), host.events.contains("stopSelf:2"))
        assertTrue(host.events.toString(), host.events.contains("destroy"))
        assertTrue(host.destroyed)
        assertNoDiscreet(host)
    }

    @Test
    fun `B2 onUnknown keeps a pending alarm awake until the four second deadline stops it`() {
        val host = ServiceDouble()
        val runtime = WaitingRuntime()
        host.alarm(1, ReminderKey("a", 100), runtime)
        host.events.clear()

        host.unknown(2)
        assertEquals(1, host.timeouts.size)
        host.timeouts.single().second()
        assertTrue(host.events.toString(), host.events.contains("stopSelf:2"))
        assertTrue(host.events.toString(), host.events.contains("destroy"))
        assertTrue(host.destroyed)
        assertNoDiscreet(host)
    }

    @Test
    fun `B2 a null show keeps a pending alarm able to sound and never leaves discreet`() {
        val host = ServiceDouble()
        val runtime = WaitingRuntime()
        val next = alert("a")
        host.alarm(1, next.key, runtime)
        host.events.clear()

        host.show(2, null)
        assertTrue(host.events.toString(), host.events.contains("discreet"))
        assertFalse(host.events.toString(), host.events.any { it.startsWith("stopSelf") })
        assertFalse(host.events.toString(), host.events.contains("release"))
        assertFalse(host.destroyed)
        assertEquals(1, host.timeouts.size)

        host.visible = listOf(next)
        runtime.callback!!(listOf(next))
        assertTrue(host.events.toString(), host.events.contains("fg:a"))
        assertTrue(host.events.toString(), host.events.contains("cancelTimeout:0"))
        assertNoDiscreet(host)
        assertFalse(host.destroyed)

        host.events.clear()
        host.hide(3)
        assertTrue(host.events.toString(), host.events.contains("stopSelf:3"))
        assertTrue(host.destroyed)
    }

    @Test
    fun `B2 a null alarm keeps a pending alarm able to sound`() {
        val host = ServiceDouble()
        val first = WaitingRuntime()
        val next = alert("a")
        host.alarm(1, next.key, first)
        host.events.clear()

        host.alarm(2, null, WaitingRuntime())
        assertTrue(host.events.toString(), host.events.contains("discreet"))
        assertFalse(host.events.toString(), host.events.contains("stopFg"))
        assertFalse(host.events.toString(), host.events.contains("release"))
        assertFalse(host.events.toString(), host.events.any { it.startsWith("stopSelf") })
        assertFalse(host.destroyed)

        host.visible = listOf(next)
        first.callback!!(listOf(next))
        assertTrue(host.events.toString(), host.events.contains("fg:a"))
        assertTrue(host.events.toString(), host.events.contains("cancelTimeout:0"))
        assertNoDiscreet(host)
        assertFalse(host.destroyed)
    }

    @Test
    fun `B2 a null alarm or show keeps an active alert in foreground without stopping`() {
        for (nullShow in listOf(false, true)) {
            val host = ServiceDouble()
            val active = alert("a")
            host.visible = listOf(active)
            host.show(1, active)
            host.events.clear()
            if (nullShow) {
                host.show(2, null)
            } else {
                host.alarm(2, null, WaitingRuntime())
            }
            assertTrue(host.events.toString(), host.events.contains("fg:a"))
            assertFalse(host.events.toString(), host.events.contains("discreet"))
            assertFalse(host.events.toString(), host.events.any { it.startsWith("wake:") })
            assertFalse(host.events.toString(), host.events.contains("release"))
            assertFalse(host.events.toString(), host.events.any { it.startsWith("stopSelf") })
            assertFalse(host.destroyed)
            assertNoDiscreet(host)
        }
    }

    @Test
    fun `B2 an anomalous start with both active alert and pending alarm still stops on hide`() {
        val host = ServiceDouble()
        val active = alert("a")
        host.visible = listOf(active)
        host.show(1, active)
        val runtime = WaitingRuntime()
        host.alarm(2, ReminderKey("b", 100), runtime)
        host.events.clear()

        host.unknown(3)
        assertTrue(host.events.toString(), host.events.contains("fg:a"))
        assertFalse(host.events.toString(), host.events.contains("discreet"))
        assertFalse(host.events.toString(), host.events.any { it.startsWith("stopSelf") })

        host.timeouts.single().second()
        assertFalse(host.destroyed)
        assertTrue(host.events.toString(), host.events.contains("fg:a"))

        host.events.clear()
        host.hide(4)
        assertTrue(host.events.toString(), host.events.contains("stopSelf:4"))
        assertTrue(host.destroyed)
        assertNoDiscreet(host)
    }

    @Test
    fun `M14 dispatch catches a failure from the logic and falls back to unknown`() {
        val host = ServiceDouble()
        host.failWakeOnce = true
        ReminderStartDispatch.dispatch(
            startId = 5,
            readAction = { ReminderNotifications.ACTION_SHOW },
            readAlert = { alert("a") },
            readKey = { null },
            runtime = { WaitingRuntime() },
            logic = host.logic,
        )
        assertTrue(host.events.toString(), host.events.contains("discreet"))
        assertTrue(host.events.toString(), host.events.contains("stopSelf:5"))
    }
}
