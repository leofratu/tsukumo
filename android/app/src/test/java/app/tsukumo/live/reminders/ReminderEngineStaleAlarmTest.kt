package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderEngineStaleAlarmTest {
    private val S = TEST_BASE_SERVER

    @Test
    fun `a locally scheduled alarm more than sixty minutes late is dropped`() {
        val f = EngineFixture()
        val r = testRemote("r", ReminderType.ALARMA, "despertar", vencimiento = TEST_BASE_SERVER + 60)
        f.apply(TEST_BASE_SERVER, r)
        f.clock.advance(60_000 + 60L * 60L * 1000L + 1)
        f.engine.onLocalAlarm(r.key)
        assertTrue(f.player.played.isEmpty())

        val upcoming = EngineFixture()
        val u = testRemote("u", ReminderType.ALARMA, "despertar", vencimiento = TEST_BASE_SERVER + 60)
        upcoming.apply(TEST_BASE_SERVER, u)
        upcoming.clock.advance(60_000 + 60L * 60L * 1000L - 1_000)
        upcoming.engine.onLocalAlarm(u.key)
        assertEquals(listOf(u.key), upcoming.player.played.map { it.key })
    }

    @Test
    fun `rearming an overdue alarm older than sixty minutes drops it`() {
        val trigger = TEST_BASE_NOW - 60L * 60L * 1000L - 60_000
        val key = ReminderKey("r", trigger / 1000)
        val state = ReminderState(
            entries = listOf(
                ReminderEntry("r", ReminderType.ALARMA, "vieja", key.vencimiento, trigger, EntryPhase.SCHEDULED),
            ),
        )
        val f = EngineFixture(state = state)
        assertTrue(f.alarms.scheduled.isEmpty())
        assertTrue(f.player.played.isEmpty())
        assertTrue(f.store.state.entries.none { it.phase == EntryPhase.SCHEDULED })
    }

    @Test
    fun `queued and deferred alarms more than an hour late at rearm do not sound`() {
        val state = ReminderState(
            entries = listOf(
                ReminderEntry(
                    ocurrencia = "q",
                    tipo = ReminderType.ALARMA,
                    texto = "cola",
                    vencimiento = baseServer,
                    triggerAtMillis = baseNow,
                    phase = EntryPhase.QUEUED,
                    dueAtMillis = baseNow,
                ),
                ReminderEntry(
                    ocurrencia = "d",
                    tipo = ReminderType.TEMPORIZADOR,
                    texto = "diferida",
                    vencimiento = baseServer,
                    triggerAtMillis = baseNow,
                    phase = EntryPhase.DEFERRED,
                    dueAtMillis = baseNow,
                ),
            ),
            savedElapsedRealtimeMs = 10_000,
        )
        val clock = TestClock(baseNow + 8 * 3_600_000L)
        val elapsed = TestElapsed(5_000)
        val f = fixture(state, clock, elapsed)
        assertTrue(f.player.played.isEmpty())
        assertTrue(f.store.state.entries.all { it.phase == EntryPhase.DONE })
    }

    @Test
    fun `a queued alarm within an hour still sounds after rearm`() {
        val state = ReminderState(
            entries = listOf(
                ReminderEntry(
                    ocurrencia = "q",
                    tipo = ReminderType.ALARMA,
                    texto = "cola",
                    vencimiento = baseServer,
                    triggerAtMillis = baseNow,
                    phase = EntryPhase.QUEUED,
                    dueAtMillis = baseNow,
                ),
            ),
            savedElapsedRealtimeMs = 10_000,
        )
        val clock = TestClock(baseNow + 10 * 60_000L)
        val elapsed = TestElapsed(5_000)
        val f = fixture(state, clock, elapsed)
        assertEquals(listOf("q"), f.player.played.map { it.key.ocurrencia })
    }

    @Test
    fun `a queued alarm waiting more than an hour is discarded`() {
        val state = ReminderState(
            entries = listOf(
                ReminderEntry(
                    ocurrencia = "s",
                    tipo = ReminderType.ALARMA,
                    texto = "sonando",
                    vencimiento = S,
                    triggerAtMillis = TEST_BASE_NOW,
                    phase = EntryPhase.SOUNDING,
                    startedAtMillis = TEST_BASE_NOW,
                ),
                ReminderEntry(
                    ocurrencia = "q",
                    tipo = ReminderType.ALARMA,
                    texto = "cola",
                    vencimiento = S,
                    triggerAtMillis = TEST_BASE_NOW,
                    phase = EntryPhase.QUEUED,
                    dueAtMillis = TEST_BASE_NOW,
                ),
            ),
            savedElapsedRealtimeMs = 0L,
        )
        val f = EngineFixture(state = state)
        f.clock.advance(61 * 60_000L)
        f.engine.tick()
        assertTrue(f.player.played.none { it.key.ocurrencia == "q" })
        assertEquals(EntryPhase.DONE, f.store.state.entries.first { it.ocurrencia == "q" }.phase)
    }

    @Test
    fun `discarding an alarm withdraws its pending posponer`() {
        val key = ReminderKey("q", S)
        val state = ReminderState(
            entries = listOf(
                ReminderEntry(
                    ocurrencia = "s",
                    tipo = ReminderType.ALARMA,
                    texto = "sonando",
                    vencimiento = S,
                    triggerAtMillis = TEST_BASE_NOW,
                    phase = EntryPhase.SOUNDING,
                    startedAtMillis = TEST_BASE_NOW,
                ),
                ReminderEntry(
                    ocurrencia = "q",
                    tipo = ReminderType.ALARMA,
                    texto = "cola",
                    vencimiento = S,
                    triggerAtMillis = TEST_BASE_NOW,
                    phase = EntryPhase.QUEUED,
                    dueAtMillis = TEST_BASE_NOW,
                ),
            ),
            pendingActions = listOf(
                PendingAction(key, ReminderActionType.POSPONER, queuedAtMillis = TEST_BASE_NOW),
            ),
            savedElapsedRealtimeMs = 0L,
        )
        val f = EngineFixture(state = state)
        f.clock.advance(61 * 60_000L)
        f.engine.tick()
        assertTrue(f.store.state.pendingActions.isEmpty())
    }

    @Test
    fun `rearming discards a queued alarm older than an hour when there is no list`() {
        val state = ReminderState(
            entries = listOf(
                ReminderEntry(
                    ocurrencia = "q",
                    tipo = ReminderType.ALARMA,
                    texto = "cola",
                    vencimiento = S,
                    triggerAtMillis = TEST_BASE_NOW,
                    phase = EntryPhase.QUEUED,
                    dueAtMillis = TEST_BASE_NOW,
                ),
            ),
            savedElapsedRealtimeMs = 0L,
        )
        val f = EngineFixture(
            state = state,
            clock = TestClock(TEST_BASE_NOW + 61 * 60_000L),
            elapsed = TestElapsed(0L),
        )
        assertTrue(f.player.played.isEmpty())
        assertEquals(EntryPhase.DONE, f.store.state.entries.single().phase)
    }

    /** H2: Core caido 55 min, dos alarmas a la misma hora que la tablet nunca habia visto o esperan turno. */
    @Test fun `of two alarms Core lists after a long outage the queued one is not lost at sixty minutes`() {
        val f = EngineFixture()
        val t = S + 55 * 60
        f.clock.advance(55 * 60_000L)
        f.apply(t, testRemote("a", vencimiento = S, estado = ReminderStatus.SONANDO),
            testRemote("b", vencimiento = S, estado = ReminderStatus.SONANDO))
        f.clock.advance(600_100); f.fire()
        assertEquals(listOf("a", "b"), f.player.played.map { it.key.ocurrencia })
    }

    @Test fun `two alarms first seen sounding after sixty one minutes both sound`() {
        val f = EngineFixture()
        f.clock.advance(61 * 60_000L)
        // Core la entrego en el min 59: sonando_hasta = 69
        f.apply(S + 61 * 60, testRemote("a", vencimiento = S, estado = ReminderStatus.SONANDO))
        assertEquals(1, f.player.played.size)
    }
}
