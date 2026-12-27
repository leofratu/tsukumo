package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Camino receptor → servicio → runtime → motor con el ReminderEngine real y
 * dobles solo en los bordes Android. Sin búsquedas de texto en el código.
 */
class ReminderWiringTest {
    private class Fixture(
        state: ReminderState = ReminderState(),
        conversation: () -> Boolean = { false },
        onAlerts: ((List<ActiveAlert>) -> Unit)? = null,
    ) {
        val store = TestStore(state)
        val clock = TestClock(TEST_BASE_NOW)
        val elapsed = TestElapsed(0)
        val alarms = TestAlarms()
        val player = TestPlayer()
        val callbacks = mutableListOf<List<ActiveAlert>>()
        val engine: ReminderEngine

        init {
            clock.linkedElapsed = elapsed
            engine = ReminderEngine(
                store = store,
                clock = { clock.now },
                elapsedClock = { elapsed.now },
                alarms = alarms,
                player = player,
                conversationActive = conversation,
                onAlertsChanged = {
                    callbacks += it
                    onAlerts?.invoke(it)
                },
            )
        }

        fun apply(servidor: Long = TEST_BASE_SERVER, vararg reminders: RemoteReminder) {
            engine.applyPoll(
                engine.beginPoll(),
                RemindersFetch.Ok(ReminderSnapshot(servidor, reminders.toList())),
            )
        }
    }

    private class RecordingHost : ReminderAlertServiceHost {
        val events = mutableListOf<String>()
        val notifications = mutableSetOf<Int>()
        var foregroundAlert: ActiveAlert? = null
        var visible: List<ActiveAlert> = emptyList()
        val timeouts = mutableListOf<Pair<Long, () -> Unit>>()

        override fun acquireWake(timeoutMs: Long) {
            events += "wake:$timeoutMs"
        }

        override fun releaseWake() {
            events += "releaseWake"
        }

        override fun startForegroundAlert(alert: ActiveAlert): Boolean {
            events += "fg:${alert.key.ocurrencia}"
            foregroundAlert = alert
            notifications += ReminderNotifications.notificationId(alert.key)
            return true
        }

        override fun startForegroundDiscreet() {
            events += "discreet"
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
            timeouts += delayMs to action
            return {}
        }

        override fun postToMain(action: () -> Unit) {
            action()
        }

        override fun visibleAlerts(): List<ActiveAlert> = visible
    }

    private fun runtimeCore(
        fixture: Fixture,
        published: MutableList<String> = mutableListOf(),
        ticks: IntArray = intArrayOf(0),
        drains: IntArray = intArrayOf(0),
        onPost: (ActiveAlert) -> Unit = { published += "post:${it.key.ocurrencia}" },
        onCancel: (ReminderKey) -> Unit = { published += "cancel:${it.ocurrencia}" },
        onShow: (ActiveAlert) -> Unit = { published += "show:${it.key.ocurrencia}" },
        onHide: () -> Unit = { published += "hide" },
        onBroadcast: (ActiveAlert?) -> Unit = { published += "bc:${it?.key?.ocurrencia}" },
    ): Pair<ReminderRuntimeCore, ReminderAlertPublisher> {
        val publisher = ReminderAlertPublisher(
            postAlert = onPost,
            cancelAlert = onCancel,
            showService = onShow,
            hideService = onHide,
            broadcastAlert = onBroadcast,
        )
        val core = ReminderRuntimeCore(
            ensureEngine = { fixture.engine },
            getSync = { null },
            publisher = publisher,
            scheduleTick = { ticks[0]++ },
            requestDrain = { drains[0]++ },
            dispatch = { it() },
        )
        return core to publisher
    }

