package app.tsukumo.live.reminders

import app.tsukumo.live.core.CoreHttpResult
import app.tsukumo.live.core.StoredEnrollment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URL
import java.util.Base64

class ReminderContract2Test {
    private val S = TEST_BASE_SERVER
    private val T = TEST_BASE_NOW
    private fun closure(
        oc: String = "a",
        venc: Long = S + 60,
        revision: Long = 1,
        motivo: ReminderCloseReason,
    ) = ReminderClosure(oc, venc, revision, motivo)

    private fun EngineFixture.applyClosed(
        servidor: Long = S,
        reminders: List<RemoteReminder> = emptyList(),
        closures: List<ReminderClosure>,
    ) = engine.applyPoll(
        engine.beginPoll(),
        RemindersFetch.Ok(ReminderSnapshot(servidor, reminders, closures)),
    )

    private fun soundingFixture(oc: String = "a", started: Long = T): EngineFixture =
        EngineFixture(
            state = stateOf(
                entry(oc = oc, venc = S, trigger = T, phase = EntryPhase.SOUNDING, started = started),
            ),
        )

    private fun recordatorioVisibleFixture(): EngineFixture {
        val f = EngineFixture()
        f.applyList(S, testRemote("r", ReminderType.RECORDATORIO, "recado", vencimiento = S))
        f.elapsed.advance(ReminderEngine.REMINDER_TONE_MS)
        f.clock.advance(ReminderEngine.REMINDER_TONE_MS)
        f.engine.tick()
        assertEquals(EntryPhase.DONE, f.scheduledFor("r").phase)
        assertTrue(f.engine.visibleAlerts().any { it.key.ocurrencia == "r" })
        return f
    }

    @Test
    fun `A cancelado and visto silence sounding entries in any phase and remove the rest`() {
        for (reason in listOf(ReminderCloseReason.CANCELADO, ReminderCloseReason.VISTO)) {
            val sounding = soundingFixture()
            sounding.applyClosed(closures = listOf(closure(motivo = reason)))
            assertEquals(reason.name, EntryPhase.DONE, sounding.scheduledFor("a").phase)
            assertTrue(reason.name, sounding.player.stops >= 1)
            assertNull(reason.name, sounding.engine.activeAlert())

            val scheduled = EngineFixture(state = stateOf(entry(oc = "a", venc = S + 60, trigger = T + 60_000)))
            scheduled.applyClosed(closures = listOf(closure(motivo = reason, venc = S + 60)))
            assertTrue(reason.name, scheduled.store.state.entries.none { it.ocurrencia == "a" })
            assertTrue(reason.name, scheduled.alarms.cancelled.isNotEmpty())

            val deferred = EngineFixture(
                state = stateOf(
                    entry(
                        oc = "a",
                        tipo = ReminderType.RECORDATORIO,
                        venc = S + 60,
                        trigger = T + 60_000,
                        phase = EntryPhase.DEFERRED,
                        dueAt = T + 60_000,
                    ),
                ),
                conversation = { true },
            )
            deferred.applyClosed(closures = listOf(closure(motivo = reason, venc = S + 60)))
            assertTrue(reason.name, deferred.store.state.entries.none { it.ocurrencia == "a" })

            val queued = EngineFixture(
                state = stateOf(
                    entry(oc = "holder", venc = S, trigger = T, phase = EntryPhase.SOUNDING, started = T),
                    entry(oc = "a", venc = S + 60, trigger = T + 60_000, phase = EntryPhase.QUEUED, dueAt = T + 60_000),
                ),
            )
            queued.applyClosed(
                reminders = listOf(testRemote("holder", vencimiento = S, estado = ReminderStatus.SONANDO)),
                closures = listOf(closure(motivo = reason, venc = S + 60)),
            )
            assertTrue(reason.name, queued.store.state.entries.none { it.ocurrencia == "a" })
            assertEquals(reason.name, EntryPhase.SOUNDING, queued.scheduledFor("holder").phase)
        }
    }

