package app.tsukumo.live.reminders

import app.tsukumo.live.core.CoreHttpResult
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderEnginePendingActionTest {
    private val S = TEST_BASE_SERVER

    @Test
    fun `action retries cap at thirty seconds`() {
        val f = EngineFixture()
        val r = testRemote("r", ReminderType.ALARMA, "despertar",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        f.apply(TEST_BASE_SERVER, r)
        f.engine.userAction(r.key, ReminderActionType.VISTO)
        var delay = 0L
        for (attempt in 1..8) {
            val action = f.engine.takeRunnableActions().single()
            f.engine.onActionOutcome(action, ReminderActionOutcome.Retry)
            delay = f.engine.nextTickDelayMs() ?: error("sin reintento")
            assertTrue("intento $attempt delay=$delay", delay <= ReminderEngine.ACTION_RETRY_MAX_MS)
            assertEquals(
                "intento $attempt",
                minOf(5_000L shl (attempt - 1).coerceAtMost(3), 30_000L).toLong(),
                delay,
            )
            f.clock.advance(delay)
        }
        assertEquals(30_000L, delay)
    }

    @Test
    fun `a 401 keeps the action pending and releases in-flight ones`() {
        val f = EngineFixture()
        val a = testRemote("a", ReminderType.ALARMA, "uno",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        val b = testRemote("b", ReminderType.ALARMA, "dos",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        f.apply(TEST_BASE_SERVER, a)
        f.engine.userAction(a.key, ReminderActionType.VISTO)
        f.apply(TEST_BASE_SERVER, b)
        f.engine.userAction(b.key, ReminderActionType.VISTO)

        val taken = f.engine.takeRunnableActions()
        assertEquals(1, taken.size)
        f.engine.onActionOutcome(taken[0], ReminderActionOutcome.Unauthorized)

        assertEquals(2, f.store.state.pendingActions.size)
        assertTrue(f.engine.takeRunnableActions().isEmpty())
        assertNull(f.engine.nextTickDelayMs())
    }

    @Test
    fun `actions are sent one at a time in queue order`() {
        val f = EngineFixture()
        val a = testRemote("a", ReminderType.ALARMA, "uno",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        val b = testRemote("b", ReminderType.ALARMA, "dos",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        f.apply(TEST_BASE_SERVER, a)
        f.engine.userAction(a.key, ReminderActionType.VISTO)
        f.apply(TEST_BASE_SERVER, b)
        f.engine.userAction(b.key, ReminderActionType.VISTO)
        f.clock.advance(1)

        assertEquals(a.key.ocurrencia, f.engine.takeRunnableActions().single().key.ocurrencia)
        assertEquals(b.key.ocurrencia, f.engine.takeRunnableActions().single().key.ocurrencia)
    }

    @Test
    fun `pending actions expire after twenty-four hours with a literal deadline`() {
        val f = EngineFixture()
        val r = testRemote("r", ReminderType.ALARMA, "despertar",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        f.apply(TEST_BASE_SERVER, r)
        f.engine.userAction(r.key, ReminderActionType.VISTO)
        f.clock.advance(86_400_001L)
        f.engine.tick()
        assertTrue(f.store.state.pendingActions.isEmpty())
        assertTrue(f.engine.takeRunnableActions().isEmpty())
    }

    @Test
    fun `Listo wins over Posponer of the same occurrence`() {
        val f = EngineFixture()
        val r = testRemote("r", ReminderType.ALARMA, "despertar",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        f.apply(TEST_BASE_SERVER, r)
        f.engine.userAction(r.key, ReminderActionType.POSPONER, 10)
        f.engine.userAction(r.key, ReminderActionType.POSPONER, 10)
        f.engine.userAction(r.key, ReminderActionType.VISTO)

        val pending = f.store.state.pendingActions.single()
        assertEquals(ReminderActionType.VISTO, pending.type)
        assertTrue(f.alarms.scheduled.isEmpty())
        assertTrue(f.store.state.entries.all { it.phase == EntryPhase.DONE })

        val g = EngineFixture()
        val s = testRemote("s", ReminderType.ALARMA, "despertar",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        g.apply(TEST_BASE_SERVER, s)
        g.engine.userAction(s.key, ReminderActionType.VISTO)
        g.engine.userAction(s.key, ReminderActionType.POSPONER, 10)
        assertEquals(ReminderActionType.VISTO, g.store.state.pendingActions.single().type)
        assertTrue(g.alarms.scheduled.isEmpty())
    }

    @Test
    fun `after a 401 actions wait for a valid poll without scheduling ticks`() {
        val f = EngineFixture()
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
        f.apply(TEST_BASE_SERVER, a)
        f.engine.userAction(a.key, ReminderActionType.VISTO)
        f.apply(TEST_BASE_SERVER, b)
        f.engine.userAction(b.key, ReminderActionType.VISTO)
        val taken = f.engine.takeRunnableActions()
        assertEquals(1, taken.size)
        f.engine.onActionOutcome(taken[0], ReminderActionOutcome.Unauthorized)

        assertEquals(2, f.store.state.pendingActions.size)
        assertTrue(f.engine.takeRunnableActions().isEmpty())
        assertNull("no debe dar ticks por acciones tras 401: ${f.engine.nextTickDelayMs()}",
            f.engine.nextTickDelayMs())

        f.clock.advance(10_000)
        f.apply(TEST_BASE_SERVER + 10)
        assertEquals(1, f.engine.takeRunnableActions().size)
    }

    @Test
    fun `posponer is refused while a visto is pending`() {
        val key = ReminderKey("r", baseServer + 60)
        val state = ReminderState(
            entries = listOf(
                ReminderEntry(
                    ocurrencia = "r",
                    tipo = ReminderType.ALARMA,
                    texto = "despertar",
                    vencimiento = key.vencimiento,
                    triggerAtMillis = baseNow + 60_000,
                    phase = EntryPhase.SCHEDULED,
                ),
            ),
            pendingActions = listOf(
                PendingAction(key, ReminderActionType.VISTO, queuedAtMillis = baseNow),
            ),
        )
        val f = fixture(state)
        f.engine.userAction(key, ReminderActionType.POSPONER, 10)
        assertEquals(
            listOf(ReminderActionType.VISTO),
            f.store.state.pendingActions.map { it.type },
        )
        assertEquals(EntryPhase.SCHEDULED, f.store.state.entries.single().phase)
        assertEquals(setOf(key), f.alarms.scheduled.keys)
    }

    @Test
    fun `a pending posponer on an already finished occurrence is withdrawn`() {
        val key = ReminderKey("r", baseServer)
        val state = ReminderState(
            entries = listOf(
                ReminderEntry(
                    ocurrencia = "r",
                    tipo = ReminderType.ALARMA,
                    texto = "despertar",
                    vencimiento = key.vencimiento,
                    triggerAtMillis = baseNow + 1_000,
                    phase = EntryPhase.DONE,
                    endedAtMillis = baseNow,
                ),
            ),
            pendingActions = listOf(
                PendingAction(key, ReminderActionType.POSPONER, queuedAtMillis = baseNow),
            ),
        )
        val f = fixture(state)
        assertTrue(f.engine.takeRunnableActions().isEmpty())
        assertTrue(f.store.state.pendingActions.isEmpty())
    }

    @Test
    fun `401 clears what is in flight so a reauthorized poll retries it`() {
        val f = fixture()
        val r = alarm("r", vencimiento = baseServer - 1, estado = ReminderStatus.SONANDO)
        f.apply(baseServer, r)
        f.engine.userAction(r.key, ReminderActionType.VISTO)
        val first = f.engine.takeRunnableActions().single()
        f.engine.onActionOutcome(first, ReminderActionOutcome.Unauthorized)
        assertTrue(f.engine.takeRunnableActions().isEmpty())

        f.apply(baseServer)
        assertFalse(f.store.state.actionsPaused)
        val retried = f.engine.takeRunnableActions()
        assertEquals(listOf(ReminderActionType.VISTO), retried.map { it.type })
    }

    @Test
    fun `a failed action retry schedules the next tick with growing bounded delay`() {
        val f = fixture()
        val r = alarm("r", vencimiento = baseServer - 1, estado = ReminderStatus.SONANDO)
        f.apply(baseServer, r)
        f.engine.userAction(r.key, ReminderActionType.VISTO)
        val transport = Transport()
        transport.responder = { if (it.method == "GET") CoreHttpResult(200, snapshot(baseServer)) else throw IOException("sin red") }
        val sync = ReminderSync(
            engine = f.engine,
            client = transport.client(),
            enrollment = { enrollment },
        )
        var ticks = 0
        val core = ReminderRuntimeCore(
            ensureEngine = { f.engine },
            getSync = { sync },
            publisher = ReminderAlertPublisher(
                postAlert = {},
                cancelAlert = {},
                showService = {},
                hideService = {},
                broadcastAlert = {},
            ),
            scheduleTick = { ticks++ },
            requestDrain = {},
            dispatch = { it() },
        )
        val delays = mutableListOf<Long>()
        repeat(5) { i ->
            core.drainActions()
            delays += f.engine.nextTickDelayMs() ?: -1L
            if (i == 0) assertEquals(1, ticks)
            f.clock.advance(delays.last())
        }
        assertEquals(listOf(5_000L, 10_000L, 20_000L, 30_000L, 30_000L), delays)
        assertEquals(5, ticks)
    }

    @Test
    fun `a 401 releases the in-flight action and a valid poll retries it`() {
        val f = EngineFixture()
        f.apply(
            S,
            testRemote("a", vencimiento = S - 1, estado = ReminderStatus.SONANDO),
            testRemote("b", vencimiento = S - 1, estado = ReminderStatus.SONANDO),
        )
        for (oc in listOf("a", "b")) {
            f.engine.userAction(ReminderKey(oc, S - 1), ReminderActionType.VISTO)
        }
        val first = f.engine.takeRunnableActions().single()
        val second = f.engine.takeRunnableActions().single()
        assertEquals(setOf("a", "b"), setOf(first.key.ocurrencia, second.key.ocurrencia))
        f.engine.onActionOutcome(first, ReminderActionOutcome.Unauthorized)
        assertTrue(f.engine.takeRunnableActions().isEmpty())
        f.apply(S)
        assertFalse(f.store.state.actionsPaused)
        val retried = f.engine.takeRunnableActions() + f.engine.takeRunnableActions()
        assertEquals(
            setOf("a", "b"),
            retried.map { it.key.ocurrencia }.toSet(),
        )
        assertTrue(retried.all { it.type == ReminderActionType.VISTO })
    }

    @Test
    fun `without registration or with paused actions there is no repeated zero tick`() {
        val f = EngineFixture()
        f.apply(S, testRemote(vencimiento = S - 1, estado = ReminderStatus.SONANDO))
        f.engine.userAction(f.engine.visibleAlerts().single().key, ReminderActionType.VISTO)
        assertNull(f.engine.nextTickDelayMs())

        val paused = f.store.state.copy(actionsPaused = true)
        val g = EngineFixture(state = paused)
        assertNull(g.engine.nextTickDelayMs())
    }
}