    @Test
    fun `the alarm receiver goes through service logic and runtime to the real engine`() {
        val f = Fixture()
        val r = testRemote("a", ReminderType.ALARMA, "despertar", vencimiento = TEST_BASE_SERVER + 60)
        f.apply(TEST_BASE_SERVER, r)
        f.clock.advance(60_000)
        val host = RecordingHost()
        val logic = ReminderAlertServiceLogic(host)
        val runtime = object : ReminderAlarmRuntime {
            override fun onLocalAlarm(key: ReminderKey, onResult: (List<ActiveAlert>) -> Unit) {
                f.engine.onLocalAlarm(key)
                onResult(f.engine.visibleAlerts())
            }

            override fun visibleAlerts(): List<ActiveAlert> = f.engine.visibleAlerts()
        }
        assertEquals(ReminderReceiverLogic.ACTION_ALARM, ReminderNotifications.ACTION_ALARM)
        ReminderReceiverLogic.onAlarmAction(ReminderReceiverLogic.ACTION_ALARM, r.key) { key ->
            logic.onAlarm(1, key, runtime)
        }
        assertEquals(listOf(r.key), f.player.played.map { it.key })
        host.visible = f.engine.visibleAlerts()
        assertEquals(r.key, host.foregroundAlert?.key)
        assertTrue(host.events.toString(), host.events.any { it.startsWith("fg:a") })
        assertFalse(host.events.contains("discreet"))
    }

    @Test
    fun `the time change receiver reanchors the real engine through the runtime core`() {
        val f = Fixture()
        val r = testRemote("r", ReminderType.ALARMA, "despertar", vencimiento = TEST_BASE_SERVER + 600)
        f.apply(TEST_BASE_SERVER, r)
        val (core, _) = runtimeCore(f)
        f.clock.jump(300_000)
        ReminderReceiverLogic.onTimeChanged(ReminderReceiverLogic.ACTION_TIME_SET) {
            core.onTimeChanged()
        }
        assertEquals(TEST_BASE_NOW + 900_000, f.alarms.scheduled[r.key])

        f.clock.jump(-600_000)
        ReminderReceiverLogic.onTimeChanged(ReminderReceiverLogic.ACTION_TIMEZONE_CHANGED) {
            core.onTimeChanged()
        }
        assertEquals(TEST_BASE_NOW + 300_000, f.alarms.scheduled[r.key])

        ReminderReceiverLogic.onTimeChanged("otra.accion") { core.onTimeChanged() }
        assertEquals(TEST_BASE_NOW + 300_000, f.alarms.scheduled[r.key])
    }

    @Test
    fun `WakeWordService wiring starts polling sends Oye Jarvis and clears conversation`() {
        val f = Fixture(conversation = { true })
        val (core, _) = runtimeCore(f)
        var started = 0
        var stopped = 0
        var idle = 0
        val wiring = WakeWordReminderWiring(
            startPolling = { started++ },
            wakeWordDetected = { core.onWakeWordDetected() },
            conversationIdle = {
                idle++
                core.onConversationIdle()
            },
            stopPolling = { stopped++ },
        )
        wiring.onServiceCreated()
        assertEquals(1, started)

        val a = testRemote(
            "a",
            ReminderType.ALARMA,
            "despertar",
            vencimiento = TEST_BASE_SERVER - 1,
            estado = ReminderStatus.SONANDO,
        )
        f.apply(TEST_BASE_SERVER, a)
        assertEquals(listOf(a.key), f.player.played.map { it.key })
        assertTrue(f.engine.activeAlert()!!.quiet)

        wiring.onWakeWordDetected()
        assertEquals(1, f.player.stops)
        assertEquals(ReminderActionType.VISTO, f.store.state.pendingActions.single().type)

        val b = testRemote(
            "b",
            ReminderType.ALARMA,
            "otra",
            vencimiento = TEST_BASE_SERVER - 1,
            estado = ReminderStatus.SONANDO,
        )
        f.apply(TEST_BASE_SERVER, b)
        assertTrue(f.engine.activeAlert()!!.quiet)
        wiring.onConversationOutcome(keepsConversationOpen = false)
        assertEquals(1, idle)
        assertFalse(f.engine.activeAlert()!!.quiet)

        wiring.onConversationOutcome(keepsConversationOpen = true)
        assertEquals(1, idle)
        wiring.onConversationEnded()
        assertEquals(2, idle)

        wiring.onServiceDestroyed()
        assertEquals(1, stopped)
    }