    @Test
    fun `A visto or cancelado removes a lingering visible recordatorio alert regardless of age`() {
        for (reason in listOf(ReminderCloseReason.CANCELADO, ReminderCloseReason.VISTO)) {
            val f = recordatorioVisibleFixture()
            f.clock.advance(10 * 60_000L)
            f.elapsed.advance(10 * 60_000L)
            f.engine.tick()
            assertTrue(f.engine.visibleAlerts().any { it.key.ocurrencia == "r" })
            f.applyClosed(S + 10_000, closures = listOf(closure("r", S, 1, reason)))
            assertTrue(reason.name, f.engine.visibleAlerts().none { it.key.ocurrencia == "r" })
            assertEquals(reason.name, EntryPhase.DONE, f.scheduledFor("r").phase)
        }
    }

    @Test
    fun `A agotado is not a cancellation for sounding queued and deferred entries`() {
        val sounding = soundingFixture(started = T - 10_000)
        sounding.applyClosed(closures = listOf(closure(venc = S, motivo = ReminderCloseReason.AGOTADO)))
        assertEquals(EntryPhase.SOUNDING, sounding.scheduledFor("a").phase)
        assertEquals(0, sounding.player.stops)
        assertNotNull(sounding.engine.activeAlert())

        val queued = EngineFixture(
            state = stateOf(
                entry(oc = "holder", venc = S, trigger = T, phase = EntryPhase.SOUNDING, started = T),
                entry(oc = "a", venc = S + 60, trigger = T + 60_000, phase = EntryPhase.QUEUED, dueAt = T + 60_000),
            ),
        )
        queued.applyClosed(
            reminders = listOf(testRemote("holder", vencimiento = S, estado = ReminderStatus.SONANDO)),
            closures = listOf(closure(venc = S + 60, motivo = ReminderCloseReason.AGOTADO)),
        )
        assertEquals(EntryPhase.QUEUED, queued.scheduledFor("a").phase)
        assertTrue(queued.store.state.entries.any { it.ocurrencia == "a" })

        val deferred = EngineFixture(
            state = stateOf(
                entry(
                    oc = "a",
                    tipo = ReminderType.RECORDATORIO,
                    venc = S + 60,
                    trigger = T + 60_000,
                    phase = EntryPhase.DEFERRED,
                    dueAt = T + 60_000,
                ),
            ),
            conversation = { true },
        )
        deferred.applyClosed(closures = listOf(closure(venc = S + 60, motivo = ReminderCloseReason.AGOTADO)))
        assertEquals(EntryPhase.DEFERRED, deferred.scheduledFor("a").phase)
    }

    @Test
    fun `A agotado makes a due scheduled entry sound within the late window and removes future ones`() {
        val due = EngineFixture(
            state = stateOf(
                entry(oc = "a", venc = S - 30, trigger = T - 30_000, phase = EntryPhase.SCHEDULED),
            ),
        )
        due.applyClosed(closures = listOf(closure(venc = S - 30, motivo = ReminderCloseReason.AGOTADO)))
        assertTrue(due.store.state.entries.any { it.ocurrencia == "a" })
        assertTrue(due.player.played.any { it.key.ocurrencia == "a" })
        assertNotNull(due.engine.activeAlert())

        val future = EngineFixture(
            state = stateOf(entry(oc = "a", venc = S + 60, trigger = T + 60_000)),
        )
        future.applyClosed(closures = listOf(closure(venc = S + 60, motivo = ReminderCloseReason.AGOTADO)))
        assertTrue(future.store.state.entries.none { it.ocurrencia == "a" })
        assertTrue(future.alarms.cancelled.isNotEmpty())

        val tooLate = EngineFixture(
            state = stateOf(
                entry(
                    oc = "a",
                    venc = S - 4000,
                    trigger = T - 4_000_000,
                    phase = EntryPhase.SCHEDULED,
                ),
            ),
        )
        tooLate.applyClosed(closures = listOf(closure(venc = S - 4000, motivo = ReminderCloseReason.AGOTADO)))
        assertTrue(tooLate.alarms.scheduled.keys.none { it.ocurrencia == "a" })
        assertNull(tooLate.engine.activeAlert())
    }

