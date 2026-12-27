package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderAlertServiceLogicTest {
    private class FakeHost : ReminderAlertServiceHost {
        val events = mutableListOf<String>()
        val notifications = mutableSetOf<Int>()
        var foregroundAlert: ActiveAlert? = null
        var visible: List<ActiveAlert> = emptyList()
        var promoteSucceeds = true
        val timeouts = mutableListOf<Pair<Long, () -> Unit>>()

        override fun acquireWake(timeoutMs: Long) {
            events += "wake:$timeoutMs"
        }

        override fun releaseWake() {
            events += "releaseWake"
        }

        override fun startForegroundAlert(alert: ActiveAlert): Boolean {
            events += "fg:${alert.key.ocurrencia}"
            if (!promoteSucceeds) return false
            foregroundAlert = alert
            notifications += ReminderNotifications.notificationId(alert.key)
            return true
        }

        override fun startForegroundDiscreet() {
            events += "discreet"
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
        }

        override fun stopSelfResult(startId: Int) {
            events += "stopSelf:$startId"
        }

        override fun scheduleTimeout(delayMs: Long, action: () -> Unit): () -> Unit {
            events += "schedule:$delayMs"
            timeouts += delayMs to action
            return { events += "cancelTimeout" }
        }

        override fun postToMain(action: () -> Unit) {
            action()
        }

        override fun visibleAlerts(): List<ActiveAlert> = visible
    }

    private fun alert(name: String, tipo: ReminderType = ReminderType.ALARMA) = ActiveAlert(
        key = ReminderKey(name, 100),
        tipo = tipo,
        texto = "texto $name",
        quiet = false,
        startedAtMillis = 1_700_000_000_000,
    )

    private class FakeRuntime(
        private val alerts: List<ActiveAlert>,
        private val throwOnAlarm: Boolean = false,
        private val respond: Boolean = true,
    ) : ReminderAlarmRuntime {
        var calls = 0
        var visible: List<ActiveAlert> = alerts
        override fun onLocalAlarm(key: ReminderKey, onResult: (List<ActiveAlert>) -> Unit) {
            calls++
            if (throwOnAlarm) throw IllegalStateException("motor roto")
            if (respond) onResult(visible)
        }

        override fun visibleAlerts(): List<ActiveAlert> = visible
    }

    @Test
    fun `N1 an invalid key reaches discreet foreground before stopping`() {
        val host = FakeHost()
        val logic = ReminderAlertServiceLogic(host)
        logic.onAlarm(7, null, FakeRuntime(emptyList()))
        assertFalse(host.events.toString(), host.events.any { it.startsWith("post:") })
        val discreet = host.events.indexOf("discreet")
        val stop = host.events.indexOf("stopSelf:7")
        assertTrue("eventos=${host.events}", discreet >= 0 && stop > discreet)
        assertTrue(host.events.contains("releaseWake"))
    }

    @Test
    fun `N1 a failing engine publishes discreet and stops without a stale alert`() {
        val host = FakeHost()
        val logic = ReminderAlertServiceLogic(host)
        val runtime = FakeRuntime(emptyList(), throwOnAlarm = true)
        logic.onAlarm(3, ReminderKey("a", 100), runtime)
        assertEquals(1, runtime.calls)
        assertTrue(host.events.toString(), host.events.contains("discreet"))
        assertTrue(host.events.contains("releaseWake"))
        assertTrue(host.events.contains("stopSelf:3"))
        assertFalse(host.events.any { it.startsWith("fg:") })
    }

    @Test
    fun `N1 an alarm with no resulting alert starts discreet foreground and stops`() {
        val host = FakeHost()
        val logic = ReminderAlertServiceLogic(host)
        logic.onAlarm(4, ReminderKey("a", 100), FakeRuntime(emptyList()))
        assertTrue(host.events.toString(), host.events.contains("discreet"))
        assertTrue(host.events.contains("stopSelf:4"))
        assertFalse(host.events.any { it.startsWith("post:") })
    }

    @Test
    fun `N1 no answer from the engine publishes discreet at the deadline and stops`() {
        val host = FakeHost()
        val logic = ReminderAlertServiceLogic(host)
        logic.onAlarm(5, ReminderKey("a", 100), FakeRuntime(emptyList(), respond = false))
        assertTrue(host.events.toString(), host.events.contains("schedule:4000"))
        val timeout = host.timeouts.single().second
        timeout()
        val discreet = host.events.indexOf("discreet")
        val stop = host.events.indexOf("stopSelf:5")
        assertTrue("eventos=${host.events}", discreet >= 0 && stop > discreet)
        assertEquals(1, host.events.count { it == "discreet" })
    }

    @Test
    fun `N1 an alarm result promotes the alert to foreground instead of a discreet notification`() {
        val host = FakeHost()
        val logic = ReminderAlertServiceLogic(host)
        val a = alert("a")
        logic.onAlarm(6, a.key, FakeRuntime(listOf(a)))
        host.visible = listOf(a)
        assertTrue(host.events.toString(), host.events.contains("fg:a"))
        assertFalse(host.events.contains("discreet"))
        assertEquals(a, host.foregroundAlert)
        assertTrue(host.events.contains("cancelTimeout"))
    }

    @Test
    fun `R10 the wakelock is acquired before delivering and lasts until sound starts`() {
        val host = FakeHost()
        val logic = ReminderAlertServiceLogic(host)
        val a = alert("a")
        logic.onAlarm(8, a.key, FakeRuntime(listOf(a)))
        assertTrue(host.events.toString(), host.events.first().startsWith("wake:"))
        val preWake = host.events.first().removePrefix("wake:").toLong()
        assertEquals(ReminderAlertServiceLogic.PRE_SOUND_WAKE_LOCK_TIMEOUT_MS, preWake)
        assertTrue(
            host.events.contains("wake:${ReminderAlertServiceLogic.WAKE_LOCK_TIMEOUT_MS}"),
        )
        assertFalse(host.events.contains("releaseWake"))
        assertTrue(preWake >= ReminderAlertServiceLogic.ALARM_RESULT_TIMEOUT_MS)
        assertTrue(preWake <= 60_000L)
    }

    @Test
    fun `R10 a timeout does not release the pre sound wakelock before its cap`() {
        val host = FakeHost()
        val logic = ReminderAlertServiceLogic(host)
        logic.onAlarm(9, ReminderKey("a", 100), FakeRuntime(emptyList(), respond = false))
        host.timeouts.single().second()
        assertTrue(host.events.toString(), host.events.contains("discreet"))
        assertTrue(host.events.contains("stopSelf:9"))
        assertFalse("soltar el wake antes de sonar: ${host.events}", host.events.contains("releaseWake"))
        logic.onDestroy()
        assertFalse(host.events.contains("releaseWake"))
    }

    @Test
    fun `R10 no alert releases the pre sound wakelock after deciding there is nothing to sound`() {
        val host = FakeHost()
        val logic = ReminderAlertServiceLogic(host)
        logic.onAlarm(10, ReminderKey("a", 100), FakeRuntime(emptyList()))
        assertTrue(host.events.toString(), host.events.contains("releaseWake"))
        assertTrue(host.events.contains("discreet"))
    }

    @Test
    fun `N13 a second visible alert keeps the first notification and its buttons`() {
        val host = FakeHost()
        val logic = ReminderAlertServiceLogic(host)
        val first = alert("a")
        val second = alert("b")
        host.visible = listOf(first, second)
        logic.onShow(1, first)
        host.events.clear()
        logic.onShow(2, second)
        assertTrue(host.events.toString(), host.events.contains("fg:a"))
        assertTrue(host.events.contains("post:b"))
        assertFalse(host.events.any { it.startsWith("cancel:") })
        assertTrue(host.notifications.contains(ReminderNotifications.notificationId(first.key)))
        assertTrue(host.notifications.contains(ReminderNotifications.notificationId(second.key)))
        assertEquals(first, host.foregroundAlert)
    }

    @Test
    fun `R5 attending the foreground alert promotes the remaining one before cancelling the old`() {
        val host = FakeHost()
        val logic = ReminderAlertServiceLogic(host)
        val first = alert("a")
        val second = alert("b")
        host.visible = listOf(first, second)
        logic.onShow(1, first)
        logic.onShow(2, second)
        // El aviso de primer plano no se dejó quitar con cancelAlert: sigue
        // activo cuando el runtime publica solo el segundo.
        host.visible = listOf(second)
        host.events.clear()
        logic.onShow(3, second)
        val promote = host.events.indexOf("fg:b")
        val cancel = host.events.indexOf("cancel:a")
        assertTrue("eventos=${host.events}", promote >= 0 && cancel > promote)
        assertFalse(host.events.contains("stopFg"))
        assertFalse(host.events.contains("discreet"))
        assertEquals(second, host.foregroundAlert)
        assertTrue(host.notifications.contains(ReminderNotifications.notificationId(second.key)))
    }

    @Test
    fun `a discreet stop never replaces the notification of an active visible alert`() {
        val host = FakeHost()
        val logic = ReminderAlertServiceLogic(host)
        val active = alert("a")
        host.visible = listOf(active)
        logic.onShow(1, active)
        host.events.clear()
        logic.onAlarm(2, ReminderKey("b", 100), FakeRuntime(emptyList()))
        assertTrue(host.events.toString(), host.events.contains("fg:a"))
        assertFalse(host.events.contains("discreet"))
        assertFalse(host.events.contains("stopSelf:2"))
        assertEquals(active, host.foregroundAlert)
    }

    private class LateRuntime : ReminderAlarmRuntime {
        var callback: ((List<ActiveAlert>) -> Unit)? = null
        override fun onLocalAlarm(key: ReminderKey, onResult: (List<ActiveAlert>) -> Unit) {
            callback = onResult
        }
    }

    @Test
    fun `C7 a late result from a superseded alarm does not affect the new one or the wakelock`() {
        val host = FakeHost()
        val logic = ReminderAlertServiceLogic(host)
        val a = alert("a")
        val b = alert("b")
        val first = LateRuntime()
        logic.onAlarm(1, a.key, first)
        val firstCallback = first.callback!!
        val second = LateRuntime()
        logic.onAlarm(2, b.key, second)
        assertTrue(host.events.toString(), host.events.contains("cancelTimeout"))
        host.visible = listOf(b)
        host.events.clear()

        firstCallback(listOf(a))
        host.timeouts.first().second()
        assertTrue("un resultado tardío tocó el aviso: ${host.events}", host.events.isEmpty())

        second.callback!!(listOf(b))
        assertTrue(host.events.toString(), host.events.contains("fg:b"))
        assertEquals(b, host.foregroundAlert)
    }

    @Test
    fun `H3 onHide with a pending alarm hides the old alert and lets the pending alarm sound`() {
        val host = FakeHost()
        val logic = ReminderAlertServiceLogic(host)
        val a = alert("a")
        val runtime = LateRuntime()
        logic.onAlarm(5, a.key, runtime)
        val callback = runtime.callback!!
        host.events.clear()
        logic.onHide(6)
        assertTrue(host.events.toString(), host.events.contains("discreet"))
        assertFalse("soltar el primer plano con una alarma pendiente: ${host.events}", host.events.contains("stopFg"))
        assertFalse(host.events.contains("stopSelf:6"))
        assertFalse(host.events.contains("releaseWake"))
        host.events.clear()

        host.visible = listOf(a)
        callback(listOf(a))
        assertTrue("la alarma pendiente no sonó: ${host.events}", host.events.contains("fg:a"))
        assertEquals(a, host.foregroundAlert)
    }

    @Test
    fun `D4 onHide keeps the foreground while an alarm is pending and stops when nothing remains`() {
        val host = FakeHost()
        val logic = ReminderAlertServiceLogic(host)
        val pending = alert("p")
        val runtime = LateRuntime()
        logic.onAlarm(5, pending.key, runtime)
        host.events.clear()
        logic.onHide(6)
        assertTrue(host.events.toString(), host.events.contains("discreet"))
        assertFalse(host.events.toString(), host.events.contains("stopFg"))
        assertFalse(host.events.toString(), host.events.contains("stopSelf:6"))
        assertFalse(host.events.toString(), host.events.contains("releaseWake"))
        host.events.clear()

        runtime.callback!!(emptyList())
        assertTrue(host.events.toString(), host.events.contains("stopFg"))
        assertTrue(host.events.toString(), host.events.contains("stopSelf:6"))
        assertTrue(host.events.toString(), host.events.contains("releaseWake"))
    }

    @Test
    fun `n18 onHide updates the startId used when the pending alarm times out`() {
        val host = FakeHost()
        val logic = ReminderAlertServiceLogic(host)
        logic.onAlarm(5, ReminderKey("a", 100), LateRuntime())
        logic.onHide(6)
        host.events.clear()
        host.timeouts.single().second()
        assertTrue(host.events.toString(), host.events.contains("stopSelf:6"))
        assertFalse(host.events.toString(), host.events.contains("stopSelf:5"))
    }

    @Test
    fun `n19 the pending alarm deadline stops with the latest service startId`() {
        val host = FakeHost()
        val logic = ReminderAlertServiceLogic(host)
        val a = alert("a")
        logic.onAlarm(5, ReminderKey("p", 100), LateRuntime())
        logic.onShow(6, a)
        host.events.clear()
        host.timeouts.single().second()
        assertTrue(host.events.toString(), host.events.contains("stopSelf:6"))
        assertFalse(host.events.toString(), host.events.contains("stopSelf:5"))
    }

    @Test
    fun `n20 an alarm without result stops with the latest service startId`() {
        val host = FakeHost()
        val logic = ReminderAlertServiceLogic(host)
        val runtime = LateRuntime()
        logic.onAlarm(5, ReminderKey("p", 100), runtime)
        logic.onHide(6)
        host.events.clear()
        runtime.callback!!(emptyList())
        assertTrue(host.events.toString(), host.events.contains("stopSelf:6"))
        assertFalse(host.events.toString(), host.events.contains("stopSelf:5"))
    }

    @Test
    fun `H3 hiding while an alarm is pending never stops the service and that alarm sounds`() {
        val host = FakeHost()
        val logic = ReminderAlertServiceLogic(host)
        val a = alert("a")
        val b = alert("b")
        logic.onShow(1, a)
        val runtime = LateRuntime()
        logic.onAlarm(2, b.key, runtime)
        host.visible = listOf(b)
        host.events.clear()
        logic.onHide(3)
        assertTrue(
            "no hubo primer plano: ${host.events}",
            host.events.any { it.startsWith("fg") || it == "discreet" },
        )
        assertFalse("detuvo el servicio con la alarma pendiente: ${host.events}", host.events.any { it.startsWith("stopSelf") })
        host.events.clear()
        runtime.callback!!(listOf(b))
        assertTrue("la alarma pendiente no sonó: ${host.events}", host.events.contains("fg:b"))
        assertEquals(b, host.foregroundAlert)
    }

    @Test
    fun `mutation without foreground the alert is still published`() {
        val host = FakeHost()
        host.promoteSucceeds = false
        val logic = ReminderAlertServiceLogic(host)
        val a = alert("a")
        host.visible = listOf(a)
        logic.onShow(1, a)
        assertTrue(host.events.toString(), host.events.contains("post:a"))
        assertTrue(
            host.notifications.contains(ReminderNotifications.notificationId(a.key)),
        )
    }

    @Test
    fun `R9 a failing notification build still reaches startForeground and retries the alert`() {
        val started = mutableListOf<String>()
        var fallbackPosted = 0
        val errors = mutableListOf<String>()
        val promoted = ReminderForegroundStart.promote(
            build = { throw IllegalStateException("canal roto") },
            buildFallback = { "simple" },
            start = { started.add(it) },
            onFallback = { fallbackPosted++ },
            onError = { errors += it.message ?: it.javaClass.name },
        )
        assertTrue(promoted)
        assertEquals(listOf("simple"), started)
        assertEquals(1, fallbackPosted)
        assertEquals(listOf("canal roto"), errors)
    }

    @Test
    fun `R9 a denial after the system received startForeground reports failure`() {
        val started = mutableListOf<String>()
        val promoted = ReminderForegroundStart.promote(
            build = { "aviso" },
            buildFallback = { "simple" },
            start = {
                started.add(it)
                throw IllegalStateException("denegado")
            },
            onError = {},
        )
        assertFalse(promoted)
        assertEquals(listOf("aviso"), started)
    }

    @Test
    fun `R9 a fallback that cannot be built does not claim foreground`() {
        val started = mutableListOf<String>()
        val promoted = ReminderForegroundStart.promote(
            build = { throw IllegalStateException("rica") },
            buildFallback = { throw IllegalStateException("simple") },
            start = { started.add(it) },
            onError = {},
        )
        assertFalse(promoted)
        assertTrue(started.isEmpty())
    }
    @Test
    fun `R8-5 promote reports true on the happy path without fallback`() {
        val started = mutableListOf<String>()
        var fallback = 0
        val promoted = ReminderForegroundStart.promote(
            build = { "rica" },
            buildFallback = { "simple" },
            start = { started += it },
            onFallback = { fallback++ },
        )
        assertTrue(promoted)
        assertEquals(listOf("rica"), started)
        assertEquals(0, fallback)
    }

    @Test
    fun `R8-5 a denied fallback start reports false and does not publish the alert`() {
        val started = mutableListOf<String>()
        var fallback = 0
        val promoted = ReminderForegroundStart.promote(
            build = { throw IllegalStateException("rica") },
            buildFallback = { "simple" },
            start = {
                started += it
                throw IllegalStateException("denegado")
            },
            onFallback = { fallback++ },
        )
        assertFalse(promoted)
        assertEquals(listOf("simple"), started)
        assertEquals(0, fallback)
    }

    @Test
    fun `R8-5 a failing fallback alert still reports foreground started`() {
        val started = mutableListOf<String>()
        val promoted = ReminderForegroundStart.promote(
            build = { throw IllegalStateException("rica") },
            buildFallback = { "simple" },
            start = { started += it },
            onFallback = { throw IllegalStateException("no se pudo publicar") },
        )
        assertTrue(promoted)
        assertEquals(listOf("simple"), started)
    }
}

