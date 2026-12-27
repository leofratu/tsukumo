package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Una notificación normal de recordatorio sobrevive a la muerte del proceso:
 * cada [Process] es un motor y un publicador nuevos sobre el mismo disco y la
 * misma bandeja de notificaciones.
 */
class ReminderOrphanNotificationTest {
    private val store = TestStore()
    private val clock = TestClock(TEST_BASE_NOW)
    private val elapsed = TestElapsed()
    private val shade = linkedSetOf<ReminderKey>()

    private inner class Process {
        val fixture: Rig
        val core: ReminderRuntimeCore

        init {
            val publisher = ReminderAlertPublisher(
                postAlert = { shade += it.key },
                cancelAlert = { shade -= it },
                showService = {},
                hideService = {},
                broadcastAlert = {},
            )
            clock.linkedElapsed = elapsed
            var runtime: ReminderRuntimeCore? = null
            val alarms = TestAlarms()
            val player = TestPlayer()
            val engine = ReminderEngine(
                store = store,
                clock = { clock.now },
                elapsedClock = { elapsed.now },
                alarms = alarms,
                player = player,
                onAlertsChanged = { runtime?.onEngineAlertsChanged(it) },
                onAlertRetired = { runtime?.onEngineAlertRetired(it) ?: publisher.dismiss(it) },
            )
            core = ReminderRuntimeCore(
                ensureEngine = { engine },
                getSync = { null },
                publisher = publisher,
                scheduleTick = {},
                requestDrain = {},
                dispatch = { it() },
            )
            runtime = core
            fixture = Rig(engine, alarms, player)
        }

        val engine get() = fixture.engine

        fun apply(vararg reminders: RemoteReminder, closed: List<ReminderClosure> = emptyList()) {
            val server = TEST_BASE_SERVER + (clock.now - TEST_BASE_NOW) / 1000
            engine.applyPoll(
                engine.beginPoll(),
                RemindersFetch.Ok(ReminderSnapshot(server, reminders.toList(), closed)),
            )
        }

        fun press(action: String, key: ReminderKey) {
            ReminderReceiverLogic.onAction(action, key) { k, type -> core.userAction(k, type) }
        }

        fun listo(key: ReminderKey) = press(ReminderReceiverLogic.ACTION_VISTO, key)

        fun posponer(key: ReminderKey) = press(ReminderReceiverLogic.ACTION_POSPONER, key)
    }

    private class Rig(
        val engine: ReminderEngine,
        val alarms: TestAlarms,
        val player: TestPlayer,
    )

    private fun reminder(oc: String, vencimiento: Long = TEST_BASE_SERVER - 1) = testRemote(
        oc,
        ReminderType.RECORDATORIO,
        "recado",
        vencimiento = vencimiento,
        estado = ReminderStatus.SONANDO,
    )

    private val key = reminder("r").key

    /** Publica el aviso y mata el proceso mientras sigue en la bandeja. */
    private fun publishAndDie() {
        Process().apply(reminder("r"))
        assertEquals(setOf(key), shade.toSet())
        clock.advance(5_000)
    }

    private fun stored() = store.state.entries.single { it.ocurrencia == "r" }

    private fun pending() = store.state.pendingActions.map { it.key to it.type }

    private fun assertNothingCreated(process: Process) {
        assertEquals(emptyList<Pair<ReminderKey, ReminderActionType>>(), pending())
        assertTrue(process.fixture.alarms.scheduled.isEmpty())
        assertTrue(shade.isEmpty())
    }

    @Test
    fun `listo after the process died removes the notification and queues visto once`() {
        publishAndDie()
        val second = Process()
        assertTrue(second.fixture.player.played.isEmpty())

        second.listo(key)

        assertTrue(shade.isEmpty())
        assertEquals(listOf(key to ReminderActionType.VISTO), pending())
        second.listo(key)
        second.posponer(key)
        assertEquals(listOf(key to ReminderActionType.VISTO), pending())
        val sent = second.engine.takeRunnableActions().single()
        second.engine.onActionOutcome(sent, ReminderActionOutcome.Done())
        second.listo(key)
        second.posponer(key)
        assertNothingCreated(second)
    }