    @Test
    fun `A a closed unknown occurrence is never created and pending local actions win`() {
        val empty = EngineFixture()
        empty.applyClosed(closures = listOf(closure("ghost", S, 1, ReminderCloseReason.CANCELADO)))
        assertTrue(empty.store.state.entries.isEmpty())
        assertTrue(empty.player.played.isEmpty())

        val pending = EngineFixture(
            state = stateOf(
                entry(oc = "a", venc = S + 60, trigger = T + 60_000),
                pending = listOf(action(oc = "a", venc = S + 60, type = ReminderActionType.POSPONER)),
            ),
        )
        pending.applyClosed(closures = listOf(closure("a", S + 60, 1, ReminderCloseReason.CANCELADO)))
        assertTrue(pending.store.state.entries.any { it.ocurrencia == "a" })
        assertEquals(EntryPhase.SCHEDULED, pending.scheduledFor("a").phase)
    }

    @Test
    fun `M5 the newest closure revision wins in either order`() {
        for (reversed in listOf(false, true)) {
            val sounding = soundingFixture()
            val closures = if (reversed) {
                listOf(
                    closure(venc = S, revision = 1, motivo = ReminderCloseReason.AGOTADO),
                    closure(venc = S, revision = 2, motivo = ReminderCloseReason.CANCELADO),
                )
            } else {
                listOf(
                    closure(venc = S, revision = 2, motivo = ReminderCloseReason.CANCELADO),
                    closure(venc = S, revision = 1, motivo = ReminderCloseReason.AGOTADO),
                )
            }
            sounding.applyClosed(closures = closures)
            assertEquals(
                "reversed=$reversed",
                EntryPhase.DONE,
                sounding.scheduledFor("a").phase,
            )
            assertTrue("reversed=$reversed", sounding.player.stops >= 1)
        }
    }

    @Test
    fun `M6 agotado does not remove a lingering finished recordatorio alert`() {
        val f = recordatorioVisibleFixture()
        f.applyClosed(S + 300, closures = listOf(closure("r", S, 1, ReminderCloseReason.AGOTADO)))
        assertTrue(f.engine.visibleAlerts().any { it.key.ocurrencia == "r" })
    }

    @Test
    fun `M9 posponer raises a future vencimiento by one second`() {
        val f = EngineFixture()
        f.applyList(S, testRemote("a", vencimiento = S + 3600))
        f.engine.userAction(f.scheduledFor("a").key, ReminderActionType.POSPONER, 10)
        val entry = f.store.state.entries.single()
        assertEquals(S + 3601, entry.vencimiento)
        assertEquals(S + 3601, f.store.state.pendingActions.single().hasta)
    }

    @Test
    fun `A without cerrados the old absence rule still applies`() {
        val f = EngineFixture()
        f.apply(S, testRemote("a", vencimiento = S + 60))
        f.applyList(S + 1)
        assertTrue(f.store.state.entries.none { it.ocurrencia == "a" })
    }

    @Test
    fun `B posponer fixes hasta and base at tap and they survive a restart`() {
        val f = EngineFixture()
        val r = testRemote("r", vencimiento = S - 1, estado = ReminderStatus.SONANDO)
        f.applyList(S, r)
        f.engine.userAction(r.key, ReminderActionType.POSPONER, 10)
        val local = f.store.state.entries.single()
        val pending = f.store.state.pendingActions.single()
        assertEquals(local.vencimiento, pending.hasta)
        assertEquals(r.vencimiento, pending.expectedVencimiento)

        val raw = ReminderStateCodec.encode(f.store.state)
        val decoded = ReminderStateCodec.decode(raw)!!
        assertEquals(pending.hasta, decoded.pendingActions.single().hasta)
        assertEquals(pending.expectedVencimiento, decoded.pendingActions.single().expectedVencimiento)

        val g = EngineFixture(state = decoded)
        val runnable = g.engine.takeRunnableActions().single()
        assertEquals(pending.hasta, runnable.hasta)
        assertEquals(pending.expectedVencimiento, runnable.expectedVencimiento)
    }