    @Test
    fun `the runtime publishes every visible alert with its own notification and removes only the attended`() {
        val published = mutableListOf<String>()
        var fixtureRef: Fixture? = null
        val publisher = ReminderAlertPublisher(
            postAlert = { published += "post:${it.key.ocurrencia}" },
            cancelAlert = { published += "cancel:${it.ocurrencia}" },
            showService = { published += "show:${it.key.ocurrencia}" },
            hideService = { published += "hide" },
            broadcastAlert = { published += "bc:${it?.key?.ocurrencia}" },
        )
        lateinit var core: ReminderRuntimeCore
        val f = Fixture(onAlerts = { alerts -> core.onEngineAlertsChanged(alerts) })
        fixtureRef = f
        core = ReminderRuntimeCore(
            ensureEngine = { fixtureRef!!.engine },
            getSync = { null },
            publisher = publisher,
            scheduleTick = {},
            requestDrain = {},
            dispatch = { it() },
        )
        val a = testRemote(
            "a",
            ReminderType.ALARMA,
            "uno",
            vencimiento = TEST_BASE_SERVER - 1,
            estado = ReminderStatus.SONANDO,
        )
        val b = testRemote(
            "b",
            ReminderType.ALARMA,
            "dos",
            vencimiento = TEST_BASE_SERVER - 1,
            estado = ReminderStatus.SONANDO,
        )
        f.apply(TEST_BASE_SERVER, a, b)
        assertTrue(published.toString(), published.contains("post:a"))
        assertTrue(published.contains("show:a"))
        assertTrue(published.contains("bc:a"))
        assertFalse(published.contains("post:b"))

        published.clear()
        core.userAction(a.key, ReminderActionType.VISTO)
        assertEquals(listOf(a.key, b.key), f.player.played.map { it.key })
        assertTrue(published.toString(), published.contains("post:b"))
        assertTrue(published.contains("cancel:a"))
        assertTrue(published.contains("show:b"))
        assertTrue(published.contains("bc:b"))

        published.clear()
        f.apply(TEST_BASE_SERVER)
        assertTrue(published.toString(), published.contains("cancel:b"))
        assertTrue(published.contains("hide"))
        assertTrue(published.contains("bc:null"))
    }

    @Test
    fun `without listening the runtime quick checks Core and still delivers the alarm to the engine`() {
        val f = Fixture()
        val r = testRemote("r", ReminderType.ALARMA, "despertar", vencimiento = TEST_BASE_SERVER + 60)
        f.apply(TEST_BASE_SERVER, r)
        f.clock.advance(60_000)
        var quick = 0
        val delivery = ReminderAlarmDelivery(
            quickCheck = {
                quick++
                f.engine.applyPoll(
                    f.engine.beginPoll(),
                    RemindersFetch.Ok(ReminderSnapshot(TEST_BASE_SERVER + 60, emptyList())),
                )
            },
            deliver = { key, onResult ->
                f.engine.onLocalAlarm(key)
                onResult(f.engine.visibleAlerts())
            },
        )
        delivery.onLocalAlarm(false, r.key) {}
        assertEquals(1, quick)
        assertTrue("Core canceló y la consulta corta lo respetó", f.player.played.isEmpty())

        val g = Fixture()
        val s = testRemote("s", ReminderType.ALARMA, "despertar", vencimiento = TEST_BASE_SERVER + 60)
        g.apply(TEST_BASE_SERVER, s)
        g.clock.advance(60_000)
        var quick2 = 0
        val delivery2 = ReminderAlarmDelivery(
            quickCheck = { quick2++ },
            deliver = { key, onResult ->
                g.engine.onLocalAlarm(key)
                onResult(g.engine.visibleAlerts())
            },
        )
        delivery2.onLocalAlarm(true, s.key) {}
        assertEquals(0, quick2)
        assertEquals(listOf(s.key), g.player.played.map { it.key })

        val h = Fixture()
        val t = testRemote("t", ReminderType.ALARMA, "despertar", vencimiento = TEST_BASE_SERVER + 60)
        h.apply(TEST_BASE_SERVER, t)
        h.clock.advance(60_000)
        var quick3 = 0
        val delivery3 = ReminderAlarmDelivery(
            quickCheck = { quick3++ },
            deliver = { key, onResult ->
                h.engine.onLocalAlarm(key)
                onResult(h.engine.visibleAlerts())
            },
        )
        delivery3.onLocalAlarm(false, t.key) {}
        assertEquals(1, quick3)
        assertEquals(listOf(t.key), h.player.played.map { it.key })
    }

