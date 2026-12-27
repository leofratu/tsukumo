package app.tsukumo.live.reminders

import app.tsukumo.live.core.CoreHttpResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderRuntimeCoreSyncTest {
    @Test
    fun `pending actions are sent before the fetched list is applied`() {
        val f = fixture()
        val r = alarm("r")
        f.apply(baseServer, r)
        assertEquals(1, f.player.played.size)
        f.engine.userAction(r.key, ReminderActionType.VISTO)
        val transport = Transport()
        var gets = 0
        transport.responder = { call ->
            if (call.method == "GET") {
                gets++
                if (gets == 1) {
                    CoreHttpResult(
                        200,
                        snapshot(baseServer + 1, alarm("r", vencimiento = baseServer + 600, estado = ReminderStatus.PENDIENTE)),
                    )
                } else {
                    CoreHttpResult(200, snapshot(baseServer + 1))
                }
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
        assertEquals(listOf("GET", "POST", "GET"), transport.calls.map { it.method })
        assertTrue(transport.calls[1].url.endsWith("/r/visto"))
        assertTrue(f.alarms.scheduled.isEmpty())
        assertEquals(EntryPhase.DONE, f.store.state.entries.single().phase)
        assertEquals(1, f.player.played.size)
    }

    @Test
    fun `quick check shares one three second deadline across retries`() {
        val f = fixture()
        val r = alarm("r", vencimiento = baseServer + 60, estado = ReminderStatus.PENDIENTE)
        val other = alarm("s", vencimiento = baseServer + 600, estado = ReminderStatus.PENDIENTE)
        f.apply(baseServer, r, other)
        f.clock.advance(60_000)
        var mono = 0L
        val transport = Transport()
        transport.responder = {
            f.engine.userAction(other.key, ReminderActionType.VISTO)
            mono += 1_600
            CoreHttpResult(200, snapshot(baseServer + 60))
        }
        val sync = ReminderSync(
            engine = f.engine,
            client = transport.client(),
            enrollment = { enrollment },
            isListening = { false },
            monotonicClock = { mono },
        )
        deliverLocalAlarmLikeRuntime(f.engine, sync, r.key)
        assertEquals(2, transport.calls.size)
        assertEquals(3_000, transport.calls[0].timeoutMs)
        assertTrue(transport.calls[1].timeoutMs <= 1_400)
        assertEquals(listOf(r.key), f.player.played.map { it.key })
    }

    @Test
    fun `quick check returns at its deadline even when the fetch is blocked`() {
        val f = fixture()
        val r = alarm("r", vencimiento = baseServer + 60, estado = ReminderStatus.PENDIENTE)
        f.apply(baseServer, r)
        f.clock.advance(60_000)
        val transport = Transport()
        transport.responder = {
            try {
                Thread.sleep(5_000)
            } catch (_: InterruptedException) {
            }
            CoreHttpResult(200, snapshot(baseServer + 60))
        }
        val sync = ReminderSync(
            engine = f.engine,
            client = transport.client(),
            enrollment = { enrollment },
            isListening = { false },
        )
        val started = System.nanoTime()
        deliverLocalAlarmLikeRuntime(f.engine, sync, r.key)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("esperó ${elapsedMs}ms", elapsedMs < 4_000)
        assertEquals(listOf(r.key), f.player.played.map { it.key })
    }

    @Test
    fun `the tested runtime core tick advances the queue and schedules the next one`() {
        val f = fixture()
        val a = alarm("a", vencimiento = baseServer - 1, estado = ReminderStatus.SONANDO)
        val b = alarm("b", vencimiento = baseServer - 1, estado = ReminderStatus.SONANDO)
        f.apply(baseServer, a, b)
        assertEquals(listOf("a"), f.player.played.map { it.key.ocurrencia })
        var ticks = 0
        var drains = 0
        val core = ReminderRuntimeCore(
            ensureEngine = { f.engine },
            getSync = { null },
            publisher = ReminderAlertPublisher({}, {}, {}, {}, {}),
            scheduleTick = { ticks++ },
            requestDrain = { drains++ },
            dispatch = { it() },
        )
        f.clock.advance(ReminderEngine.MAX_ALERT_MS + 1)
        core.tick()
        assertEquals(listOf("a", "b"), f.player.played.map { it.key.ocurrencia })
        assertEquals(1, ticks)
        assertEquals(1, drains)
    }

    @Test
    fun `the tested runtime core poll applies the snapshot and schedules the tick`() {
        val f = fixture()
        val transport = Transport()
        val r = alarm("r", vencimiento = baseServer + 120, estado = ReminderStatus.PENDIENTE)
        transport.responder = { call ->
            if (call.method == "GET") CoreHttpResult(200, snapshot(baseServer, r))
            else CoreHttpResult(200, "{}")
        }
        val sync = ReminderSync(
            engine = f.engine,
            client = transport.client(),
            enrollment = { enrollment },
        )
        var ticks = 0
        val core = ReminderRuntimeCore(
            ensureEngine = { f.engine },
            getSync = { sync },
            publisher = ReminderAlertPublisher({}, {}, {}, {}, {}),
            scheduleTick = { ticks++ },
            requestDrain = {},
            dispatch = { it() },
        )
        core.poll()
        assertEquals(1, transport.calls.size)
        assertTrue(f.alarms.scheduled.containsKey(r.key))
        assertEquals(1, ticks)
    }
}