    @Test
    fun `B outdated different vencimiento retries immediately with that base and the same hasta`() {
        val f = EngineFixture()
        val r = testRemote("r", vencimiento = S - 1, estado = ReminderStatus.SONANDO)
        f.applyList(S, r)
        f.engine.userAction(r.key, ReminderActionType.POSPONER, 10)
        val hasta = f.store.state.entries.single().vencimiento
        var action = f.engine.takeRunnableActions().single()
        val seen = listOf(S + 10, S + 20, S + 30, S + 40)
        for ((i, v) in seen.withIndex()) {
            f.engine.onActionOutcome(action, ReminderActionOutcome.Outdated(v))
            val pending = f.store.state.pendingActions.single()
            assertEquals(v, pending.expectedVencimiento)
            assertEquals(hasta, pending.hasta)
            assertEquals(i + 1, pending.attempts)
            if (i < ReminderEngine.MAX_STALE_POSTPONE_RETRIES) {
                assertEquals(T, pending.nextAttemptAtMillis)
                action = f.engine.takeRunnableActions().single()
                assertEquals(v, action.expectedVencimiento)
                assertEquals(hasta, action.hasta)
            } else {
                assertTrue(pending.nextAttemptAtMillis > T)
                assertTrue(f.engine.takeRunnableActions().isEmpty())
            }
        }
    }

    @Test
    fun `B outdated Core vencimiento at or beyond hasta discards the action and adopts Core`() {
        val f = EngineFixture()
        val r = testRemote("r", vencimiento = S - 1, estado = ReminderStatus.SONANDO)
        f.applyList(S, r)
        f.engine.userAction(r.key, ReminderActionType.POSPONER, 10)
        val hasta = f.store.state.entries.single().vencimiento
        val action = f.engine.takeRunnableActions().single()
        f.engine.onActionOutcome(action, ReminderActionOutcome.Outdated(hasta + 60))
        assertTrue(f.store.state.pendingActions.isEmpty())
        assertEquals(hasta + 60, f.store.state.entries.single().vencimiento)
        assertEquals(ReminderKey("r", hasta + 60), f.store.state.entries.single().key)

        val equal = EngineFixture()
        val r2 = testRemote("r", vencimiento = S - 1, estado = ReminderStatus.SONANDO)
        equal.applyList(S, r2)
        equal.engine.userAction(r2.key, ReminderActionType.POSPONER, 10)
        val hasta2 = equal.store.state.entries.single().vencimiento
        val action2 = equal.engine.takeRunnableActions().single()
        equal.engine.onActionOutcome(action2, ReminderActionOutcome.Outdated(hasta2))
        assertTrue(equal.store.state.pendingActions.isEmpty())
        assertEquals(hasta2, equal.store.state.entries.single().vencimiento)
    }

    @Test
    fun `B outdated with the same vencimiento is treated as Gone and drops the local alarm`() {
        val f = EngineFixture()
        val r = testRemote("r", vencimiento = S - 1, estado = ReminderStatus.SONANDO)
        f.applyList(S, r)
        f.engine.userAction(r.key, ReminderActionType.POSPONER, 10)
        val action = f.engine.takeRunnableActions().single()
        f.engine.onActionOutcome(action, ReminderActionOutcome.Outdated(r.vencimiento))
        assertTrue(f.store.state.pendingActions.isEmpty())
        assertTrue(f.store.state.entries.none { it.ocurrencia == "r" })
        assertTrue(f.alarms.scheduled.isEmpty())
    }