    @Test
    fun `posponer after the process died removes the notification and rings again`() {
        publishAndDie()
        val second = Process()

        second.posponer(key)

        assertTrue(shade.isEmpty())
        val due = clock.now + 10 * 60_000L
        val postponed = stored().key
        assertEquals(EntryPhase.SCHEDULED, stored().phase)
        assertEquals(mapOf(postponed to due), second.fixture.alarms.scheduled.toMap())
        assertEquals(listOf(key to ReminderActionType.POSPONER), pending())

        clock.advance(10 * 60_000L)
        second.engine.onLocalAlarm(postponed)

        assertEquals(listOf(postponed), second.fixture.player.played.map { it.key })
        assertEquals(setOf(postponed), shade.toSet())
    }

    @Test
    fun `two presses of posponer create one alarm and one action`() {
        publishAndDie()
        val second = Process()
        second.posponer(key)

        clock.advance(2_000)
        second.posponer(key)

        // Como con el proceso vivo, la segunda reemplaza a la primera.
        assertEquals(listOf(stored().key), second.fixture.alarms.scheduled.keys.toList())
        assertEquals(listOf(ReminderActionType.POSPONER), pending().map { it.second })
    }

    @Test
    fun `presses on a reminder that core cancelled only remove the notification`() {
        publishAndDie()
        val second = Process()
        second.apply(closed = listOf(ReminderClosure("r", key.vencimiento, 1, ReminderCloseReason.CANCELADO)))

        second.posponer(key)
        second.listo(key)

        assertNothingCreated(second)
    }

    @Test
    fun `presses on a reminder that core stopped listing only remove the notification`() {
        publishAndDie()
        val second = Process()
        second.apply()

        second.posponer(key)
        second.listo(key)

        assertNothingCreated(second)
    }

    @Test
    fun `presses on a reminder cancelled while it sounded only remove the notification`() {
        val first = Process()
        first.apply(reminder("r"))
        first.apply(closed = listOf(ReminderClosure("r", key.vencimiento, 1, ReminderCloseReason.CANCELADO)))
        // La cancelación ya quitó el aviso: una pulsación rezagada llega tarde.
        val second = Process()

        second.posponer(key)
        second.listo(key)

        assertNothingCreated(second)
    }

    @Test
    fun `presses on the old notification leave a rescheduled reminder alone`() {
        publishAndDie()
        val second = Process()
        second.apply(reminder("r", vencimiento = TEST_BASE_SERVER + 3_600).copy(estado = ReminderStatus.PENDIENTE))
        val rescheduled = stored()
        val alarms = second.fixture.alarms.scheduled.toMap()

        second.posponer(key)
        second.listo(key)

        assertEquals(rescheduled, stored())
        assertEquals(alarms, second.fixture.alarms.scheduled.toMap())
        assertEquals(emptyList<Pair<ReminderKey, ReminderActionType>>(), pending())
        assertTrue(shade.isEmpty())
    }

    @Test
    fun `presses on the old notification leave a new cycle that is already sounding`() {
        publishAndDie()
        val second = Process()
        val next = reminder("r", vencimiento = TEST_BASE_SERVER + 3)
        second.apply(next)

        second.listo(key)
        second.posponer(key)

        assertEquals(EntryPhase.SOUNDING, stored().phase)
        assertEquals(emptyList<Pair<ReminderKey, ReminderActionType>>(), pending())
        assertEquals(setOf(next.key), shade.toSet())
    }

    @Test
    fun `an unattended reminder stays actionable across a second restart`() {
        publishAndDie()
        Process()
        clock.advance(5_000)
        val third = Process()

        third.listo(key)

        assertTrue(shade.isEmpty())
        assertEquals(listOf(key to ReminderActionType.VISTO), pending())
    }

