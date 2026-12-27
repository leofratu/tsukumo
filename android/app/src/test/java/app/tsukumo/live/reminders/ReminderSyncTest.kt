package app.tsukumo.live.reminders

import app.tsukumo.live.core.CoreHttpResult
import app.tsukumo.live.core.StoredEnrollment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.URL

class ReminderSyncTest {
    private class FakeStore(initial: ReminderState = ReminderState()) : ReminderStore {
        var state: ReminderState = initial
        override fun load(): ReminderState = state
        override fun save(state: ReminderState): Boolean {
            this.state = state
            return true
        }
    }

    private class FakeAlarms : ReminderAlarms {
        val scheduled = linkedMapOf<ReminderKey, Long>()
        override fun schedule(key: ReminderKey, triggerAtMillis: Long) {
            scheduled[key] = triggerAtMillis
        }
        override fun cancel(key: ReminderKey) {
            scheduled.remove(key)
        }
    }

    private class FakePlayer : ReminderPlayer {
        val played = mutableListOf<ActiveAlert>()
        override fun play(alert: ActiveAlert) {
            played += alert
        }
        override fun setQuiet(quiet: Boolean) {}
        override fun stop() {}
    }

    private class FakeClock(var now: Long) {
        var elapsed: Long = 0L
        fun advance(ms: Long) {
            now += ms
            elapsed += ms
        }
    }

    private class Transport {
        data class Call(val method: String, val url: String, val timeoutMs: Int, val body: String?)
        val calls = mutableListOf<Call>()
        var responder: (Call) -> CoreHttpResult = { CoreHttpResult(200, """{"servidor":1700000000,"recordatorios":[]}""") }

        fun client(onUnauthorized: (String) -> Unit = {}): CoreRemindersClient =
            CoreRemindersClient(onUnauthorized = onUnauthorized) { method, url, _, _, body, timeoutMs ->
                val call = Call(method, url.toString(), timeoutMs, body)
                calls += call
                responder(call)
            }
    }

    private val baseNow = 1_700_000_000_000L
    private val baseServer = baseNow / 1000L
    private val enrollment = StoredEnrollment(
        URL("https://127.0.0.1:8443"),
        "sha256/" + "A".repeat(43) + "=",
        "ab".repeat(32),
        false,
    )

    private data class Fixture(
        val engine: ReminderEngine,
        val store: FakeStore,
        val alarms: FakeAlarms,
        val player: FakePlayer,
        val clock: FakeClock,
    )

    private fun fixture(state: ReminderState = ReminderState()): Fixture {
        val store = FakeStore(state)
        val alarms = FakeAlarms()
        val player = FakePlayer()
        val clock = FakeClock(baseNow)
        val engine = ReminderEngine(
            store = store,
            clock = { clock.now },
            elapsedClock = { clock.elapsed },
            alarms = alarms,
            player = player,
        )
        return Fixture(engine, store, alarms, player, clock)
    }

    private fun alarm(ocurrencia: String, vencimiento: Long = baseServer - 1, estado: ReminderStatus = ReminderStatus.SONANDO) =
        RemoteReminder(ocurrencia, ReminderType.ALARMA, "despertar", vencimiento, estado, false)

    private fun apply(engine: ReminderEngine, servidor: Long, vararg reminders: RemoteReminder) {
        engine.applyPoll(engine.beginPoll(), RemindersFetch.Ok(ReminderSnapshot(servidor, reminders.toList())))
    }

    private fun snapshotBody(servidor: Long, vararg reminders: RemoteReminder): String {
        val items = reminders.joinToString(",") { r ->
            val t = when (r.tipo) {
                ReminderType.RECORDATORIO -> "recordatorio"
                ReminderType.ALARMA -> "alarma"
                ReminderType.TEMPORIZADOR -> "temporizador"
            }
            val e = when (r.estado) {
                ReminderStatus.PENDIENTE -> "pendiente"
                ReminderStatus.SONANDO -> "sonando"
                ReminderStatus.VENCIDO -> "vencido"
            }
            """{"ocurrencia":"${r.ocurrencia}","tipo":"$t","texto":"${r.texto}","vencimiento":${r.vencimiento},"estado":"$e","pospuesto":${r.pospuesto}}"""
        }
        return """{"servidor":$servidor,"recordatorios":[$items]}"""
    }

