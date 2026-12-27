package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderEngineNewCycleTest {
    private fun postponedAndFinished(
        tipo: ReminderType,
        applyToCoreAfterEnd: (EngineFixture, ReminderEntry) -> Unit = { _, _ -> },
    ): Pair<EngineFixture, ReminderEntry> {
        val f = EngineFixture()
        val r = testRemote(
            "r",
            tipo,
            "despertar",
            vencimiento = TEST_BASE_SERVER - 1,
            estado = ReminderStatus.SONANDO,
        )
        f.apply(TEST_BASE_SERVER, r)
        f.engine.userAction(r.key, ReminderActionType.POSPONER, 10)
        val local = f.store.state.entries.single()
        assertEquals(EntryPhase.SCHEDULED, local.phase)
        f.clock.advance(600_000)
        f.engine.onLocalAlarm(local.key)
        assertEquals(2, f.player.played.size)
        val duration = if (tipo == ReminderType.RECORDATORIO) {
            ReminderEngine.REMINDER_TONE_MS
        } else {
            ReminderEngine.MAX_ALERT_MS
        }
        f.clock.advance(duration)
        f.engine.tick()
        return f to local
    }

    @Test
    fun `a replacement vencimiento stops the old sounding alarm and schedules the new one`() {
        val f = EngineFixture()
        val old = testRemote("r", ReminderType.ALARMA, "despertar",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        f.apply(TEST_BASE_SERVER, old)
        assertEquals(listOf(old.key), f.player.played.map { it.key })

        val newer = testRemote("r", ReminderType.ALARMA, "despertar",
            vencimiento = TEST_BASE_SERVER + 60, estado = ReminderStatus.PENDIENTE)
        f.apply(TEST_BASE_SERVER, newer)
        assertEquals(1, f.player.stops)
        assertNull(f.engine.activeAlert())
        assertEquals(TEST_BASE_NOW + 60_000, f.alarms.scheduled[newer.key])

        f.clock.advance(60_000)
        f.engine.onLocalAlarm(newer.key)
        assertEquals(listOf(old.key, newer.key), f.player.played.map { it.key })
    }

    @Test
    fun `a pending visto blocks a new vencimiento and a later cycle from Core is adopted`() {
        val f = EngineFixture()
        val first = testRemote("r", ReminderType.ALARMA, "despertar",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        f.apply(TEST_BASE_SERVER, first)
        f.engine.userAction(first.key, ReminderActionType.VISTO)
        f.clock.advance(5_000)

        val second = testRemote("r", ReminderType.ALARMA, "despertar",
            vencimiento = TEST_BASE_SERVER + 65, estado = ReminderStatus.PENDIENTE)
        f.apply(TEST_BASE_SERVER + 5, second)
        assertTrue(f.alarms.scheduled.isEmpty())
        assertEquals(EntryPhase.DONE, f.store.state.entries.single().phase)

        val visto = f.engine.takeRunnableActions().single()
        f.engine.onActionOutcome(visto, ReminderActionOutcome.Done())
        f.apply(TEST_BASE_SERVER + 5, second)
        assertEquals(TEST_BASE_NOW + 65_000, f.alarms.scheduled[second.key])
        f.clock.advance(60_000)
        f.engine.onLocalAlarm(second.key)
        assertEquals(listOf(first.key, second.key), f.player.played.map { it.key })
    }

    @Test
    fun `a poll discarded by revision is not applied and does not revive the alarm`() {
        val f = EngineFixture()
        val r = testRemote("r", ReminderType.ALARMA, "despertar",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        f.apply(TEST_BASE_SERVER, r)
        val staleToken = f.engine.beginPoll()
        // La consulta salió antes de posponer; su respuesta llega después de
        // entregar el posponer y no puede revivir el vencimiento original.
        f.engine.userAction(r.key, ReminderActionType.POSPONER, 10)
        val local = f.store.state.entries.single()
        val action = f.engine.takeRunnableActions().single()
        f.engine.onActionOutcome(action, ReminderActionOutcome.Done(local.key.vencimiento))

        val result = f.engine.applyPoll(
            staleToken,
            RemindersFetch.Ok(ReminderSnapshot(TEST_BASE_SERVER, listOf(r))),
        )
        assertEquals(PollApplyResult.STALE_REVISION, result)
        assertEquals(1, f.player.played.size)
        assertEquals(EntryPhase.SCHEDULED, f.store.state.entries.single().phase)
        assertEquals(local.key.vencimiento, f.store.state.entries.single().vencimiento)
    }

    @Test
    fun `a later Core vencimiento after an unattended end is a new cycle`() {
        val (f, _) = postponedAndFinished(ReminderType.RECORDATORIO)
        val newer = testRemote(
            "r",
            ReminderType.RECORDATORIO,
            "despertar",
            vencimiento = TEST_BASE_SERVER + 900,
            estado = ReminderStatus.PENDIENTE,
        )
        f.clock.advance(1_000)
        f.apply(TEST_BASE_SERVER + 603, newer)
        val entry = f.store.state.entries.single()
        assertEquals(newer.vencimiento, entry.vencimiento)
        assertEquals(EntryPhase.SCHEDULED, entry.phase)
        assertTrue(f.alarms.scheduled.containsKey(newer.key))
    }

    @Test
    fun `a pending visto does not revive an older Core vencimiento on a done occurrence`() {
        val key = ReminderKey("a", TEST_BASE_SERVER + 120)
        val state = ReminderState(
            entries = listOf(
                ReminderEntry(
                    ocurrencia = "a",
                    tipo = ReminderType.ALARMA,
                    texto = "despertar",
                    vencimiento = key.vencimiento,
                    triggerAtMillis = TEST_BASE_NOW + 120_000,
                    phase = EntryPhase.DONE,
                    endedAtMillis = TEST_BASE_NOW,
                ),
            ),
            pendingActions = listOf(
                PendingAction(
                    key = key,
                    type = ReminderActionType.VISTO,
                    queuedAtMillis = TEST_BASE_NOW,
                ),
            ),
        )
        val f = EngineFixture(state = state, store = TestStore(state))
        val older = testRemote(
            "a",
            ReminderType.ALARMA,
            "despertar",
            vencimiento = TEST_BASE_SERVER + 60,
            estado = ReminderStatus.PENDIENTE,
        )
        f.apply(TEST_BASE_SERVER, older)
        assertTrue(f.player.played.isEmpty())
        assertTrue(f.alarms.scheduled.isEmpty())
        assertEquals(EntryPhase.DONE, f.store.state.entries.single().phase)
    }

    @Test
    fun `a pending visto blocks a new vencimiento from the list`() {
        val key = ReminderKey("r", baseServer - 1)
        val state = ReminderState(
            entries = listOf(
                ReminderEntry(
                    ocurrencia = "r",
                    tipo = ReminderType.ALARMA,
                    texto = "despertar",
                    vencimiento = key.vencimiento,
                    triggerAtMillis = baseNow,
                    phase = EntryPhase.DONE,
                    endedAtMillis = baseNow,
                ),
            ),
            pendingActions = listOf(
                PendingAction(key, ReminderActionType.VISTO, queuedAtMillis = baseNow),
            ),
        )
        val f = fixture(state)
        val newer = alarm("r", vencimiento = baseServer + 120, estado = ReminderStatus.PENDIENTE)
        f.apply(baseServer, newer)
        assertTrue(f.alarms.scheduled.isEmpty())
        assertEquals(EntryPhase.DONE, f.store.state.entries.single().phase)
        assertTrue(f.player.played.isEmpty())
    }

    @Test
    fun `a pending visto also blocks an occurrence not yet in the tablet`() {
        val key = ReminderKey("r", baseServer - 1)
        val state = ReminderState(
            pendingActions = listOf(
                PendingAction(key, ReminderActionType.VISTO, queuedAtMillis = baseNow),
            ),
        )
        val f = fixture(state)
        val remote = alarm("r", vencimiento = baseServer + 120, estado = ReminderStatus.PENDIENTE)
        f.apply(baseServer, remote)
        assertTrue(f.store.state.entries.isEmpty())
        assertTrue(f.alarms.scheduled.isEmpty())
        assertTrue(f.player.played.isEmpty())
    }
}