    @Test
    fun `a notification button reaches the real engine through the receiver logic and runtime core`() {
        val f = Fixture()
        val a = testRemote(
            "a",
            ReminderType.ALARMA,
            "despertar",
            vencimiento = TEST_BASE_SERVER - 1,
            estado = ReminderStatus.SONANDO,
        )
        f.apply(TEST_BASE_SERVER, a)
        assertEquals(1, f.player.played.size)
        val (core, _) = runtimeCore(f)
        assertEquals(ReminderReceiverLogic.ACTION_VISTO, ReminderNotifications.ACTION_VISTO)
        ReminderReceiverLogic.onAction(ReminderReceiverLogic.ACTION_VISTO, a.key) { key, type ->
            core.userAction(key, type)
        }
        assertEquals(1, f.player.stops)
        assertNull(f.engine.activeAlert())
        assertEquals(ReminderActionType.VISTO, f.store.state.pendingActions.single().type)

        val g = Fixture()
        val b = testRemote(
            "b",
            ReminderType.ALARMA,
            "despertar",
            vencimiento = TEST_BASE_SERVER - 1,
            estado = ReminderStatus.SONANDO,
        )
        g.apply(TEST_BASE_SERVER, b)
        val (core2, _) = runtimeCore(g)
        assertEquals(ReminderReceiverLogic.ACTION_POSPONER, ReminderNotifications.ACTION_POSPONER)
        ReminderReceiverLogic.onAction(ReminderReceiverLogic.ACTION_POSPONER, b.key) { key, type ->
            core2.userAction(key, type)
        }
        assertEquals(ReminderActionType.POSPONER, g.store.state.pendingActions.single().type)
        assertEquals(EntryPhase.SCHEDULED, g.store.state.entries.single().phase)
        assertTrue(g.alarms.scheduled.isNotEmpty())
    }

    @Test
    fun `a failed posponer is dropped when listo is already pending`() {
        val f = Fixture()
        val a = testRemote(
            "a",
            ReminderType.ALARMA,
            "despertar",
            vencimiento = TEST_BASE_SERVER - 1,
            estado = ReminderStatus.SONANDO,
        )
        f.apply(TEST_BASE_SERVER, a)
        f.engine.userAction(a.key, ReminderActionType.POSPONER, 10)
        val posponer = f.engine.takeRunnableActions().single()
        f.engine.userAction(a.key, ReminderActionType.VISTO)
        f.engine.onActionOutcome(posponer, ReminderActionOutcome.Retry)
        assertEquals(
            listOf(ReminderActionType.VISTO),
            f.store.state.pendingActions.map { it.type },
        )
        assertEquals(ReminderActionType.VISTO, f.engine.takeRunnableActions().single().type)
    }

    @Test
    fun `the runtime delivers the local alarm to the real engine`() {
        val f = Fixture()
        val r = testRemote("r", ReminderType.ALARMA, "despertar", vencimiento = TEST_BASE_SERVER + 60)
        f.apply(TEST_BASE_SERVER, r)
        f.clock.advance(60_000)
        val (core, _) = runtimeCore(f)
        val delivered = mutableListOf<List<ActiveAlert>>()
        core.deliverLocalAlarm(r.key) { delivered += it }
        assertEquals(listOf(r.key), f.player.played.map { it.key })
        assertEquals(listOf(r.key), delivered.single().map { it.key })
    }