    @Test
    fun `B retry keeps the ordered action, its hasta and the local sound`() {
        val f = EngineFixture()
        val r = testRemote("r", vencimiento = S - 1, estado = ReminderStatus.SONANDO)
        f.applyList(S, r)
        f.engine.userAction(r.key, ReminderActionType.POSPONER, 10)
        val action = f.engine.takeRunnableActions().single()
        f.engine.onActionOutcome(action, ReminderActionOutcome.Retry)
        val pending = f.store.state.pendingActions.single()
        assertEquals(action.hasta, pending.hasta)
        assertEquals(action.expectedVencimiento, pending.expectedVencimiento)
        assertTrue(f.store.state.entries.any { it.ocurrencia == "r" && it.phase == EntryPhase.SCHEDULED })
        f.clock.advance(10 * 60_000L)
        f.engine.onLocalAlarm(f.store.state.entries.single().key)
        assertEquals(2, f.player.played.size)
    }

    private class OldCodec {
        private fun b64(text: String): String =
            Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))
        private fun unb64(raw: String): String? = try {
            String(Base64.getDecoder().decode(raw), Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            null
        }
        fun encode(state: ReminderState): String {
            val out = StringBuilder("v2\n")
            out.append("C\t").append(state.serverOffsetMs).append('\t')
                .append(if (state.actionsPaused) "1" else "0").append('\t')
                .append(state.savedElapsedRealtimeMs).append('\n')
            for (e in state.entries) {
                out.append("E\t").append(b64(e.ocurrencia)).append('\t')
                    .append(e.vencimiento).append('\t').append(e.tipo.name).append('\t')
                    .append(b64(e.texto)).append('\t').append(e.triggerAtMillis).append('\t')
                    .append(e.phase.name).append('\t').append(e.dueAtMillis).append('\t')
                    .append(if (e.quiet) "1" else "0").append('\t')
                    .append(e.startedAtMillis).append('\t').append(e.endedAtMillis).append('\t')
                    .append(e.postponedThrough).append('\n')
            }
            for (a in state.pendingActions) {
                out.append("P\t").append(b64(a.key.ocurrencia)).append('\t')
                    .append(a.key.vencimiento).append('\t').append(a.type.name).append('\t')
                    .append(a.minutos).append('\t').append(a.queuedAtMillis).append('\t')
                    .append(a.attempts).append('\t').append(a.nextAttemptAtMillis).append('\t')
                    .append(a.targetAtMillis).append('\t').append(a.sentAtMillis).append('\n')
            }
            return out.toString()
        }
        fun decode(raw: String): ReminderState? {
            if (raw.isEmpty()) return ReminderState()
            val lines = raw.split('\n').map { it.trimEnd('\r') }.filter { it.isNotEmpty() }
            if (lines.firstOrNull() != "v2") return null
            val entries = mutableListOf<ReminderEntry>()
            val pending = mutableListOf<PendingAction>()
            var offset = 0L
            var paused = false
            var saved = -1L
            for (line in lines.drop(1)) {
                val f = line.split('\t')
                when (f[0]) {
                    "C" -> if (f.size >= 3) {
                        offset = f[1].toLongOrNull() ?: offset
                        paused = f[2] == "1"
                        if (f.size >= 4) saved = f[3].toLongOrNull() ?: saved
                    }
                    "E" -> {
                        if (f.size != 11 && f.size != 12) continue
                        val oc = unb64(f[1]) ?: continue
                        val venc = f[2].toLongOrNull() ?: continue
                        val tipo = runCatching { ReminderType.valueOf(f[3]) }.getOrNull() ?: continue
                        val texto = unb64(f[4]) ?: continue
                        val trigger = f[5].toLongOrNull() ?: continue
                        val phase = runCatching { EntryPhase.valueOf(f[6]) }.getOrNull() ?: continue
                        val due = f[7].toLongOrNull() ?: continue
                        val quiet = f[8] == "1"
                        val started = f[9].toLongOrNull() ?: continue
                        val ended = f[10].toLongOrNull() ?: continue
                        val through = if (f.size >= 12) f[11].toLongOrNull() ?: continue else 0L
                        entries += ReminderEntry(oc, tipo, texto, venc, trigger, phase, due, quiet, started, ended, through)
                    }
                    "P" -> {
                        if (f.size != 9 && f.size != 10) continue
                        val oc = unb64(f[1]) ?: continue
                        val venc = f[2].toLongOrNull() ?: continue
                        val type = runCatching { ReminderActionType.valueOf(f[3]) }.getOrNull() ?: continue
                        val min = f[4].toIntOrNull() ?: continue
                        val queued = f[5].toLongOrNull() ?: continue
                        val attempts = f[6].toIntOrNull() ?: continue
                        val next = f[7].toLongOrNull() ?: continue
                        val target = f[8].toLongOrNull() ?: continue
                        val sent = if (f.size >= 10) f[9].toLongOrNull() ?: continue else 0L
                        pending += PendingAction(ReminderKey(oc, venc), type, min, queued, attempts, next, target, sent)
                    }
                }
            }
            return ReminderState(entries, pending, offset, paused, saved)
        }
    }

    private val oldCodec = OldCodec()

    @Test
    fun `E the previous app decoder reads the new file without losing entries or actions`() {
        val state = ReminderState(
            entries = listOf(entry(oc = "a", venc = S + 60)),
            pendingActions = listOf(
                action(oc = "a", venc = S + 60, type = ReminderActionType.POSPONER).copy(
                    hasta = S + 660,
                    expectedVencimiento = S + 60,
                ),
            ),
            serverOffsetMs = 123L,
            actionsPaused = true,
            savedElapsedRealtimeMs = 456L,
            listedSounding = setOf("a", "b:2"),
        )
        val raw = ReminderStateCodec.encode(state)
        val old = oldCodec.decode(raw)
        assertNotNull(old)
        assertEquals(state.entries, old!!.entries)
        assertEquals(state.pendingActions.map { it.copy(hasta = null, expectedVencimiento = null) }, old.pendingActions)
        assertEquals(state.serverOffsetMs, old.serverOffsetMs)
        assertEquals(state.actionsPaused, old.actionsPaused)
        assertEquals(state.savedElapsedRealtimeMs, old.savedElapsedRealtimeMs)
    }

    @Test
    fun `E the new decoder reads an old file and sends an old action in the old form`() {
        val oldState = ReminderState(
            pendingActions = listOf(action(oc = "a", venc = S + 60, type = ReminderActionType.POSPONER)),
        )
        val raw = oldCodec.encode(oldState)
        val decoded = ReminderStateCodec.decode(raw)!!
        assertEquals(oldState.entries, decoded.entries)
        assertEquals(oldState.pendingActions, decoded.pendingActions)
        assertNull(decoded.pendingActions.single().hasta)
        assertNull(decoded.pendingActions.single().expectedVencimiento)
        assertTrue(decoded.listedSounding.isEmpty())

        val f = EngineFixture(state = decoded)
        val bodies = mutableListOf<String>()
        val client = CoreRemindersClient(
            transport = { _, _, _, _, body, _ ->
                bodies += body ?: ""
                CoreHttpResult(200, "{}")
            },
        )
        val enrollment = StoredEnrollment(
            URL("https://127.0.0.1:8443"),
            "sha256/" + "A".repeat(43) + "=",
            "ab".repeat(32),
            false,
        )
        val sync = ReminderSync(
            engine = f.engine,
            client = client,
            enrollment = { enrollment },
        )
        sync.drainActions()
        assertEquals(listOf("""{"minutos":10}"""), bodies)
        assertTrue(f.store.state.pendingActions.isEmpty())
    }

    @Test
    fun `B an ordered action is sent with minutos vencimiento and hasta`() {
        val f = EngineFixture()
        val r = testRemote("r", vencimiento = S - 1, estado = ReminderStatus.SONANDO)
        f.applyList(S, r)
        f.engine.userAction(r.key, ReminderActionType.POSPONER, 10)
        val local = f.store.state.entries.single()
        val bodies = mutableListOf<String>()
        val client = CoreRemindersClient(
            transport = { _, _, _, _, body, _ ->
                bodies += body ?: ""
                CoreHttpResult(200, """{"vencimiento":${local.vencimiento}}""")
            },
        )
        val enrollment = StoredEnrollment(
            URL("https://127.0.0.1:8443"),
            "sha256/" + "A".repeat(43) + "=",
            "ab".repeat(32),
            false,
        )
        val sync = ReminderSync(
            engine = f.engine,
            client = client,
            enrollment = { enrollment },
        )
        sync.drainActions()
        assertEquals(
            listOf("""{"minutos":10,"vencimiento":${r.vencimiento},"hasta":${local.vencimiento}}"""),
            bodies,
        )
    }

    @Test
    fun `B synced outdated response retries immediately with Core base and the same hasta`() {
        val f = EngineFixture()
        val r = testRemote("r", vencimiento = S - 1, estado = ReminderStatus.SONANDO)
        f.applyList(S, r)
        f.engine.userAction(r.key, ReminderActionType.POSPONER, 10)
        val hasta = f.store.state.entries.single().vencimiento
        val bodies = mutableListOf<String>()
        val client = CoreRemindersClient(
            transport = { _, _, _, _, body, _ ->
                bodies += body ?: ""
                if (bodies.size == 1) {
                    CoreHttpResult(
                        409,
                        """{"error":"desactualizado","vencimiento":${S + 50},"revision":1}""",
                    )
                } else {
                    CoreHttpResult(200, """{"vencimiento":$hasta}""")
                }
            },
        )
        val enrollment = StoredEnrollment(
            URL("https://127.0.0.1:8443"),
            "sha256/" + "A".repeat(43) + "=",
            "ab".repeat(32),
            false,
        )
        val sync = ReminderSync(
            engine = f.engine,
            client = client,
            enrollment = { enrollment },
        )
        sync.drainActions()
        assertEquals(
            listOf(
                """{"minutos":10,"vencimiento":${r.vencimiento},"hasta":$hasta}""",
                """{"minutos":10,"vencimiento":${S + 50},"hasta":$hasta}""",
            ),
            bodies,
        )
        assertTrue(f.store.state.pendingActions.isEmpty())
        assertEquals(hasta, f.store.state.entries.single().vencimiento)
    }

    @Test
    fun `D Core sounding occurrences survive a process restart through the state file`() {
        val key = ReminderKey("q", S + 60)
        val initial = stateOf(
            entry(oc = "q", venc = S + 60, trigger = T + 60_000, phase = EntryPhase.SCHEDULED),
            pending = listOf(
                PendingAction(
                    key,
                    ReminderActionType.POSPONER,
                    queuedAtMillis = T,
                ),
            ),
        )
        val first = EngineFixture(state = initial)
        first.applyClosed(
            S,
            reminders = listOf(testRemote("q", vencimiento = S + 60, estado = ReminderStatus.SONANDO)),
            closures = emptyList(),
        )
        val raw = ReminderStateCodec.encode(first.store.state)
        val decoded = ReminderStateCodec.decode(raw)!!
        assertTrue(decoded.listedSounding.contains("q"))
        val second = EngineFixture(
            state = decoded,
            clock = TestClock(T + 4 * 60_000L),
            elapsed = TestElapsed(0L),
        )
        assertEquals(EntryPhase.SCHEDULED, second.scheduledFor("q").phase)
        assertTrue(second.alarms.scheduled.containsKey(key))
    }
}
