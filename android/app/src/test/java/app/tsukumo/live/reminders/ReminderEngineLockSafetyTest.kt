package app.tsukumo.live.reminders

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderEngineLockSafetyTest {
    @Test
    fun `the default elapsed clock and default callbacks let an engine load and schedule`() {
        val alarms = TestAlarms()
        val store = TestStore()
        val player = TestPlayer()
        val engine = ReminderEngine(
            store = store,
            clock = { T0 },
            alarms = alarms,
            player = player,
        )
        val r = testRemote()
        engine.applyPoll(engine.beginPoll(), RemindersFetch.Ok(ReminderSnapshot(S0, listOf(r))))
        assertEquals(T0 + 60_000, alarms.scheduled[r.key])
    }

    @Test
    fun `an exception inside a locked operation releases the lock and lets later work continue`() {
        var boom = false
        val f = EngineFixture(conversation = {
            if (boom) throw IllegalStateException("conversacion")
            false
        })
        val r = testRemote()
        f.applyList(S0, r)
        boom = true
        var threw = false
        try {
            f.engine.tick()
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        boom = false
        f.clock.advance(60_000)
        f.elapsed.advance(60_000)
        f.engine.onLocalAlarm(r.key)
        assertEquals(listOf(r.key), f.player.played.map { it.key })
    }

    @Test
    fun `a failing player effect is swallowed by the engine`() {
        val alarms = TestAlarms()
        val visible = mutableListOf<ActiveAlert>()
        val player = object : ReminderPlayer {
            override fun play(alert: ActiveAlert) { throw IllegalStateException("tono") }
            override fun setQuiet(quiet: Boolean) {}
            override fun stop() {}
        }
        val engine = ReminderEngine(
            store = TestStore(),
            clock = { T0 },
            elapsedClock = { 0L },
            alarms = alarms,
            player = player,
            onAlertsChanged = { visible.clear(); visible += it },
        )
        val r = testRemote(vencimiento = S0 - 1, estado = ReminderStatus.SONANDO)
        engine.applyPoll(engine.beginPoll(), RemindersFetch.Ok(ReminderSnapshot(S0, listOf(r))))
        assertEquals(listOf(r.key), engine.visibleAlerts().map { it.key })
    }

    @Test
    fun `failing sound and alert effects are reported and later effects still run`() {
        val errors = mutableListOf<Throwable>()
        val tone = IllegalStateException("tono")
        val notice = IllegalStateException("aviso")
        var played = 0
        val player = object : ReminderPlayer {
            override fun play(alert: ActiveAlert) {
                played += 1
                throw tone
            }
            override fun setQuiet(quiet: Boolean) {}
            override fun stop() {}
        }
        var notified = 0
        val engine = ReminderEngine(
            store = TestStore(),
            clock = { T0 },
            elapsedClock = { 0L },
            alarms = TestAlarms(),
            player = player,
            onAlertsChanged = {
                notified += 1
                throw notice
            },
            onEffectError = { errors += it },
        )
        val r = testRemote(vencimiento = S0 - 1, estado = ReminderStatus.SONANDO)
        engine.applyPoll(engine.beginPoll(), RemindersFetch.Ok(ReminderSnapshot(S0, listOf(r))))
        assertEquals(1, played)
        assertEquals(1, notified)
        assertEquals(setOf<Throwable>(tone, notice), errors.toSet())
    }

    @Test
    fun `a throwing alerts listener does not break visible state or playback`() {
        val alarms = TestAlarms()
        val played = mutableListOf<ActiveAlert>()
        val player = object : ReminderPlayer {
            override fun play(alert: ActiveAlert) { played += alert }
            override fun setQuiet(quiet: Boolean) {}
            override fun stop() {}
        }
        val engine = ReminderEngine(
            store = TestStore(),
            clock = { T0 },
            elapsedClock = { 0L },
            alarms = alarms,
            player = player,
            onAlertsChanged = { throw IllegalStateException("receptor") },
        )
        val r = testRemote(vencimiento = S0 - 1, estado = ReminderStatus.SONANDO)
        engine.applyPoll(engine.beginPoll(), RemindersFetch.Ok(ReminderSnapshot(S0, listOf(r))))
        assertEquals(1, played.size)
        assertEquals(r.key, engine.activeAlert()!!.key)
        assertEquals(listOf(r.key), engine.visibleAlerts().map { it.key })
    }

    @Test
    fun `player stop does not run while the engine lock is held`() {
        val f = EngineFixture()
        val r = testRemote("r", ReminderType.ALARMA, "despertar",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        f.apply(TEST_BASE_SERVER, r)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        f.player.onStop = {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        val pool = Executors.newSingleThreadExecutor()
        try {
            val future = pool.submit { f.engine.userAction(r.key, ReminderActionType.VISTO) }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val reader = Executors.newSingleThreadExecutor()
            try {
                val visible = reader.submit<List<ActiveAlert>> { f.engine.visibleAlerts() }
                assertNotNull(visible.get(1, TimeUnit.SECONDS))
            } finally {
                reader.shutdownNow()
            }
            release.countDown()
            future.get(2, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `effects are drained in one ordered queue outside the engine lock`() {
        val base = TEST_BASE_NOW
        var now = base
        val server = base / 1000
        val key = ReminderKey("a", server - 1)
        val store = TestStore()
        val alarms = TestAlarms()
        val playStarted = CountDownLatch(1)
        val releasePlay = CountDownLatch(1)
        val stopRan = CountDownLatch(1)
        val order = mutableListOf<String>()
        val player = object : ReminderPlayer {
            override fun play(alert: ActiveAlert) {
                order += "play-start"
                playStarted.countDown()
                releasePlay.await(5, TimeUnit.SECONDS)
                order += "play-end"
            }

            override fun setQuiet(quiet: Boolean) {}
            override fun stop() {
                order += "stop"
                stopRan.countDown()
            }
        }
        val engine = ReminderEngine(
            store = store,
            clock = { now },
            elapsedClock = { now - base },
            alarms = alarms,
            player = player,
        )
        val remote = RemoteReminder(
            "a",
            ReminderType.ALARMA,
            "despertar",
            server - 1,
            ReminderStatus.SONANDO,
            false,
        )
        val worker = Executors.newSingleThreadExecutor()
        try {
            val applying = worker.submit {
                engine.applyPoll(
                    engine.beginPoll(),
                    RemindersFetch.Ok(ReminderSnapshot(server, listOf(remote))),
                )
            }
            assertTrue(playStarted.await(2, TimeUnit.SECONDS))
            val actionThread = Thread { engine.userAction(key, ReminderActionType.VISTO) }
            actionThread.start()
            Thread.sleep(100)
            releasePlay.countDown()
            applying.get(2, TimeUnit.SECONDS)
            actionThread.join(2_000)
            assertTrue("no corrió stop", stopRan.await(2, TimeUnit.SECONDS))
            assertEquals(listOf("play-start", "play-end", "stop"), order)
        } finally {
            releasePlay.countDown()
            worker.shutdownNow()
        }
    }
}