    /** El proceso nuevo consulta a Core: el aviso viejo se va sin pulsarlo ni sonar. */
    private fun assertRetiredBy(
        vararg reminders: RemoteReminder,
        closed: List<ReminderClosure> = emptyList(),
    ): Process {
        publishAndDie()
        val second = Process()
        assertEquals(setOf(key), shade.toSet())

        second.apply(*reminders, closed = closed)

        assertTrue(shade.isEmpty())
        assertTrue(second.fixture.player.played.isEmpty())
        return second
    }

    private fun closure(reason: ReminderCloseReason) = ReminderClosure("r", key.vencimiento, 1, reason)

    @Test
    fun `a reminder cancelled after the process died leaves the shade`() {
        assertRetiredBy(closed = listOf(closure(ReminderCloseReason.CANCELADO)))
    }

    @Test
    fun `a reminder seen elsewhere after the process died leaves the shade`() {
        assertRetiredBy(closed = listOf(closure(ReminderCloseReason.VISTO)))
    }

    @Test
    fun `a reminder core stopped listing after the process died leaves the shade`() {
        assertRetiredBy()
    }

    @Test
    fun `a reminder rescheduled after the process died leaves the shade`() {
        val later = reminder("r", vencimiento = TEST_BASE_SERVER + 3_600)
            .copy(estado = ReminderStatus.PENDIENTE)

        val second = assertRetiredBy(later)

        assertEquals(EntryPhase.SCHEDULED, stored().phase)
        assertEquals(listOf(later.key), second.fixture.alarms.scheduled.keys.toList())
    }

    @Test
    fun `a new cycle already sounding replaces the old notification`() {
        publishAndDie()
        val second = Process()
        val next = reminder("r", vencimiento = TEST_BASE_SERVER + 3)

        second.apply(next)

        assertEquals(setOf(next.key), shade.toSet())
        assertEquals(listOf(next.key), second.fixture.player.played.map { it.key })
    }

    @Test
    fun `a reminder cancelled after two restarts leaves the shade`() {
        publishAndDie()
        Process()
        clock.advance(5_000)

        Process().apply(closed = listOf(closure(ReminderCloseReason.CANCELADO)))

        assertTrue(shade.isEmpty())
    }

    @Test
    fun `a notification that is still current stays after the process died`() {
        publishAndDie()
        val second = Process()

        second.apply(reminder("r"))
        second.apply(reminder("r").copy(estado = ReminderStatus.VENCIDO))
        // Fuera de la ventana en que Core debía listarlo, la ausencia no dice nada.
        clock.advance(ReminderEngine.VENCIDO_LIST_MS)
        second.apply()
        second.apply(closed = listOf(closure(ReminderCloseReason.AGOTADO)))

        assertEquals(setOf(key), shade.toSet())
        assertTrue(second.fixture.player.played.isEmpty())
    }

    private fun sounding(tipo: ReminderType) = testRemote(
        "r",
        tipo,
        vencimiento = TEST_BASE_SERVER - 1,
        estado = ReminderStatus.SONANDO,
    )

    @Test
    fun `an alarm or timer that ran out while the process was dead leaves the shade`() {
        for (tipo in listOf(ReminderType.ALARMA, ReminderType.TEMPORIZADOR)) {
            store.state = ReminderState()
            Process().apply(sounding(tipo))
            assertEquals(setOf(key), shade.toSet())
            clock.advance(ReminderEngine.MAX_ALERT_MS)

            val second = Process()

            assertTrue("$tipo", shade.isEmpty())
            assertEquals(EntryPhase.DONE, stored().phase)
            assertTrue(second.fixture.player.played.isEmpty())
        }
    }

    @Test
    fun `an alarm still within its time keeps its notification after the process died`() {
        Process().apply(sounding(ReminderType.ALARMA))
        clock.advance(ReminderEngine.MAX_ALERT_MS - 1)

        Process()

        assertEquals(setOf(key), shade.toSet())
        assertEquals(EntryPhase.SOUNDING, stored().phase)
    }

