package app.tsukumo.live.reminders

import app.tsukumo.live.core.CoreHttpResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderEnginePostponeTest {
    private val S = TEST_BASE_SERVER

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

    private fun h1(delayMs: Long, waitAfterMs: Long, death: Boolean = false): Int {
        val f = EngineFixture()
        f.apply(S, testRemote(tipo = ReminderType.RECORDATORIO, vencimiento = S + 1))
        f.clock.advance(1_000); f.fire()
        assertEquals(1, f.player.played.size)
        f.engine.userAction(f.engine.visibleAlerts().single().key, ReminderActionType.POSPONER)
        // Sin red hasta 5 s antes de la hora local.
        f.clock.advance(595_000)
        val action = f.engine.takeRunnableActions().single()
        val sendSec = f.sec()
        val due = sendSec + delayMs / 1000 + action.minutos * 60L
        if (death) {
            val persisted = ReminderStateCodec.decode(ReminderStateCodec.encode(f.store.state))!!
            val g = EngineFixture(state = persisted, clock = f.clock, elapsed = f.elapsed)
            g.clock.advance(5_000 + 100); g.fire()
            assertEquals("el pospuesto debe sonar una vez", 1, g.player.played.size)
            g.clock.advance(waitAfterMs); g.fire()
            val st = if (due <= g.sec()) ReminderStatus.SONANDO else ReminderStatus.VENCIDO
            g.apply(g.sec(), testRemote(tipo = ReminderType.RECORDATORIO, vencimiento = due, estado = st, pospuesto = true))
            g.clock.advance(maxOf(0, due - g.sec()) * 1000 + 500); g.fire()
            return g.player.played.size
        }
        f.clock.advance(delayMs)
        f.engine.onActionOutcome(action, ReminderActionOutcome.Retry) // respuesta perdida
        f.clock.advance(5_000 - delayMs + 100); f.fire()
        assertEquals("el pospuesto debe sonar una vez", 2, f.player.played.size)
        f.clock.advance(waitAfterMs); f.fire()
        val st = if (due <= f.sec()) ReminderStatus.SONANDO else ReminderStatus.VENCIDO
        f.apply(f.sec(), testRemote(tipo = ReminderType.RECORDATORIO, vencimiento = due, estado = st, pospuesto = true))
        f.clock.advance(maxOf(0, due - f.sec()) * 1000 + 500); f.fire()
        return f.player.played.size
    }

    /** H1: ultimo reintento cerca de la hora local; Core lo procesa d s despues; respuesta perdida. */
    private fun h1(tipo: ReminderType, d: Long, waitAfter: Long): Int {
        val f = EngineFixture()
        f.apply(S, testRemote(tipo = tipo, vencimiento = S + 1))
        f.clock.advance(1_000); f.fire()
        assertEquals(1, f.player.played.size)
        f.engine.userAction(f.engine.visibleAlerts().single().key, ReminderActionType.POSPONER)
        // sin red hasta 5 s antes de la hora local
        f.clock.advance(595_000)
        val a = f.engine.takeRunnableActions().single()
        f.clock.advance(d * 1000)
        val due = f.sec() + a.minutos * 60L // Core procesa aqui
        f.engine.onActionOutcome(a, ReminderActionOutcome.Retry) // respuesta perdida
        f.clock.advance(5_000 - d * 1000 + 100); f.fire()
        assertEquals("el pospuesto debe sonar una vez", 2, f.player.played.size)
        f.clock.advance(waitAfter); f.fire()
        val st = if (due <= f.sec()) (if (tipo == ReminderType.RECORDATORIO) ReminderStatus.VENCIDO else ReminderStatus.SONANDO) else ReminderStatus.PENDIENTE
        f.apply(f.sec(), testRemote(tipo = tipo, vencimiento = due, estado = st, pospuesto = true))
        f.clock.advance(maxOf(0, due - f.sec()) * 1000 + 500); f.fire()
        return f.player.played.size
    }

    /** H4: pospuesto en otra parte, tras DONE, con vencimiento <= techo. */
    private fun h4(extra: Long, tomado: Long): Int {
        val f = EngineFixture()
        f.apply(S, testRemote(tipo = ReminderType.RECORDATORIO, vencimiento = S + 1))
        f.clock.advance(1_000); f.fire()
        f.engine.userAction(f.engine.visibleAlerts().single().key, ReminderActionType.POSPONER)
        f.clock.advance(tomado)
        val a = f.engine.takeRunnableActions().single()
        val v = f.sec() + a.minutos * 60
        f.engine.onActionOutcome(a, ReminderActionOutcome.Done(v))
        while (f.sec() < v + 1) { f.clock.advance(1_000); f.fire() }
        f.clock.advance(3_000); f.fire()
        assertEquals(2, f.player.played.size)
        val otro = f.sec() + extra
        f.apply(f.sec(), testRemote(tipo = ReminderType.RECORDATORIO, vencimiento = otro, pospuesto = true))
        f.clock.advance(extra * 1000 + 500); f.fire()
        return f.player.played.size
    }

    @Test
    fun `posponer offline schedules a local sound ten minutes later that plays with Core down`() {
        val f = EngineFixture()
        val r = testRemote("r", ReminderType.ALARMA, "despertar",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        f.apply(TEST_BASE_SERVER, r)
        f.engine.userAction(r.key, ReminderActionType.POSPONER, 10)
        val local = f.store.state.entries.single()
        assertEquals(EntryPhase.SCHEDULED, local.phase)
        assertEquals(TEST_BASE_NOW + 600_000, local.triggerAtMillis)
        assertEquals(TEST_BASE_NOW + 600_000, f.alarms.scheduled[local.key])
        val pending = f.store.state.pendingActions.single()
        assertEquals(ReminderActionType.POSPONER, pending.type)

        f.clock.advance(10 * 60_000L)
        f.engine.onLocalAlarm(local.key)
        assertEquals(listOf(r.key, local.key), f.player.played.map { it.key })
    }

    @Test
    fun `posponer adopts Core vencimiento and the same posponer never sounds twice`() {
        val f = EngineFixture()
        val r = testRemote("r", ReminderType.ALARMA, "despertar",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        f.apply(TEST_BASE_SERVER, r)
        f.engine.userAction(r.key, ReminderActionType.POSPONER, 10)
        val local = f.store.state.entries.single()
        f.clock.advance(30_000)
        val action = f.engine.takeRunnableActions().single()
        val coreV = TEST_BASE_SERVER + 601
        f.engine.onActionOutcome(action, ReminderActionOutcome.Done(coreV))

        val adopted = f.store.state.entries.single()
        assertEquals(coreV, adopted.vencimiento)
        val expectedKey = ReminderKey(r.ocurrencia, coreV)
        assertFalse(f.alarms.scheduled.containsKey(local.key))
        assertEquals(TEST_BASE_NOW + 30_000 + (coreV - (TEST_BASE_SERVER + 30)) * 1000L, f.alarms.scheduled[expectedKey])

        val remaining = f.alarms.scheduled.getValue(expectedKey) - f.clock.now
        f.clock.advance(remaining)
        f.engine.onLocalAlarm(expectedKey)
        assertEquals(listOf(r.key, expectedKey), f.player.played.map { it.key })

        // Mientras suena, Core sigue listando la misma ocurrencia: no se calla ni suena dos veces.
        f.clock.advance(60_000)
        val fromCore = testRemote(r.ocurrencia, ReminderType.ALARMA, "despertar",
            vencimiento = coreV, estado = ReminderStatus.SONANDO)
        f.apply(TEST_BASE_SERVER + 31 + 60, fromCore)
        assertEquals(2, f.player.played.size)
        assertEquals(1, f.player.stops)
        assertEquals(expectedKey, f.engine.activeAlert()!!.key)
    }

    @Test
    fun `a postponed alarm keeps sounding when network returns with another vencimiento while pending`() {
        val f = EngineFixture()
        val r = testRemote("r", ReminderType.ALARMA, "despertar",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        f.apply(TEST_BASE_SERVER, r)
        f.engine.userAction(r.key, ReminderActionType.POSPONER, 10)
        val local = f.store.state.entries.single()
        f.clock.advance(10 * 60_000L)
        f.engine.onLocalAlarm(local.key)
        assertEquals(2, f.player.played.size)

        val different = testRemote(r.ocurrencia, ReminderType.ALARMA, "despertar",
            vencimiento = TEST_BASE_SERVER + 601, estado = ReminderStatus.PENDIENTE)
        f.apply(TEST_BASE_SERVER + 600, different)
        assertEquals(2, f.player.played.size)
        assertEquals(1, f.player.stops)
        assertNotNull(f.engine.activeAlert())

        val action = f.engine.takeRunnableActions().single()
        f.engine.onActionOutcome(action, ReminderActionOutcome.Done(TEST_BASE_SERVER + 601))
        assertEquals(2, f.player.played.size)
        assertEquals(1, f.player.stops)
        assertNotNull(f.engine.activeAlert())
    }

    @Test
    fun `local postpone protection lasts only while the action is pending`() {
        val f = EngineFixture()
        val r = testRemote("r", ReminderType.ALARMA, "despertar",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        f.apply(TEST_BASE_SERVER, r)
        f.engine.userAction(r.key, ReminderActionType.POSPONER, 10)
        val local = f.store.state.entries.single()

        // Mientras el posponer está pendiente, Core vacío no lo desprograma.
        f.clock.advance(1_000)
        f.apply(TEST_BASE_SERVER + 1)
        assertTrue(f.store.state.entries.any { it.key == local.key })

        val action = f.engine.takeRunnableActions().single()
        f.engine.onActionOutcome(action, ReminderActionOutcome.Done(local.key.vencimiento))
        f.clock.advance(1_000)
        // Ya entregado, Core manda: si deja de listarlo se desprograma.
        f.apply(TEST_BASE_SERVER + 2)
        assertTrue(f.store.state.entries.none { it.ocurrencia == r.ocurrencia })
        assertFalse(f.alarms.scheduled.containsKey(local.key))
    }

    @Test
    fun `a 404 or 409 on posponer unprograms the local postponed alarm`() {
        val f = EngineFixture()
        val r = testRemote("r", ReminderType.ALARMA, "despertar",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        f.apply(TEST_BASE_SERVER, r)
        f.engine.userAction(r.key, ReminderActionType.POSPONER, 10)
        val local = f.store.state.entries.single()
        val action = f.engine.takeRunnableActions().single()
        f.engine.onActionOutcome(action, ReminderActionOutcome.Gone)
        assertTrue(f.store.state.entries.none { it.ocurrencia == r.ocurrencia })
        assertFalse(f.alarms.scheduled.containsKey(local.key))
    }

    @Test
    fun `a sounding postponed alarm cancelled in Core goes silent`() {
        val f = EngineFixture()
        val r = testRemote("r", ReminderType.ALARMA, "despertar",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        f.apply(TEST_BASE_SERVER, r)
        f.engine.userAction(r.key, ReminderActionType.POSPONER, 10)
        val local = f.store.state.entries.single()
        val action = f.engine.takeRunnableActions().single()
        f.engine.onActionOutcome(action, ReminderActionOutcome.Done(local.key.vencimiento))
        f.clock.advance(10 * 60_000L)
        f.engine.onLocalAlarm(local.key)
        assertEquals(1, f.player.stops)
        assertNotNull(f.engine.activeAlert())

        f.clock.advance(30_000)
        f.apply(TEST_BASE_SERVER + 630)
        assertEquals(2, f.player.stops)
        assertNull(f.engine.activeAlert())
    }

    @Test
    fun `pending posponer sends the remaining minutes with a minimum of one`() {
        val f = EngineFixture()
        val r = testRemote("r", ReminderType.ALARMA, "despertar",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        f.apply(TEST_BASE_SERVER, r)
        f.engine.userAction(r.key, ReminderActionType.POSPONER, 10)
        f.clock.advance(4 * 60_000L)
        assertEquals(6, f.engine.takeRunnableActions().single().minutos)

        val late = EngineFixture()
        val lr = testRemote("l", ReminderType.ALARMA, "despertar",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        late.apply(TEST_BASE_SERVER, lr)
        late.engine.userAction(lr.key, ReminderActionType.POSPONER, 10)
        late.clock.advance(9 * 60_000L + 30_000L)
        assertEquals(1, late.engine.takeRunnableActions().single().minutos)
    }

    @Test
    fun `a posponed sound that already played and was attended is sent as visto`() {
        val f = EngineFixture()
        val r = testRemote("r", ReminderType.ALARMA, "despertar",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        f.apply(TEST_BASE_SERVER, r)
        f.engine.userAction(r.key, ReminderActionType.POSPONER, 10)
        val local = f.store.state.entries.single()
        f.clock.advance(10 * 60_000L)
        f.engine.onLocalAlarm(local.key)
        f.engine.userAction(local.key, ReminderActionType.VISTO)
        val pending = f.store.state.pendingActions.single()
        assertEquals(ReminderActionType.VISTO, pending.type)
        assertEquals(r.key.ocurrencia, pending.key.ocurrencia)
        assertEquals(ReminderActionType.VISTO, f.engine.takeRunnableActions().single().type)
    }

    @Test
    fun `a late posponer response does not revive an occurrence already marked Listo`() {
        val f = EngineFixture()
        val r = testRemote("r", ReminderType.ALARMA, "despertar",
            vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)
        f.apply(TEST_BASE_SERVER, r)
        f.engine.userAction(r.key, ReminderActionType.POSPONER, 10)
        val pospuesto = f.engine.takeRunnableActions().single()
        f.engine.userAction(r.key, ReminderActionType.VISTO)
        // H7: manda el último toque; el visto reemplaza al posponer en vuelo.
        assertEquals(1, f.store.state.pendingActions.size)
        f.engine.onActionOutcome(pospuesto, ReminderActionOutcome.Done(TEST_BASE_SERVER + 600))
        assertTrue(f.alarms.scheduled.isEmpty())
        assertTrue(f.store.state.entries.all { it.phase == EntryPhase.DONE })
        assertEquals(ReminderActionType.VISTO, f.engine.takeRunnableActions().single().type)
    }

    @Test
    fun `a postponed reminder that sounded unattended withdraws its pending action and is not revived`() {
        val (f, local) = postponedAndFinished(ReminderType.RECORDATORIO)
        assertEquals(EntryPhase.DONE, f.store.state.entries.single().phase)
        assertTrue(
            "acciones=${f.store.state.pendingActions}",
            f.store.state.pendingActions.none { it.type == ReminderActionType.POSPONER },
        )
        assertTrue(f.engine.takeRunnableActions().isEmpty())

        val old = testRemote(
            "r",
            ReminderType.RECORDATORIO,
            "despertar",
            vencimiento = TEST_BASE_SERVER - 1,
            estado = ReminderStatus.SONANDO,
        )
        f.clock.advance(1_000)
        f.apply(TEST_BASE_SERVER + 602, old)
        assertEquals(2, f.player.played.size)
        assertEquals(EntryPhase.DONE, f.store.state.entries.single().phase)
        assertTrue(f.alarms.scheduled.isEmpty())
    }

    @Test
    fun `an alarm that sounded unattended after an offline postpone is not revived by the old Core due`() {
        val (f, local) = postponedAndFinished(ReminderType.ALARMA)
        assertEquals(EntryPhase.DONE, f.store.state.entries.single().phase)
        assertTrue(f.store.state.pendingActions.none { it.type == ReminderActionType.POSPONER })
        assertTrue(f.engine.takeRunnableActions().isEmpty())

        val old = testRemote(
            "r",
            ReminderType.ALARMA,
            "despertar",
            vencimiento = TEST_BASE_SERVER - 1,
            estado = ReminderStatus.SONANDO,
        )
        f.clock.advance(1_000)
        f.apply(TEST_BASE_SERVER + 1_202, old)
        assertEquals(2, f.player.played.size)
        assertNull(f.engine.activeAlert())
        assertEquals(local.vencimiento, f.store.state.entries.single().vencimiento)
    }

    @Test
    fun `a posponer response that arrives after the unattended end does not reschedule`() {
        val f = EngineFixture()
        val r = testRemote(
            "r",
            ReminderType.RECORDATORIO,
            "despertar",
            vencimiento = TEST_BASE_SERVER - 1,
            estado = ReminderStatus.SONANDO,
        )
        f.apply(TEST_BASE_SERVER, r)
        f.engine.userAction(r.key, ReminderActionType.POSPONER, 10)
        val local = f.store.state.entries.single()
        val action = f.engine.takeRunnableActions().single()
        f.clock.advance(600_000)
        f.engine.onLocalAlarm(local.key)
        f.clock.advance(ReminderEngine.REMINDER_TONE_MS)
        f.engine.tick()
        assertEquals(EntryPhase.DONE, f.store.state.entries.single().phase)

        val v = TEST_BASE_SERVER + 1_260
        f.engine.onActionOutcome(action, ReminderActionOutcome.Done(v))
        val after = f.store.state.entries.single()
        assertEquals(EntryPhase.DONE, after.phase)
        assertEquals(local.vencimiento, after.vencimiento)
        assertTrue(f.alarms.scheduled.isEmpty())
        assertEquals(2, f.player.played.size)
    }

    @Test
    fun `a 404 or 409 on posponer stops a sounding postponed alarm`() {
        val f = EngineFixture()
        val r = testRemote(
            "r",
            ReminderType.ALARMA,
            "despertar",
            vencimiento = TEST_BASE_SERVER - 1,
            estado = ReminderStatus.SONANDO,
        )
        f.apply(TEST_BASE_SERVER, r)
        f.engine.userAction(r.key, ReminderActionType.POSPONER, 10)
        val local = f.store.state.entries.single()
        f.clock.advance(600_000)
        f.engine.onLocalAlarm(local.key)
        assertEquals(2, f.player.played.size)
        val action = f.engine.takeRunnableActions().single()
        f.engine.onActionOutcome(action, ReminderActionOutcome.Gone)
        assertEquals(2, f.player.stops)
        assertNull(f.engine.activeAlert())
        assertEquals(EntryPhase.DONE, f.store.state.entries.single().phase)
    }

    @Test
    fun `a posponer response arriving while queued reschedules instead of sounding early`() {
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
        f.apply(TEST_BASE_SERVER, a, b)
        f.engine.userAction(b.key, ReminderActionType.POSPONER, 1)
        val local = f.store.state.entries.first { it.ocurrencia == b.ocurrencia }
        assertEquals(EntryPhase.SCHEDULED, local.phase)

        f.clock.advance(60_000)
        f.engine.onLocalAlarm(local.key)
        assertEquals(
            EntryPhase.QUEUED,
            f.store.state.entries.first { it.ocurrencia == b.ocurrencia }.phase,
        )
        val action = f.engine.takeRunnableActions().single()
        val coreV = TEST_BASE_SERVER + 360
        f.engine.onActionOutcome(action, ReminderActionOutcome.Done(coreV))

        val adopted = f.store.state.entries.first { it.ocurrencia == b.ocurrencia }
        assertEquals(EntryPhase.SCHEDULED, adopted.phase)
        assertEquals(ReminderKey(b.ocurrencia, coreV), adopted.key)
        assertTrue(f.alarms.scheduled.containsKey(adopted.key))
    }

    @Test
    fun `a posponer response aligns the new due with the server second`() {
        val clock = TestClock(TEST_BASE_NOW + 503)
        val elapsed = TestElapsed(0)
        val f = EngineFixture(clock = clock, elapsed = elapsed)
        val r = testRemote(
            "r",
            ReminderType.ALARMA,
            "despertar",
            vencimiento = TEST_BASE_SERVER - 1,
            estado = ReminderStatus.SONANDO,
        )
        f.apply(TEST_BASE_SERVER, r)
        f.engine.userAction(r.key, ReminderActionType.POSPONER, 2)
        clock.advance(967)

        val action = f.engine.takeRunnableActions().single()
        assertEquals(2, action.minutos)
        val coreV = TEST_BASE_SERVER + 121
        f.engine.onActionOutcome(action, ReminderActionOutcome.Done(coreV))
        assertEquals(
            TEST_BASE_NOW + 121_000,
            f.alarms.scheduled[ReminderKey(r.ocurrencia, coreV)],
        )
    }

    @Test
    fun `a Gone posponer on a finished visible reminder hides it and blocks a later posponer`() {
        val f = EngineFixture()
        val r = testRemote(
            "r",
            ReminderType.RECORDATORIO,
            "recado",
            vencimiento = TEST_BASE_SERVER - 1,
            estado = ReminderStatus.SONANDO,
        )
        f.apply(TEST_BASE_SERVER, r)
        f.clock.advance(ReminderEngine.REMINDER_TONE_MS)
        f.engine.tick()
        val key = f.store.state.entries.single().key
        assertEquals(EntryPhase.DONE, f.store.state.entries.single().phase)
        assertTrue(f.engine.visibleAlerts().any { it.key == key })

        val action = PendingAction(
            key = key,
            type = ReminderActionType.POSPONER,
            minutos = 1,
            queuedAtMillis = f.clock.now,
        )
        f.engine.onActionOutcome(action, ReminderActionOutcome.Gone)
        assertFalse(f.engine.visibleAlerts().any { it.key.ocurrencia == r.ocurrencia })

        f.engine.userAction(key, ReminderActionType.POSPONER, 1)
        assertTrue(f.store.state.pendingActions.isEmpty())
        assertTrue(f.alarms.scheduled.isEmpty())
    }

    @Test
    fun `a lost posponer response does not reschedule after Listo even across a process death`() {
        val f = fixture()
        val r = alarm("r", vencimiento = baseServer - 1, estado = ReminderStatus.SONANDO)
        f.apply(baseServer, r)
        assertEquals(1, f.player.played.size)
        f.engine.userAction(r.key, ReminderActionType.POSPONER, 10)
        val action = f.engine.takeRunnableActions().single()
        assertEquals(ReminderActionType.POSPONER, action.type)
        val local = f.store.state.entries.single()
        val persisted = ReminderStateCodec.decode(ReminderStateCodec.encode(f.store.state))!!

        // El proceso muere con el posponer enviado sin confirmar.
        val g = fixture(persisted, f.clock, f.elapsed)
        g.clock.advance(local.triggerAtMillis - g.clock.now)
        g.engine.onLocalAlarm(local.key)
        assertEquals(1, g.player.played.size)
        g.clock.advance(ReminderEngine.MAX_ALERT_MS + 1)
        g.engine.tick()
        assertEquals(EntryPhase.DONE, g.store.state.entries.single().phase)
        g.engine.userAction(local.key, ReminderActionType.VISTO)
        // La acción vieja vence o se retira; el vencimiento de Core cabe en
        // el pedido que esta tablet envió.
        g.engine.takeRunnableActions()
        val fromCore = alarm(
            "r",
            vencimiento = action.key.vencimiento + 600 + 30,
            estado = ReminderStatus.PENDIENTE,
        )
        val before = g.player.played.size
        g.apply(g.clock.now / 1000, fromCore)
        assertEquals(before, g.player.played.size)
        assertTrue(g.alarms.scheduled.isEmpty())
        assertEquals(EntryPhase.DONE, g.store.state.entries.single().phase)
    }

    @Test
    fun `a late posponer response after the local postponed sound ended does not reschedule`() {
        val f = fixture()
        val r = alarm("r", vencimiento = baseServer - 1, estado = ReminderStatus.SONANDO, tipo = ReminderType.RECORDATORIO)
        f.apply(baseServer, r)
        f.engine.userAction(r.key, ReminderActionType.POSPONER, 10)
        val local = f.store.state.entries.single()
        val action = f.engine.takeRunnableActions().single()
        f.clock.advance(600_000)
        f.engine.onLocalAlarm(local.key)
        assertEquals(2, f.player.played.size)
        f.clock.advance(ReminderEngine.REMINDER_TONE_MS)
        f.engine.tick()
        assertEquals(EntryPhase.DONE, f.store.state.entries.single().phase)

        val v = baseServer + 1_260
        f.engine.onActionOutcome(action, ReminderActionOutcome.Done(v))
        val after = f.store.state.entries.single()
        assertEquals(EntryPhase.DONE, after.phase)
        assertEquals(local.vencimiento, after.vencimiento)
        assertTrue(f.alarms.scheduled.isEmpty())
        assertEquals(2, f.player.played.size)

        f.clock.advance(300_000)
        f.engine.tick()
        assertEquals(2, f.player.played.size)
    }

    @Test
    fun `pending posponer records its send time and the due ceiling survives the codec`() {
        val f = fixture()
        val r = alarm("r", vencimiento = baseServer - 1, estado = ReminderStatus.SONANDO)
        f.apply(baseServer, r)
        f.engine.userAction(r.key, ReminderActionType.POSPONER, 5)
        f.clock.advance(30_000)
        val action = f.engine.takeRunnableActions().single()
        assertEquals(f.clock.now, action.sentAtMillis)
        val entry = f.store.state.entries.single()
        assertTrue(entry.postponedThrough >= baseServer + 30 + 5 * 60)
        val decoded = ReminderStateCodec.decode(ReminderStateCodec.encode(f.store.state))!!
        assertEquals(action.sentAtMillis, decoded.pendingActions.single().sentAtMillis)
        assertEquals(entry.postponedThrough, decoded.entries.single().postponedThrough)
    }

    @Test
    fun `a posponer processed at the full post deadline with a lost reply sounds at most once`() {
        assertEquals(2, h1(4_000, 4_000))
        assertEquals(2, h1(9_000, 4_000))
    }

    @Test
    fun `the post ceiling also holds when the process dies with the post in flight`() {
        assertEquals(1, h1(9_000, 4_000, death = true))
    }

    @Test
    fun `the posponer ceiling at the tap covers the full post deadline plus rounding`() {
        val f = EngineFixture()
        f.apply(S, testRemote(vencimiento = S - 1, estado = ReminderStatus.SONANDO))
        val tap = f.clock.now
        f.engine.userAction(f.engine.visibleAlerts().single().key, ReminderActionType.POSPONER, 5)
        val entry = f.store.state.entries.single()
        val coreTapSec = (tap + f.store.state.serverOffsetMs) / 1000
        assertTrue(
            "techo=${entry.postponedThrough}",
            entry.postponedThrough >= coreTapSec + 300 + 12,
        )
    }

    @Test
    fun `the posponer ceiling at the send covers the full post deadline plus rounding`() {
        val f = EngineFixture()
        f.apply(S, testRemote(vencimiento = S - 1, estado = ReminderStatus.SONANDO))
        f.engine.userAction(f.engine.visibleAlerts().single().key, ReminderActionType.POSPONER, 5)
        f.clock.advance(30_000)
        val action = f.engine.takeRunnableActions().single()
        val entry = f.store.state.entries.single()
        val sendSec = (f.clock.now + f.store.state.serverOffsetMs) / 1000
        assertTrue(
            "techo=${entry.postponedThrough}",
            entry.postponedThrough >= sendSec + action.minutos * 60 + 12,
        )
    }

    @Test
    fun `the response ceiling is saved`() {
        val f = EngineFixture()
        f.apply(S, testRemote(vencimiento = S - 1, estado = ReminderStatus.SONANDO))
        f.engine.userAction(f.engine.visibleAlerts().single().key, ReminderActionType.POSPONER, 5)
        f.clock.advance(30_000)
        val action = f.engine.takeRunnableActions().single()
        val beyond = f.store.state.entries.single().postponedThrough + 120
        f.engine.onActionOutcome(action, ReminderActionOutcome.Done(beyond))
        val entry = f.store.state.entries.single()
        assertEquals(beyond, entry.postponedThrough)
        val decoded = ReminderStateCodec.decode(ReminderStateCodec.encode(f.store.state))!!
        assertEquals(beyond, decoded.entries.single().postponedThrough)
    }

    @Test
    fun `a new tap keeps the previous ceiling accumulated`() {
        val key = ReminderKey("r", S + 60)
        val high = S + 10_000
        val state = ReminderState(
            entries = listOf(
                ReminderEntry(
                    ocurrencia = "r",
                    tipo = ReminderType.ALARMA,
                    texto = "despertar",
                    vencimiento = key.vencimiento,
                    triggerAtMillis = TEST_BASE_NOW + 60_000,
                    phase = EntryPhase.SCHEDULED,
                    postponedThrough = high,
                ),
            ),
        )
        val f = EngineFixture(state)
        f.engine.userAction(key, ReminderActionType.POSPONER, 1)
        assertTrue(f.store.state.entries.single().postponedThrough >= high)
    }

    @Test
    fun `the last tap is saved and a stale reply does not change its time or state`() {
        val f = EngineFixture()
        f.apply(S, testRemote(vencimiento = S - 1, estado = ReminderStatus.SONANDO))
        f.engine.userAction(f.engine.visibleAlerts().single().key, ReminderActionType.POSPONER, 1)
        f.clock.advance(55_000)
        val first = f.engine.takeRunnableActions().single()
        f.clock.advance(5_100)
        f.fire()
        assertEquals(2, f.player.played.size)
        val tap = f.clock.now
        val currentKey = f.engine.visibleAlerts().single().key
        f.engine.userAction(currentKey, ReminderActionType.POSPONER, 10)
        f.clock.advance(1_000)
        val afterTap = f.store.state.entries.single()
        assertTrue(afterTap.triggerAtMillis - tap > 590_000)
        f.engine.onActionOutcome(first, ReminderActionOutcome.Done(S + 60))
        val afterStale = f.store.state.entries.single()
        assertEquals(afterTap, afterStale)
        assertEquals(
            listOf(10),
            f.store.state.pendingActions
                .filter { it.type == ReminderActionType.POSPONER && it.targetAtMillis == tap + 600_000 }
                .map { it.minutos },
        )
    }

    @Test
    fun `Core ends with the last request and the stale reply changes nothing`() {
        val f = EngineFixture()
        val r = testRemote(vencimiento = S - 1, estado = ReminderStatus.SONANDO)
        f.apply(S, r)
        f.engine.userAction(f.engine.visibleAlerts().single().key, ReminderActionType.POSPONER, 1)
        val posts = mutableListOf<String>()
        val oldV = S + 60
        val newV = S + 600
        var staleTarget = 0L
        var checked = false
        val client = CoreRemindersClient { method, _, _, _, body, _ ->
            if (method == "POST") {
                posts += body.orEmpty()
                if (posts.size == 1) {
                    val key = f.store.state.entries.single().key
                    f.engine.userAction(key, ReminderActionType.POSPONER, 10)
                    staleTarget = f.store.state.entries.single().triggerAtMillis
                    CoreHttpResult(200, """{"vencimiento":$oldV}""")
                } else {
                    val current = f.store.state.entries.single()
                    checked = true
                    assertEquals("la respuesta vieja movió la hora", staleTarget, current.triggerAtMillis)
                    CoreHttpResult(200, """{"vencimiento":$newV}""")
                }
            } else {
                CoreHttpResult(200, """{"servidor":$S,"recordatorios":[]}""")
            }
        }
        val sync = ReminderSync(
            engine = f.engine,
            client = client,
            enrollment = { enrollment },
        )
        assertTrue(sync.drainActions())
        assertTrue(checked)
        assertEquals(2, posts.size)
        assertTrue(posts[1], posts[1].contains("\"minutos\":10"))
        assertEquals(newV, f.store.state.entries.single().vencimiento)
    }

    @Test
    fun `a second tap while Core is down and an old retry is in flight wins`() {
        val f = EngineFixture()
        f.apply(S, testRemote(vencimiento = S + 1))
        f.clock.advance(1_000); f.fire()
        f.engine.userAction(f.engine.visibleAlerts().single().key, ReminderActionType.POSPONER)
        f.clock.advance(600_000); f.fire()
        assertEquals(2, f.player.played.size)
        val first = f.engine.takeRunnableActions().single()
        f.clock.advance(3_000)
        val tap = f.clock.now
        f.engine.userAction(f.engine.visibleAlerts().single().key, ReminderActionType.POSPONER)
        f.clock.advance(7_000)
        f.engine.onActionOutcome(first, ReminderActionOutcome.Retry)
        f.clock.advance(30_000)
        val second = f.engine.takeRunnableActions().single()
        f.engine.onActionOutcome(second, ReminderActionOutcome.Done(f.sec() + second.minutos * 60))
        val entry = f.store.state.entries.single()
        assertTrue(
            "suena a los ${(entry.triggerAtMillis - tap) / 1000}s del toque",
            entry.triggerAtMillis - tap > 590_000,
        )
    }

    @Test
    fun `a superseded mark is cleared so a later tap with the same key is not ignored`() {
        val f = EngineFixture()
        f.apply(S, testRemote("a", vencimiento = S - 1, estado = ReminderStatus.SONANDO))
        val key = f.engine.visibleAlerts().single().key
        f.engine.userAction(key, ReminderActionType.POSPONER)
        val old = f.engine.takeRunnableActions().single()
        val postponedKey = ReminderKey("a", f.store.state.entries.single().vencimiento)
        f.engine.userAction(postponedKey, ReminderActionType.POSPONER)
        val replacement = f.engine.takeRunnableActions().single()
        f.engine.onActionOutcome(replacement, ReminderActionOutcome.Gone)
        f.engine.onActionOutcome(old, ReminderActionOutcome.Retry)
        f.apply(S, testRemote("a", vencimiento = S - 1, estado = ReminderStatus.SONANDO))
        val againKey = f.engine.visibleAlerts().single().key
        assertEquals(key, againKey)
        f.engine.userAction(againKey, ReminderActionType.POSPONER)
        val again = f.engine.takeRunnableActions().single()
        assertEquals(old.actionId, again.actionId)
        f.engine.onActionOutcome(again, ReminderActionOutcome.Done(f.sec() + 600))
        assertTrue(
            "la respuesta del toque repetido se ignoró: ${f.store.state.pendingActions}",
            f.store.state.pendingActions.isEmpty(),
        )
    }

    @Test fun `a reminder postponed with the reply lost after four seconds sounds once more`() = assertEquals(2, h1(ReminderType.RECORDATORIO, 4, 4_000))

    @Test fun `a reminder postponed with the reply lost after one second sounds once more`() = assertEquals(2, h1(ReminderType.RECORDATORIO, 1, 4_000))

    @Test fun `a one minute postpone made elsewhere after done sounds again`() = assertEquals(3, h4(60, 0))

    @Test fun `a one minute postpone made elsewhere sounds when the network came back late`() = assertEquals(3, h4(60, 595_000))

    /** H4b: la respuesta se pierde, suena local, y el dueño pospone 1 min por voz. */
    @Test fun `a lost posponer reply leaves a due ceiling after the local sound`() {
        val f = EngineFixture()
        f.apply(S, testRemote(tipo = ReminderType.RECORDATORIO, vencimiento = S + 1))
        f.clock.advance(1_000); f.fire()
        f.engine.userAction(f.engine.visibleAlerts().single().key, ReminderActionType.POSPONER)
        f.clock.advance(599_000)
        val a = f.engine.takeRunnableActions().single()
        f.engine.onActionOutcome(a, ReminderActionOutcome.Retry)
        f.clock.advance(1_100); f.fire()
        assertEquals(2, f.player.played.size)
        val techo = f.engine.stateSnapshot().entries.single().postponedThrough
        println("H4b techo-ahora=" + (techo - f.sec()))
    }

    /** H7: posponer, primer envio en vuelo, suena?, segundo posponer. */
    @Test fun `a second posponer while the first is in flight keeps its ten minutes`() {
        val f = EngineFixture()
        f.apply(S, testRemote(vencimiento = S + 1))
        f.clock.advance(1_000); f.fire()
        f.engine.userAction(f.engine.visibleAlerts().single().key, ReminderActionType.POSPONER, 1)
        f.clock.advance(55_000)
        val a = f.engine.takeRunnableActions().single()
        val v = f.sec() + a.minutos * 60
        f.clock.advance(5_100); f.fire()
        assertEquals(2, f.player.played.size)
        val toque = f.clock.now
        f.engine.userAction(f.engine.visibleAlerts().single().key, ReminderActionType.POSPONER, 10)
        f.clock.advance(1_000)
        f.engine.onActionOutcome(a, ReminderActionOutcome.Done(v))
        val e = f.engine.stateSnapshot().entries.single()
        println("H7 pend=${f.engine.stateSnapshot().pendingActions.size} suena en ${(e.triggerAtMillis - toque) / 1000}s phase=${e.phase}")
        assertTrue("debe sonar a los 10 min", e.triggerAtMillis - toque > 590_000)
    }

    /** H7b: Core caido; el segundo posponer cae con un reintento en vuelo; Core vuelve a los 30 s. */
    @Test fun `a second posponer with Core down and a retry in flight keeps its ten minutes`() {
        val f = EngineFixture()
        f.apply(S, testRemote(vencimiento = S + 1))
        f.clock.advance(1_000); f.fire()
        f.engine.userAction(f.engine.visibleAlerts().single().key, ReminderActionType.POSPONER)
        f.clock.advance(600_000); f.fire()
        assertEquals(2, f.player.played.size)
        val a = f.engine.takeRunnableActions().single() // reintento, dura hasta 10 s
        f.clock.advance(3_000)
        val toque = f.clock.now
        f.engine.userAction(f.engine.visibleAlerts().single().key, ReminderActionType.POSPONER)
        f.clock.advance(7_000)
        f.engine.onActionOutcome(a, ReminderActionOutcome.Retry)
        f.clock.advance(30_000)
        val b = f.engine.takeRunnableActions().single()
        println("H7b minutos enviados=${b.minutos}")
        f.engine.onActionOutcome(b, ReminderActionOutcome.Done(f.sec() + b.minutos * 60))
        val e = f.engine.stateSnapshot().entries.single()
        assertTrue("suena a los ${(e.triggerAtMillis - toque) / 1000}s del toque", e.triggerAtMillis - toque > 590_000)
    }

    /** H8: posponer y Listo con el posponer en vuelo cuya respuesta se pierde. */
    @Test fun `Listo after a posponer with a lost reply never sounds again`() {
        val f = EngineFixture()
        f.apply(S, testRemote(vencimiento = S + 1))
        f.clock.advance(1_000); f.fire()
        val k = f.engine.visibleAlerts().single().key
        f.engine.userAction(k, ReminderActionType.POSPONER)
        val a = f.engine.takeRunnableActions().single()
        f.clock.advance(1_000)
        f.engine.userAction(k, ReminderActionType.VISTO)
        f.engine.onActionOutcome(a, ReminderActionOutcome.Retry)
        f.apply(f.sec(), testRemote(vencimiento = f.sec() + 600, pospuesto = true))
        repeat(700) { f.clock.advance(1_000); f.fire() }
        assertEquals(1, f.player.played.size)
    }

    /** Red caida: suena a los 10 min exactos, una sola vez, y al volver no repite. */
    @Test fun `an offline posponer sounds once at exactly ten minutes`() {
        val f = EngineFixture()
        f.apply(S, testRemote(vencimiento = S + 1))
        f.clock.advance(1_000); f.fire()
        f.engine.userAction(f.engine.visibleAlerts().single().key, ReminderActionType.POSPONER)
        repeat(599) { f.clock.advance(1_000); f.fire(); f.engine.takeRunnableActions().forEach { a -> f.engine.onActionOutcome(a, ReminderActionOutcome.Retry) } }
        assertEquals(1, f.player.played.size)
        f.clock.advance(1_000); f.fire()
        assertEquals(2, f.player.played.size)
    }

    /** Techo y repeticion: otra ocurrencia no hereda el techo. */
    @Test fun `another repetition does not inherit the due ceiling`() {
        val f = EngineFixture()
        f.apply(S, testRemote("r:1", vencimiento = S + 1))
        f.clock.advance(1_000); f.fire()
        f.engine.userAction(f.engine.visibleAlerts().single().key, ReminderActionType.POSPONER)
        f.apply(f.sec(), testRemote("r:2", vencimiento = S + 30))
        f.clock.advance(30_000); f.fire()
        assertEquals(listOf("r:1", "r:2"), f.player.played.map { it.key.ocurrencia })
    }
}