    @Test
    fun `poll sends pending actions before applying the fetched list`() {
        val f = fixture()
        val r = alarm("r")
        apply(f.engine, baseServer, r)
        f.engine.userAction(r.key, ReminderActionType.VISTO)

        val transport = Transport()
        transport.responder = { call ->
            if (call.method == "GET") CoreHttpResult(200, snapshotBody(baseServer + 1, r))
            else CoreHttpResult(200, "{}")
        }
        val sync = ReminderSync(
            engine = f.engine,
            client = transport.client(),
            enrollment = { enrollment },
        )
        sync.poll()
        assertEquals(listOf("GET", "POST", "GET"), transport.calls.map { it.method })
        assertTrue(transport.calls[1].url.endsWith("/v1/recordatorios/r/visto"))
        assertTrue(f.store.state.pendingActions.isEmpty())
    }

    @Test
    fun `a 401 cuts the batch without losing actions and a valid poll retries them`() {
        val keys = listOf(
            ReminderKey("a", baseServer - 1),
            ReminderKey("b", baseServer - 1),
        )
        val state = ReminderState(
            entries = keys.map { key ->
                ReminderEntry(
                    ocurrencia = key.ocurrencia,
                    tipo = ReminderType.ALARMA,
                    texto = "despertar",
                    vencimiento = key.vencimiento,
                    triggerAtMillis = baseNow,
                    phase = EntryPhase.DONE,
                    endedAtMillis = baseNow,
                )
            },
            pendingActions = keys.map { key ->
                PendingAction(key, ReminderActionType.VISTO, queuedAtMillis = baseNow - 1_000)
            },
        )
        val f = fixture(state)
        val transport = Transport()
        var unauthorized = 0
        var reject = true
        transport.responder = { call ->
            if (call.method == "GET") CoreHttpResult(200, snapshotBody(baseServer))
            else if (reject) CoreHttpResult(401, "unauthorized") else CoreHttpResult(200, "{}")
        }
        val sync = ReminderSync(
            engine = f.engine,
            client = transport.client(onUnauthorized = { unauthorized++ }),
            enrollment = { enrollment },
        )
        sync.poll()
        assertEquals(1, transport.calls.count { it.method == "POST" })
        assertEquals(1, unauthorized)
        assertEquals(2, f.store.state.pendingActions.size)

        reject = false
        sync.poll()
        assertEquals(3, transport.calls.count { it.method == "POST" })
        assertTrue(f.store.state.pendingActions.isEmpty())
    }

    @Test
    fun `with listening stopped a due local alarm asks Core for three seconds and respects cancellation`() {
        val f = fixture()
        val r = alarm("r", vencimiento = baseServer + 60, estado = ReminderStatus.PENDIENTE)
        apply(f.engine, baseServer, r)
        f.clock.advance(60_000)

        val transport = Transport()
        transport.responder = { CoreHttpResult(200, snapshotBody(baseServer + 60)) }
        val sync = ReminderSync(
            engine = f.engine,
            client = transport.client(),
            enrollment = { enrollment },
            isListening = { false },
        )
        deliverLocalAlarmLikeRuntime(f.engine, sync, r.key)
        assertEquals(1, transport.calls.size)
        assertTrue(transport.calls.single().timeoutMs <= 3_000)
        assertTrue(f.player.played.isEmpty())
        assertFalse(f.alarms.scheduled.containsKey(r.key))
    }

    @Test
    fun `with listening stopped and Core unreachable the due alarm sounds locally`() {
        val f = fixture()
        val r = alarm("r", vencimiento = baseServer + 60, estado = ReminderStatus.PENDIENTE)
        apply(f.engine, baseServer, r)
        f.clock.advance(60_000)

        val transport = Transport()
        transport.responder = { throw IOException("sin red") }
        val sync = ReminderSync(
            engine = f.engine,
            client = transport.client(),
            enrollment = { enrollment },
            isListening = { false },
        )
        deliverLocalAlarmLikeRuntime(f.engine, sync, r.key)
        assertEquals(listOf(r.key), f.player.played.map { it.key })
    }

