package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderEngineListedExpiryTest {
    private val S = TEST_BASE_SERVER
    private val T = TEST_BASE_NOW
    private fun reload(
        state: ReminderState,
        clockNow: Long,
        elapsedNow: Long = 0L,
    ): EngineFixture {
        val decoded = ReminderStateCodec.decode(ReminderStateCodec.encode(state))!!
        return EngineFixture(
            state = decoded,
            clock = TestClock(clockNow),
            elapsed = TestElapsed(elapsedNow),
        )
    }

    @Test
    fun `queued sounding alarm does not sound after four hours with or without network`() {
        for (online in listOf(false, true)) {
            val f = EngineFixture()
            f.applyList(
                S,
                testRemote("a", vencimiento = S - 1, estado = ReminderStatus.SONANDO),
                testRemote("b", vencimiento = S - 1, estado = ReminderStatus.SONANDO),
            )
            assertEquals(listOf("a"), f.player.played.map { it.key.ocurrencia })
            assertEquals(EntryPhase.QUEUED, f.scheduledFor("b").phase)
            assertEquals(setOf("a", "b"), f.store.state.listedSounding)

            val g = reload(f.store.state, clockNow = T + 4 * 60 * 60_000L)
            assertTrue("online=$online sonó=${g.player.played}", g.player.played.isEmpty())
            if (online) {
                g.applyList(S + 4 * 60 * 60)
                g.clock.advance(1_000)
                g.engine.tick()
            }
            assertTrue("online=$online sonó=${g.player.played}", g.player.played.isEmpty())
            assertEquals(EntryPhase.DONE, g.scheduledFor("a").phase)
            assertEquals(EntryPhase.DONE, g.scheduledFor("b").phase)
            assertTrue(g.store.state.listedSounding.isEmpty())
        }
    }

    @Test
    fun `postponed locally without network is forgotten and does not sound hours later`() {
        val f = EngineFixture()
        f.applyList(S, testRemote("a", vencimiento = S - 1, estado = ReminderStatus.SONANDO))
        assertTrue(f.store.state.listedSounding.contains("a"))
        f.engine.userAction(f.engine.activeAlert()!!.key, ReminderActionType.POSPONER, 10)
        assertTrue(f.store.state.listedSounding.isEmpty())

        val g = reload(f.store.state, clockNow = T + 4 * 60 * 60_000L)
        assertTrue(g.player.played.isEmpty())
        assertEquals(EntryPhase.DONE, g.scheduledFor("a").phase)
        assertTrue(g.alarms.scheduled.keys.none { it.ocurrencia == "a" })
    }

    @Test
    fun `listed sounding does not stick on disk after finishing or being handled`() {
        val f = EngineFixture()
        f.applyList(S, testRemote("a", vencimiento = S - 1, estado = ReminderStatus.SONANDO))
        assertTrue(f.store.state.listedSounding.contains("a"))
        f.clock.advance(ReminderEngine.MAX_ALERT_MS)
        f.engine.tick()
        assertEquals(EntryPhase.DONE, f.scheduledFor("a").phase)
        assertTrue(f.store.state.listedSounding.isEmpty())
        assertFalse(
            ReminderStateCodec.encode(f.store.state).split('\n').any { it.startsWith("L\t") },
        )

        val visto = EngineFixture()
        visto.applyList(S, testRemote("b", vencimiento = S - 1, estado = ReminderStatus.SONANDO))
        visto.engine.userAction(visto.engine.activeAlert()!!.key, ReminderActionType.VISTO)
        assertTrue(visto.store.state.listedSounding.isEmpty())
        assertFalse(
            ReminderStateCodec.encode(visto.store.state).split('\n').any { it.startsWith("L\t") },
        )

        val stale = ReminderState(
            listedSounding = setOf("old"),
            listedSoundingAtMillis = T,
        )
        val loaded = EngineFixture(state = stale)
        loaded.clock.advance(ReminderEngine.LISTED_SOUNDING_TTL_MS + 1)
        loaded.engine.rearm()
        assertTrue(loaded.store.state.listedSounding.isEmpty())
    }

    @Test
    fun `the permission boundary is LISTED_SOUNDING_TTL_MS`() {
        for (extra in listOf(0L, 1L)) {
            val f = EngineFixture()
            f.applyList(
                S,
                testRemote("a", vencimiento = S, estado = ReminderStatus.SONANDO),
                testRemote("b", vencimiento = S - 4000, estado = ReminderStatus.SONANDO),
            )
            assertEquals(listOf("a"), f.player.played.map { it.key.ocurrencia })
            assertEquals(EntryPhase.QUEUED, f.scheduledFor("b").phase)
            f.clock.advance(ReminderEngine.LISTED_SOUNDING_TTL_MS + extra)
            f.engine.onLocalAlarm(f.scheduledFor("b").key)
            if (extra == 0L) {
                assertEquals(listOf("a", "b"), f.player.played.map { it.key.ocurrencia })
            } else {
                assertEquals(listOf("a"), f.player.played.map { it.key.ocurrencia })
                assertEquals(EntryPhase.DONE, f.scheduledFor("b").phase)
            }

            val state = ReminderState(
                entries = listOf(
                    entry(
                        oc = "q",
                        venc = S - 4000,
                        trigger = T - 4_000_000,
                        phase = EntryPhase.SCHEDULED,
                    ),
                ),
                savedElapsedRealtimeMs = 0L,
                listedSounding = setOf("q"),
                listedSoundingAtMillis = T,
            )
            val loaded = EngineFixture(
                state = state,
                clock = TestClock(T + ReminderEngine.LISTED_SOUNDING_TTL_MS + extra),
                elapsed = TestElapsed(0L),
            )
            if (extra == 0L) {
                assertEquals(EntryPhase.SCHEDULED, loaded.scheduledFor("q").phase)
            } else {
                assertEquals(EntryPhase.DONE, loaded.scheduledFor("q").phase)
            }
        }
    }

    @Test
    fun `a saved timestamp in the future does not exempt anyone`() {
        val state = ReminderState(
            entries = listOf(
                entry(
                    oc = "q",
                    venc = S - 4000,
                    trigger = T - 4_000_000,
                    phase = EntryPhase.SCHEDULED,
                ),
            ),
            savedElapsedRealtimeMs = 0L,
            listedSounding = setOf("q"),
            listedSoundingAtMillis = T + 60_000,
        )
        val f = EngineFixture(
            state = state,
            clock = TestClock(T),
            elapsed = TestElapsed(0L),
        )
        assertEquals(EntryPhase.DONE, f.scheduledFor("q").phase)
        assertTrue(f.alarms.scheduled.keys.none { it.ocurrencia == "q" })
    }

    @Test
    fun `wall clock jumps do not change the same process permission`() {
        for (jump in listOf(-2 * 60 * 60_000L, 2 * 60 * 60_000L)) {
            val f = EngineFixture()
            f.applyList(
                S,
                testRemote("a", vencimiento = S, estado = ReminderStatus.SONANDO),
                testRemote("b", vencimiento = S - 4000, estado = ReminderStatus.SONANDO),
            )
            assertEquals(listOf("a"), f.player.played.map { it.key.ocurrencia })
            assertEquals(EntryPhase.QUEUED, f.scheduledFor("b").phase)
            f.clock.jump(jump)
            f.engine.tick()
            assertEquals(EntryPhase.QUEUED, f.scheduledFor("b").phase)
            assertEquals(listOf("a"), f.player.played.map { it.key.ocurrencia })
        }
    }

    @Test
    fun `updating only the listing timestamp persists without revision or UI callbacks`() {
        val f = EngineFixture(
            state = stateOf(
                entry(
                    oc = "a",
                    venc = S - 1,
                    trigger = T - 1_000,
                    phase = EntryPhase.DONE,
                    ended = T,
                ),
            ),
        )
        val remote = testRemote("a", vencimiento = S - 1, estado = ReminderStatus.SONANDO)
        f.applyList(S, remote)
        val revision = f.engine.beginPoll().revision
        val callbacks = f.alertsCallbacks
        val saves = f.store.saves
        val firstAt = f.store.state.listedSoundingAtMillis
        assertEquals(T, firstAt)

        f.clock.advance(1_000)
        f.applyList(S + 1, remote)
        assertEquals(revision, f.engine.beginPoll().revision)
        assertEquals(callbacks, f.alertsCallbacks)
        assertTrue(f.store.saves > saves)
        assertEquals(T + 1_000, f.store.state.listedSoundingAtMillis)
        val decoded = ReminderStateCodec.decode(ReminderStateCodec.encode(f.store.state))!!
        assertEquals(T + 1_000, decoded.listedSoundingAtMillis)
        assertEquals(setOf("a"), decoded.listedSounding)
    }

    @Test
    fun `restarting a few minutes after seeing an old alarm sounding still sounds it`() {
        val f = EngineFixture()
        f.applyList(S, testRemote("a", vencimiento = S - 4000, estado = ReminderStatus.SONANDO))
        assertEquals(listOf("a"), f.player.played.map { it.key.ocurrencia })
        assertEquals(EntryPhase.SOUNDING, f.scheduledFor("a").phase)

        val g = reload(f.store.state, clockNow = T + 4 * 60_000L)
        assertTrue(g.player.played.any { it.key.ocurrencia == "a" })
        assertEquals(EntryPhase.SOUNDING, g.scheduledFor("a").phase)
    }

    @Test
    fun `two old queued alarms survive a five minute restart and each sounds once`() {
        val f = EngineFixture()
        f.applyList(
            S,
            testRemote("a", vencimiento = S - 4000, estado = ReminderStatus.SONANDO),
            testRemote("b", vencimiento = S - 4000, estado = ReminderStatus.SONANDO),
        )
        assertEquals(listOf("a"), f.player.played.map { it.key.ocurrencia })
        assertEquals(EntryPhase.QUEUED, f.scheduledFor("b").phase)

        val g = reload(f.store.state, clockNow = T + 5 * 60_000L)
        assertEquals(listOf("a"), g.player.played.map { it.key.ocurrencia })
        g.clock.advance(ReminderEngine.MAX_ALERT_MS + 1_000)
        g.engine.tick()
        assertEquals(listOf("a", "b"), g.player.played.map { it.key.ocurrencia })
        g.clock.advance(ReminderEngine.MAX_ALERT_MS + 1_000)
        g.engine.tick()
        assertEquals(listOf("a", "b"), g.player.played.map { it.key.ocurrencia })
    }

    @Test
    fun `an alarm the last Core list has sounding is not discarded by age`() {
        val f = EngineFixture()
        val t = S + 55 * 60
        f.clock.advance(55 * 60_000L)
        f.apply(
            t,
            testRemote("a", vencimiento = S, estado = ReminderStatus.SONANDO),
            testRemote("b", vencimiento = S, estado = ReminderStatus.SONANDO),
        )
        assertEquals(listOf("a"), f.player.played.map { it.key.ocurrencia })
        f.clock.advance(600_100); f.fire()
        assertEquals(listOf("a", "b"), f.player.played.map { it.key.ocurrencia })
        f.clock.advance(600_100); f.fire()
        assertEquals(2, f.player.played.size)
        assertNull(f.engine.activeAlert())
    }

    @Test
    fun `a first sighting after an hour sounds when Core still lists it sounding`() {
        val f = EngineFixture()
        f.clock.advance(61 * 60_000L)
        f.apply(S + 61 * 60, testRemote("a", vencimiento = S, estado = ReminderStatus.SONANDO))
        assertEquals(1, f.player.played.size)
        f.clock.advance(ReminderEngine.MAX_ALERT_MS + 1)
        f.engine.tick()
        assertNull(f.engine.activeAlert())
    }

    @Test
    fun `rearm drops a scheduled alarm after the sounding permission expires`() {
        val key = ReminderKey("q", S + 60)
        val state = futureScheduledState(key, triggerAtMillis = TEST_BASE_NOW + 60_000)
        val f = EngineFixture(state = state)
        f.apply(S, testRemote("q", vencimiento = key.vencimiento, estado = ReminderStatus.SONANDO))
        f.clock.advance(62 * 60_000L)
        f.engine.rearm()
        assertEquals(EntryPhase.DONE, f.store.state.entries.single().phase)
        assertFalse(f.alarms.scheduled.containsKey(key))
    }

    @Test
    fun `rearm drops a queued alarm after the sounding permission expires`() {
        val f = EngineFixture()
        f.apply(
            S,
            testRemote("a", vencimiento = S, estado = ReminderStatus.SONANDO),
            testRemote("z", vencimiento = S, estado = ReminderStatus.SONANDO),
        )
        assertEquals(listOf("a"), f.player.played.map { it.key.ocurrencia })
        assertEquals(EntryPhase.QUEUED, f.store.state.entries.first { it.ocurrencia == "z" }.phase)
        f.clock.advance(61 * 60_000L)
        f.engine.rearm()
        assertEquals(
            EntryPhase.DONE,
            f.store.state.entries.first { it.ocurrencia == "z" }.phase,
        )
        assertFalse(
            "la cola sonó fuera del permiso: ${f.player.played}",
            f.player.played.any { it.key.ocurrencia == "z" },
        )
    }

    @Test
    fun `a late local alarm is dropped after the sounding permission expires`() {
        val key = ReminderKey("q", S + 60)
        val state = futureScheduledState(key, triggerAtMillis = TEST_BASE_NOW + 60_000)
        val f = EngineFixture(state = state)
        f.apply(S, testRemote("q", vencimiento = key.vencimiento, estado = ReminderStatus.SONANDO))
        f.clock.advance(62 * 60_000L)
        f.engine.onLocalAlarm(key)
        assertEquals(
            EntryPhase.DONE,
            f.store.state.entries.single().phase,
        )
        assertTrue(
            "la alarma local sonó fuera del permiso: ${f.player.played}",
            f.player.played.none { it.key.ocurrencia == "q" },
        )
    }

    @Test
    fun `a new Core list without the alarm forgets it was sounding`() {
        val key = ReminderKey("q", S + 60)
        val state = futureScheduledState(key, triggerAtMillis = TEST_BASE_NOW + 60_000)
        val f = EngineFixture(state = state)
        f.apply(S, testRemote("q", vencimiento = key.vencimiento, estado = ReminderStatus.SONANDO))
        f.apply(S)
        f.clock.advance(62 * 60_000L)
        f.engine.rearm()
        assertEquals(
            EntryPhase.DONE,
            f.store.state.entries.single().phase,
        )
    }
}