    /**
     * Se pospone sin red; la alarma local suena y recién entonces Core confirma
     * el posponer con su propio vencimiento. El proceso muere después.
     */
    private fun confirmPostponeWhileSoundingAndDie(): ReminderKey {
        publishAndDie()
        val second = Process()
        second.posponer(key)
        clock.advance(10 * 60_000L)
        second.engine.onLocalAlarm(stored().key)
        val rang = stored().key
        val confirmed = TEST_BASE_SERVER + (clock.now - TEST_BASE_NOW) / 1000 + 60
        val sent = second.engine.takeRunnableActions().single()
        second.engine.onActionOutcome(sent, ReminderActionOutcome.Done(confirmed))
        assertEquals(EntryPhase.SOUNDING, stored().phase)
        assertEquals(confirmed, stored().vencimiento)
        assertTrue(confirmed != rang.vencimiento)
        // Volver a publicar no vuelve a sonar.
        assertEquals(listOf(rang), second.fixture.player.played.map { it.key })
        clock.advance(5_000)
        return stored().key
    }

    @Test
    fun `a postpone confirmed while sounding can still be retired after the process died`() {
        val confirmed = confirmPostponeWhileSoundingAndDie()

        Process().apply(closed = listOf(ReminderClosure("r", confirmed.vencimiento, 2, ReminderCloseReason.CANCELADO)))

        assertTrue(shade.isEmpty())
    }

    @Test
    fun `a postpone confirmed while sounding can still be pressed after the process died`() {
        confirmPostponeWhileSoundingAndDie()
        val third = Process()

        third.listo(shade.single())

        assertTrue(shade.isEmpty())
        assertEquals(listOf(ReminderActionType.VISTO), pending().map { it.second })
    }

    @Test
    fun `conversation idle after the key moved keeps the new key`() {
        val process = Process()
        process.apply(sounding(ReminderType.ALARMA))
        process.posponer(key)
        clock.advance(10 * 60_000L)
        // La conversación silencia la alarma local.
        process.engine.onWakeWordDetected()
        process.engine.onLocalAlarm(stored().key)
        assertTrue(process.fixture.player.played.last().quiet)
        val rang = stored().key
        val confirmed = TEST_BASE_SERVER + (clock.now - TEST_BASE_NOW) / 1000 + 60
        val sent = process.engine.takeRunnableActions().single()
        process.engine.onActionOutcome(sent, ReminderActionOutcome.Done(confirmed))
        val moved = stored().key
        assertTrue(moved != rang)

        process.engine.onConversationIdle()

        assertEquals(setOf(moved), shade.toSet())
        assertEquals(moved, process.engine.activeAlert()?.key)
    }

    @Test
    fun `listo after the tone expired and the process died`() {
        val first = Process()
        first.apply(reminder("r"))
        clock.advance(ReminderEngine.REMINDER_TONE_MS + 1_000)
        first.engine.tick()
        assertEquals(EntryPhase.DONE, stored().phase)
        assertEquals(setOf(key), shade.toSet())

        Process().listo(key)

        assertEquals(listOf(key to ReminderActionType.VISTO), pending())
    }

    @Test
    fun `listo after an alarm preempted it and the process died`() {
        val first = Process()
        first.apply(reminder("r"))
        first.apply(
            reminder("r"),
            testRemote(
                "a",
                ReminderType.ALARMA,
                "alarma",
                vencimiento = TEST_BASE_SERVER - 1,
                estado = ReminderStatus.SONANDO,
            ),
        )
        assertEquals(EntryPhase.DONE, stored().phase)

        Process().listo(key)

        assertTrue(pending().contains(key to ReminderActionType.VISTO))
    }

    @Test
    fun `the unattended mark survives the state file`() {
        val state = ReminderState(
            entries = listOf(entry(oc = "a", phase = EntryPhase.DONE).copy(unattended = true), entry(oc = "b")),
        )

        assertEquals(state, ReminderStateCodec.decode(ReminderStateCodec.encode(state)))
    }
}