    @Test
    fun `with listening active no extra request is made before a local alarm`() {
        val f = fixture()
        val r = alarm("r", vencimiento = baseServer + 60, estado = ReminderStatus.PENDIENTE)
        apply(f.engine, baseServer, r)
        f.clock.advance(60_000)

        val transport = Transport()
        val sync = ReminderSync(
            engine = f.engine,
            client = transport.client(),
            enrollment = { enrollment },
            isListening = { true },
        )
        deliverLocalAlarmLikeRuntime(f.engine, sync, r.key)
        assertTrue(transport.calls.isEmpty())
        assertEquals(listOf(r.key), f.player.played.map { it.key })
    }

    @Test
    fun `an unexpected error while polling never escapes the worker call`() {
        val f = fixture()
        val sync = ReminderSync(
            engine = f.engine,
            client = CoreRemindersClient(transport = { _, _, _, _, _, _ -> throw OutOfMemoryError("boom") }),
            enrollment = { enrollment },
        )
        assertFalse(sync.safePoll())
        assertTrue(sync.safeDrainActions())
    }


    @Test
    fun `a poll discarded by revision is repeated immediately`() {
        val f = fixture()
        val r = alarm("r", vencimiento = baseServer + 60, estado = ReminderStatus.PENDIENTE)
        apply(f.engine, baseServer, r)
        val transport = Transport()
        var gets = 0
        transport.responder = { call ->
            if (call.method == "GET") {
                gets += 1
                if (gets == 1) {
                    f.engine.userAction(r.key, ReminderActionType.VISTO)
                }
                CoreHttpResult(200, snapshotBody(baseServer, r))
            } else {
                CoreHttpResult(200, "{}")
            }
        }
        val sync = ReminderSync(
            engine = f.engine,
            client = transport.client(),
            enrollment = { enrollment },
        )
        assertTrue(sync.poll())
        assertEquals(2, gets)
        assertEquals(EntryPhase.DONE, f.store.state.entries.single().phase)
        assertTrue(f.store.state.pendingActions.isEmpty())
    }

    @Test
    fun `posponer delivers the Core vencimiento to the engine`() {
        val f = fixture()
        val r = alarm("r", vencimiento = baseServer - 1, estado = ReminderStatus.SONANDO)
        apply(f.engine, baseServer, r)
        f.engine.userAction(r.key, ReminderActionType.POSPONER, 10)
        val transport = Transport()
        val coreV = baseServer + 601
        transport.responder = { call ->
            if (call.method == "POST") {
                CoreHttpResult(200, """{"ocurrencia":"r","estado":"pendiente","vencimiento":$coreV}""")
            } else {
                CoreHttpResult(200, snapshotBody(baseServer, r))
            }
        }
        val sync = ReminderSync(
            engine = f.engine,
            client = transport.client(),
            enrollment = { enrollment },
        )
        assertTrue(sync.drainActions())
        assertEquals(coreV, f.store.state.entries.single().vencimiento)
    }

    @Test
    fun `actions drain one at a time and in order even from two threads`() {
        val f = fixture()
        val a = alarm("a")
        val b = alarm("b")
        apply(f.engine, baseServer, a, b)
        f.engine.userAction(a.key, ReminderActionType.VISTO)
        f.clock.advance(1)
        f.engine.userAction(b.key, ReminderActionType.VISTO)
        val transport = object {
            val order = mutableListOf<String>()
            var active = 0
            var maxActive = 0
            val client = CoreRemindersClient { _, url, _, _, _, _ ->
                synchronized(this) {
                    active += 1
                    maxActive = maxOf(maxActive, active)
                }
                try {
                    Thread.sleep(60)
                    synchronized(this) { order += url.toString() }
                    CoreHttpResult(200, "{}")
                } finally {
                    synchronized(this) { active -= 1 }
                }
            }
        }
        val sync = ReminderSync(
            engine = f.engine,
            client = transport.client,
            enrollment = { enrollment },
        )
        val t1 = Thread { sync.drainActions() }
        val t2 = Thread { sync.drainActions() }
        t1.start()
        t2.start()
        t1.join(3_000)
        t2.join(3_000)
        assertEquals(1, transport.maxActive)
        assertEquals(2, transport.order.size)
        assertTrue(transport.order[0].endsWith("/a/visto"))
        assertTrue(transport.order[1].endsWith("/b/visto"))
        assertTrue(f.store.state.pendingActions.isEmpty())
    }

    @Test
    fun `deadline in quick Core check is three seconds`() {
        assertEquals(3_000, ReminderSync.QUICK_POLL_TIMEOUT_MS)
    }
}