    @Test
    fun `the engine publishes new alerts from a local alarm and from a poll`() {
        val published = mutableListOf<String>()
        val publisher = ReminderAlertPublisher(
            postAlert = { published += "post:${it.key.ocurrencia}" },
            cancelAlert = { published += "cancel:${it.ocurrencia}" },
            showService = { published += "show:${it.key.ocurrencia}" },
            hideService = { published += "hide" },
            broadcastAlert = { published += "bc:${it?.key?.ocurrencia}" },
        )
        lateinit var core: ReminderRuntimeCore
        val f = Fixture(onAlerts = { core.onEngineAlertsChanged(it) })
        core = ReminderRuntimeCore(
            ensureEngine = { f.engine },
            getSync = { null },
            publisher = publisher,
            scheduleTick = {},
            requestDrain = {},
            dispatch = { it() },
        )
        val r = testRemote("r", ReminderType.ALARMA, "despertar", vencimiento = TEST_BASE_SERVER + 60)
        f.apply(TEST_BASE_SERVER, r)
        published.clear()
        f.clock.advance(60_000)
        f.engine.onLocalAlarm(r.key)
        assertTrue("local=${published}", published.contains("post:r"))
        assertTrue("local=${published}", published.contains("show:r"))
        assertTrue("local=${published}", published.contains("bc:r"))

        val g = Fixture(onAlerts = { core.onEngineAlertsChanged(it) })
        core = ReminderRuntimeCore(
            ensureEngine = { g.engine },
            getSync = { null },
            publisher = publisher,
            scheduleTick = {},
            requestDrain = {},
            dispatch = { it() },
        )
        published.clear()
        val s = testRemote(
            "s",
            ReminderType.ALARMA,
            "despertar",
            vencimiento = TEST_BASE_SERVER - 1,
            estado = ReminderStatus.SONANDO,
        )
        g.apply(TEST_BASE_SERVER, s)
        assertTrue("poll=${published}", published.contains("post:s"))
        assertTrue("poll=${published}", published.contains("show:s"))
        assertTrue("poll=${published}", published.contains("bc:s"))
    }

    @Test
    fun `the internal tick scheduler runs even with listening stopped`() {
        val scheduler = ReminderTickScheduler()
        val posted = mutableListOf<Long>()
        scheduler.scheduleTick(30_000L, isListening = false) { posted += it }
        scheduler.scheduleTick(0L, isListening = false) { posted += it }
        scheduler.scheduleTick(null, isListening = true) { posted += it }
        assertEquals(listOf(30_000L, 5_000L), posted)
    }

    @Test
    fun `Core listing an occurrence with pending posponer keeps a single entry`() {
        val f = Fixture()
        val a = testRemote(
            "a",
            ReminderType.ALARMA,
            "despertar",
            vencimiento = TEST_BASE_SERVER - 1,
            estado = ReminderStatus.SONANDO,
        )
        f.apply(TEST_BASE_SERVER, a)
        f.engine.userAction(a.key, ReminderActionType.POSPONER, 10)
        val local = f.store.state.entries.single()
        f.clock.advance(1_000)
        val fromCore = testRemote(
            "a",
            ReminderType.ALARMA,
            "despertar",
            vencimiento = local.vencimiento,
            estado = ReminderStatus.PENDIENTE,
        )
        f.apply(TEST_BASE_SERVER + 1, fromCore)
        assertEquals(1, f.store.state.entries.size)
        assertEquals(local.key, f.store.state.entries.single().key)
    }

    @Test
    fun `a done occurrence with a pending posponer is not revived by the Core list`() {
        val key = ReminderKey("a", TEST_BASE_SERVER + 60)
        val state = ReminderState(
            entries = listOf(
                ReminderEntry(
                    ocurrencia = "a",
                    tipo = ReminderType.ALARMA,
                    texto = "despertar",
                    vencimiento = key.vencimiento,
                    triggerAtMillis = TEST_BASE_NOW + 60_000,
                    phase = EntryPhase.DONE,
                    endedAtMillis = TEST_BASE_NOW,
                ),
            ),
            pendingActions = listOf(
                PendingAction(
                    key = key,
                    type = ReminderActionType.POSPONER,
                    minutos = 10,
                    queuedAtMillis = TEST_BASE_NOW,
                ),
            ),
        )
        val f = Fixture(state = state)
        val newer = testRemote(
            "a",
            ReminderType.ALARMA,
            "despertar",
            vencimiento = TEST_BASE_SERVER + 120,
            estado = ReminderStatus.PENDIENTE,
        )
        f.apply(TEST_BASE_SERVER, newer)
        assertTrue(f.alarms.scheduled.isEmpty())
        assertEquals(EntryPhase.DONE, f.store.state.entries.single().phase)
        assertTrue(f.player.played.isEmpty())
    }
}
