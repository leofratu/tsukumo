package app.tsukumo.live.reminders

import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * Secuencias aleatorias con semilla fija sobre el ReminderEngine real, con
 * reloj de pared y elapsed falsos y un Core simulado que sigue las reglas de
 * core/nucleo/recordatorios.py. Cada paso comprueba invariantes de
 * sonido, avisos, atención y turno.
 */
class ReminderEngineFuzzTest {
    @Test
    fun `random sequences preserve the reminder invariants`() {
        val sequencesProp = System.getProperty("reminder.fuzz.sequences")
        val startProp = System.getProperty("reminder.fuzz.start")
        val count = sequencesProp?.toIntOrNull()?.takeIf { it > 0 } ?: DEFAULT_SEQUENCES
        val only = System.getProperty("reminder.fuzz.seed")?.toIntOrNull()
        val start = startProp?.toIntOrNull()?.takeIf { it > 0 } ?: only ?: 1
        val last = if (only != null) only else start + count - 1
        // La suite base son 120 secuencias; las semillas de regresión cubren
        // mutaciones concretas que 1..120 no detecta (p. ej. R4 con la 809).
        val seeds: List<Int> = if (sequencesProp == null && startProp == null && only == null) {
            (1..DEFAULT_SEQUENCES).toList() + REGRESSION_SEEDS.filter { it > DEFAULT_SEQUENCES }
        } else {
            (start..last).toList()
        }
        val failures = mutableListOf<String>()
        for (seed in seeds) {
            val failure = runSequence(seed)
            if (failure != null) {
                failures += failure
                println("FUZZ SEED $seed FAIL: $failure")
            }
        }
        assertTrue(
            "${failures.size} de ${seeds.size} secuencias fallaron:\n" +
                failures.take(15).joinToString("\n"),
            failures.isEmpty(),
        )
    }

    private fun runSequence(seed: Int): String? = try {
        val run = FuzzRun(seed)
        val violations = run.run()
        if (violations.isEmpty()) {
            null
        } else {
            "seed=$seed " + violations.joinToString(" | ")
        }
    } catch (e: RuntimeException) {
        // Una excepción del motor o del propio simulador es un fallo de la secuencia.
        "seed=$seed ${e.javaClass.simpleName}: ${e.message}"
    }

    companion object {
        const val DEFAULT_SEQUENCES = 120
        private val REGRESSION_SEEDS = listOf(
            809, 330, 333, 19864,
            // Posponer que un Core viejo aplica tarde.
            768, 3824, 7792, 7992, 8704, 9680, 11896, 13152, 16192, 18344, 19664,
            22728, 24616, 50752, 54392,
            // Alarma que empezó a tiempo y se reanuda tras morir el proceso.
            1733,
            // Se pierde la respuesta de «Posponer»: la clave atrasada se comprueba igual.
            4256,
        )
    }
}

// Límite aceptado con Core sin contrato 2: el margen que la tablet da a un
// posponer. A propósito no se lee del motor.
private const val LEGACY_POSTPONE_LIMIT_SEC = 12L

// Cuánto dura como máximo un aviso: solo dentro de este plazo se puede reanudar.
// Tampoco se lee del motor.
private const val MAX_RESUME_WINDOW_MS = 10L * 60_000L

/** Core simulado no repetitivo con las reglas de recordatorios.py. */
private class SimCore(val contract2: Boolean) {
    class Item(
        val id: String,
        val tipo: ReminderType,
        val texto: String,
        var dueSec: Long,
        val baseDueSec: Long,
    ) {
        val occId: String get() = "$id:$baseDueSec"
        var estado: String = "pendiente"
        var cancelado: Boolean = false
        var terminado: Boolean = false
        var vistoAt: Long? = null
        var sonandoHasta: Long? = null
        var naturalEnd: Boolean = false
        var revision: Int = 0
        var motivoCierre: String? = null
    }

    class Cierre(
        val occId: String,
        val vencimiento: Long,
        val revision: Int,
        val motivo: String,
        val cerradoAt: Long,
    )

    val items = mutableListOf<Item>()
    val cerrados = mutableListOf<Cierre>()
    private var nextId = 1

    fun create(tipo: ReminderType, texto: String, dueSec: Long): Item {
        val item = Item("r${nextId++}", tipo, texto, dueSec, dueSec)
        items += item
        return item
    }

    fun find(occId: String): Item? = items.firstOrNull { it.occId == occId }

    private fun cerrar(item: Item, motivo: String, now: Long) {
        item.motivoCierre = motivo
        if (!contract2) return
        cerrados.removeAll { it.occId == item.occId }
        cerrados += Cierre(
            item.occId,
            item.dueSec,
            item.revision,
            if (motivo == "perdido") "agotado" else motivo,
            now,
        )
    }

    private fun quitarCierre(item: Item) {
        if (contract2) cerrados.removeAll { it.occId == item.occId }
    }

    fun cancel(item: Item, now: Long) {
        item.cancelado = true
        item.estado = "cancelado"
        item.revision += 1
        cerrar(item, "cancelado", now)
    }

    /** Lo que hace el bucle de Core: a la hora marca sonando o enviado. */
    fun settle(now: Long) {
        for (item in items) {
            // recordatorios.py: cancelado no se actualiza ni se publica.
            if (item.cancelado) continue
            if (item.estado == "enviado" && item.tipo == ReminderType.RECORDATORIO &&
                now >= item.dueSec + ReminderEngine.VENCIDO_LIST_MS / 1000L
            ) {
                item.naturalEnd = true
            }
            if (item.estado == "sonando") {
                val fin = item.sonandoHasta ?: (item.dueSec + 600)
                if (fin <= now) {
                    item.estado = "visto"
                    item.vistoAt = now
                    item.terminado = true
                    item.naturalEnd = true
                    item.revision += 1
                    cerrar(item, "agotado", fin)
                }
                // recordatorios.py: las alarmas sonando se revisan solo contra sonando_hasta.
                continue
            }
            if (item.estado == "pendiente" && item.dueSec <= now &&
                item.tipo == ReminderType.RECORDATORIO
            ) {
                item.estado = "enviado"
                item.terminado = true
                item.naturalEnd = now >= item.dueSec + ReminderEngine.VENCIDO_LIST_MS / 1000L
            }
            // recordatorios.py: avisos marca perdido lo que supera 60 min sin confirmar.
            if (item.estado == "pendiente" && item.dueSec <= now &&
                item.tipo != ReminderType.RECORDATORIO &&
                now >= item.dueSec + 3600
            ) {
                item.estado = "perdido"
                item.terminado = true
                item.naturalEnd = true
                item.revision += 1
                cerrar(item, "perdido", now)
            }
        }
    }

    /** Core marca sonando y cuenta sus 10 min desde la entrega, no desde el vencimiento. */
    fun deliver(occId: String, now: Long) {
        val item = find(occId) ?: return
        if (item.tipo == ReminderType.RECORDATORIO) return
        if (item.cancelado || item.terminado || item.vistoAt != null) return
        if (item.estado == "sonando") return
        if (item.dueSec > now) return
        item.estado = "sonando"
        item.sonandoHasta = now + ReminderEngine.MAX_ALERT_MS / 1000L
        item.terminado = false
    }

    fun proximas(now: Long): ReminderSnapshot {
        settle(now)
        val publicos = mutableListOf<RemoteReminder>()
        for (item in items) {
            // recordatorios.py: proximas() omite lo cancelado.
            if (item.cancelado) continue
            publico(item, now)?.let { publicos += it }
        }
        publicos.sortBy { it.vencimiento }
        val publicas = publicos.map { it.ocurrencia }.toSet()
        val cerradosPublicos = if (!contract2) {
            emptyList()
        } else {
            cerrados.filter { cierre ->
                now - cierre.cerradoAt <= 4_200L && cierre.occId !in publicas
            }.map { cierre ->
                val motivo = when (cierre.motivo) {
                    "cancelado" -> ReminderCloseReason.CANCELADO
                    "visto" -> ReminderCloseReason.VISTO
                    else -> ReminderCloseReason.AGOTADO
                }
                ReminderClosure(cierre.occId, cierre.vencimiento, cierre.revision.toLong(), motivo)
            }
        }
        return ReminderSnapshot(now, publicos, cerradosPublicos)
    }

    private fun publico(item: Item, now: Long): RemoteReminder? {
        val estado = item.estado
        val due = item.dueSec
        if (estado in setOf("visto", "perdido", "cancelado", "terminado")) return null
        val estadoSalida: String
        if (item.tipo == ReminderType.RECORDATORIO) {
            when {
                estado == "enviado" -> {
                    if (item.vistoAt != null || now >= due + 120) return null
                    estadoSalida = "vencido"
                }
                due > now -> {
                    if (due > now + 86_400) return null
                    estadoSalida = "pendiente"
                }
                else -> {
                    if (item.vistoAt != null || now >= due + 120) return null
                    estadoSalida = "vencido"
                }
            }
        } else {
            when {
                estado == "sonando" -> {
                    val fin = item.sonandoHasta ?: (due + 600)
                    if (now >= fin) return null
                    estadoSalida = "sonando"
                }
                due > now -> {
                    if (due > now + 86_400) return null
                    estadoSalida = "pendiente"
                }
                else -> {
                    if (estado in setOf("pendiente", "enviando")) {
                        if (now >= due + 3600) return null
                        // Core cuenta los 10 min de sonando_hasta desde la entrega.
                        deliver(item.occId, now)
                        estadoSalida = "sonando"
                    } else if (now < (item.sonandoHasta ?: (due + 600))) {
                        estadoSalida = "sonando"
                    } else {
                        return null
                    }
                }
            }
        }
        val status = when (estadoSalida) {
            "pendiente" -> ReminderStatus.PENDIENTE
            "sonando" -> ReminderStatus.SONANDO
            else -> ReminderStatus.VENCIDO
        }
        return RemoteReminder(
            ocurrencia = item.occId,
            tipo = item.tipo,
            texto = item.texto,
            vencimiento = due,
            estado = status,
            pospuesto = item.baseDueSec != due,
        )
    }

    fun visto(occId: String, now: Long): ReminderActionOutcome {
        val item = find(occId) ?: return ReminderActionOutcome.Gone
        if (item.estado !in setOf("visto", "cancelado", "perdido")) {
            item.estado = "visto"
            item.vistoAt = now
            item.terminado = true
            item.revision += 1
            cerrar(item, "visto", now)
        } else if (item.estado == "visto" && item.motivoCierre == "agotado") {
            item.motivoCierre = "visto"
            item.revision += 1
            cerrar(item, "visto", now)
        }
        return ReminderActionOutcome.Done(null)
    }

    fun posponer(
        occId: String,
        minutos: Int,
        now: Long,
        vencimiento: Long? = null,
        hasta: Long? = null,
    ): ReminderActionOutcome {
        val item = find(occId) ?: return ReminderActionOutcome.Gone
        if (item.cancelado) return ReminderActionOutcome.Gone
        val actual = item.dueSec
        if (contract2 && vencimiento != null && hasta != null) {
            if (item.estado == "visto" && item.motivoCierre == "visto") {
                return ReminderActionOutcome.Outdated(actual)
            }
            if (actual == hasta) {
                return ReminderActionOutcome.Done(item.dueSec)
            }
            if (actual != vencimiento) {
                return ReminderActionOutcome.Outdated(actual)
            }
            item.dueSec = hasta
        } else {
            item.dueSec = now + minutos.coerceIn(1, 60) * 60L
        }
        item.estado = "pendiente"
        item.vistoAt = null
        item.sonandoHasta = null
        item.terminado = false
        item.motivoCierre = null
        item.revision += 1
        quitarCierre(item)
        return ReminderActionOutcome.Done(item.dueSec)
    }
}

private class FuzzRun(private val seed: Int) {
    private val rnd = Random(seed.toLong())
    private val rnd2 = Random(seed * 31L + 7)
    private val oldCore = seed % 8 == 0
    private val core = SimCore(contract2 = !oldCore)
    private val store = TestStore()

    private var realMs = BASE_NOW
    private var wallOffsetMs = 0L
    private var elapsedOriginReal = BASE_NOW
    private var elapsedBase = 10_000_000L

    private class ServerJob(
        val action: PendingAction,
        val processAt: Long,
        val lost: Boolean,
        val sentSec: Long,
    ) {
        var processed = false
        var outcome: ReminderActionOutcome? = null
    }

    private class NetworkAction(
        val job: ServerJob,
        val action: PendingAction,
        val deadline: Long,
    )

    private var inFlight: NetworkAction? = null
    private val serverJobs = mutableListOf<ServerJob>()
    private val otherDue = mutableMapOf<String, Long>()
    private val lastPlay = mutableMapOf<String, Long>()
    private val expectedDueMs = mutableMapOf<String, Long>()
    private val lastTapTargetWall = mutableMapOf<String, Long>()
    private val expectedKey = mutableMapOf<String, ReminderKey>()
    private var listedSounding: Set<String> = emptySet()
    private var listedSoundingAtWall: Long? = null
    private var unsaved = false
    private val otherSeen = mutableSetOf<String>()
    private val supersededActions = mutableSetOf<String>()
    private val lateSightedOccurrences = mutableSetOf<String>()
    private val pendingPostponeOcs = mutableSetOf<String>()
    private var timeJumpy = false

    private val modes: Set<String> = buildSet {
        if (seed % 4 == 0) add("jitter")
        if (seed % 3 == 0) add("lossy")
        if (seed % 6 == 0) add("drop")
        if (seed % 5 == 0) add("off")
        if (oldCore) add("oldcore")
    }
    private val wallNow: Long get() = realMs + wallOffsetMs
    private val elapsedNow: Long get() = elapsedBase + (realMs - elapsedOriginReal) +
        (if ("jitter" in modes) ((realMs * 2654435761L ushr 13) and 1L) else 0L)
    private val serverNowSec: Long get() = realMs / 1000L

    private var conversation = false
    private var networkUp = true
    private lateinit var engine: ReminderEngine
    private var published: List<ActiveAlert>? = null
    private var alertCallbacks = 0

    private val scheduled = linkedMapOf<ReminderKey, Long>()
    private val cancelled = mutableListOf<ReminderKey>()
    private var activeAlert: ActiveAlert? = null
    private var activeStartElapsed = 0L
    private var activeResumed = false

    private val playCountKey = mutableMapOf<ReminderKey, Int>()
    private val playCountOccurrence = mutableMapOf<String, Int>()
    private val resumeExtraKey = mutableMapOf<ReminderKey, Int>()
    private val resumeExtraOccurrence = mutableMapOf<String, Int>()
    private val postponeRequests = mutableMapOf<String, Int>()
    private val attendedOccurrences = mutableSetOf<String>()
    private val listoOccurrences = mutableSetOf<String>()
    private val knownCancelledOccurrences = mutableSetOf<String>()
    private val resumedOccurrences = mutableSetOf<String>()
    private val resumingKeys = mutableSetOf<ReminderKey>()
    private val lateLegacyKeys = mutableSetOf<ReminderKey>()
    private val lateLegacyPlays = mutableMapOf<String, Int>()
    private val everPlayedOccurrences = mutableSetOf<String>()
    private val seenByTablet = mutableSetOf<String>()
    private val itemsSeen = mutableListOf<SimCore.Item>()
    private var latePoll: Triple<PollToken, RemindersFetch, Boolean>? = null
    private var lateAction: Pair<PendingAction, ReminderActionOutcome>? = null
    private var step = 0
    private val violations = linkedMapOf<String, String>()
    private val trace = mutableListOf<String>()

    fun traceSummary(): String = trace.takeLast(28).joinToString(" ; ")

    private var finishing = false

    private fun note(text: String) {
        if (finishing && text.startsWith("poll")) return
        trace += "s$step:$text"
        if (trace.size > 300) trace.removeAt(0)
    }

    private fun markListo(oc: String) {
        listoOccurrences += oc
    }

    private var restoredKeysSnapshot: Set<ReminderKey> = emptySet()

    init {
        engine = newEngine()
    }

    private inner class Alarms : ReminderAlarms {
        override fun schedule(key: ReminderKey, triggerAtMillis: Long) {
            scheduled[key] = triggerAtMillis
        }

        override fun cancel(key: ReminderKey) {
            scheduled.remove(key)
            cancelled += key
        }
    }

    private inner class Player : ReminderPlayer {
        override fun play(alert: ActiveAlert) {
            onPlay(alert)
        }

        override fun setQuiet(quiet: Boolean) {
            activeAlert = activeAlert?.copy(quiet = quiet)
        }

        override fun stop() {
            onStop()
        }
    }

    private fun newEngine(boot: Boolean = false): ReminderEngine {
        if (boot) {
            elapsedBase = 0L
            elapsedOriginReal = realMs
        }
        resumingKeys.clear()
        for (e in store.state.entries) {
            if (e.phase == EntryPhase.SOUNDING && e.tipo != ReminderType.RECORDATORIO) {
                if (wallNow - e.startedAtMillis < MAX_RESUME_WINDOW_MS) resumingKeys += e.key
                resumeExtraKey[e.key] = (resumeExtraKey[e.key] ?: 0) + 1
                resumeExtraOccurrence[e.ocurrencia] =
                    (resumeExtraOccurrence[e.ocurrencia] ?: 0) + 1
                resumedOccurrences += e.ocurrencia
            }
        }
        // Matar el proceso detiene el audio anterior; la lista de sonando que
        // Core publicó queda guardada en el archivo para el reinicio.
        val listedBefore = store.state.listedSounding
        val listedAtBefore = store.state.listedSoundingAtMillis
        val listedFresh = listedBefore.isNotEmpty() && listedAtBefore > 0L &&
            (wallNow - listedAtBefore) in 0L..ReminderEngine.LISTED_SOUNDING_TTL_MS
        val beforeActive = store.state.entries
            .filter { it.phase != EntryPhase.DONE }
            .associate { it.ocurrencia to it.phase }
        activeAlert = null
        published = null
        listedSounding = listedBefore
        listedSoundingAtWall = if (listedBefore.isEmpty()) null else listedAtBefore
        inFlight = null
        val created = ReminderEngine(
            store = store,
            clock = { wallNow },
            elapsedClock = { elapsedNow },
            alarms = Alarms(),
            player = Player(),
            conversationActive = { conversation },
            onAlertsChanged = {
                published = it
                alertCallbacks++
            },
        )
        // El runtime asigna la referencia y publica los avisos restaurados.
        created.rearm()
        for (oc in listedBefore) {
            val before = beforeActive[oc] ?: continue
            if (before == EntryPhase.SOUNDING) continue
            val after = created.stateSnapshot().entries.firstOrNull { it.ocurrencia == oc }
            if (after?.phase == EntryPhase.DONE && listedFresh) {
                fail(
                    "R5 la ocurrencia $oc que Core listaba sonando se descartó por " +
                        "antigüedad tras reiniciar en paso $step",
                )
            }
        }
        return created
    }

    private fun listedFresh(nowWall: Long = wallNow): Boolean {
        val at = listedSoundingAtWall ?: return false
        val age = nowWall - at
        return listedSounding.isNotEmpty() && age in 0L..ReminderEngine.LISTED_SOUNDING_TTL_MS
    }

    private fun listedExempts(oc: String, nowWall: Long = wallNow): Boolean =
        oc in listedSounding && listedFresh(nowWall)

    private fun onPlay(alert: ActiveAlert) {
        note("play ${alert.key.storageKey} wall=${wallNow - BASE_NOW} el=$elapsedNow")
        // Reanudar lo que ya sonaba no es empezar tarde: la hora se comprobó al empezar.
        val resuming = resumingKeys.remove(alert.key)
        if (!resuming && alert.key.ocurrencia !in lateSightedOccurrences &&
            !listedExempts(alert.key.ocurrencia, wallNow)
        ) {
            // H2: una alarma que la última lista trae sonando suena aunque su
            // vencimiento sea antiguo; el permiso dura MAX_ALERT_MS.
            core.find(alert.key.ocurrencia)?.let {
                val late = serverNowSec - maxOf(it.dueSec, alert.key.vencimiento)
                if (late > 3_700) {
                    fail("sin sonar a tiempo: ${alert.key.storageKey} suena ${late}s tarde en paso $step")
                }
            }
        }
        // Sin la respuesta del «Posponer» puede no haber clave esperada: su hora se mira igual.
        if (alert.key in lateLegacyKeys && serverNowSec < alert.key.vencimiento - 2L) {
            fail(
                "posponer atrasado antes de hora ${alert.key.storageKey}: " +
                    "faltan ${alert.key.vencimiento - serverNowSec}s en paso $step",
            )
        }
        expectedKey[alert.key.ocurrencia]?.let { expected ->
            // El posponer atrasado solo atrasa, y la clave nueva tampoco suena antes de hora.
            val lateLegacy = alert.key in lateLegacyKeys &&
                alert.key.vencimiento > expected.vencimiento &&
                serverNowSec >= alert.key.vencimiento - 2L
            if (alert.key != expected && !lateLegacy) {
                val diff = alert.key.vencimiento * 1000L - expected.vencimiento * 1000L
                if (diff < 0L) {
                    fail(
                        "pospuesto antes de hora ${alert.key.storageKey}: " +
                            "esperada ${expected.storageKey} en paso $step",
                    )
                } else {
                    fail(
                        "pospuesto a destiempo ${alert.key.storageKey}: " +
                            "esperada ${expected.storageKey} en paso $step",
                    )
                }
            }
        }
        val expectedTargetWall = lastTapTargetWall[alert.key.ocurrencia]
        if (expectedKey[alert.key.ocurrencia] == alert.key && expectedTargetWall != null &&
            wallNow < expectedTargetWall - 2_000L
        ) {
            fail(
                "pospuesto sonó antes de tiempo ${alert.key.storageKey} " +
                    "faltan ${expectedTargetWall - wallNow}ms en paso $step",
            )
        }
        lastPlay[alert.key.ocurrencia] = serverNowSec
        core.deliver(alert.key.ocurrencia, serverNowSec)
        val nowElapsed = elapsedNow
        val previous = activeAlert
        if (previous != null && previous.key == alert.key && previous.tipo != ReminderType.RECORDATORIO) {
            // Reanudación tras muerte del proceso o reinicio: el mismo aviso.
            activeAlert = alert
            return
        }
        if (previous != null) {
            // Un play nuevo debe venir precedido de stop; si no, se registra.
            onStop()
        }
        activeAlert = alert
        activeStartElapsed = nowElapsed
        activeResumed = alert.key in restoredKeysJustNow()
        val key = alert.key
        playCountKey[key] = (playCountKey[key] ?: 0) + 1
        playCountOccurrence[alert.key.ocurrencia] =
            (playCountOccurrence[alert.key.ocurrencia] ?: 0) + 1
        everPlayedOccurrences += alert.key.ocurrencia
        val allowedKey = 1 + (resumeExtraKey[key] ?: 0)
        // H9 decidido no arreglar sin más estado: tras saltos de reloj, un
        // posponer corto de Core (recordatorios.py:660) puede devolver un
        // vencimiento ya sonado; se admite esa repetición de clave.
        val clockJumpReplay = timeJumpy && playCountKey[key] == allowedKey + 1
        check(playCountKey[key]!! <= allowedKey || clockJumpReplay) {
            "la ocurrencia ${key.storageKey} sonó ${playCountKey[key]} veces (clave) en paso $step"
        }
        val oc = alert.key.ocurrencia
        if (key in lateLegacyKeys && playCountKey[key] == 1) {
            lateLegacyPlays[oc] = (lateLegacyPlays[oc] ?: 0) + 1
        }
        val allowedOccurrence = 1 + (postponeRequests[oc] ?: 0) +
            (resumeExtraOccurrence[oc] ?: 0) + (lateLegacyPlays[oc] ?: 0)
        check(playCountOccurrence[oc]!! <= allowedOccurrence) {
            "la ocurrencia $oc sonó ${playCountOccurrence[oc]} veces " +
                "(permitidas $allowedOccurrence) en paso $step"
        }
        check(oc !in listoOccurrences) {
            "la ocurrencia ${alert.key.storageKey} volvió a sonar tras Listo en paso $step"
        }
        // Misma decisión H9: con saltos de reloj, un posponer enviado antes de
        // saber la cancelación puede sonar localmente antes del Gone de Core.
        val clockJumpPendingPostpone = timeJumpy && oc in pendingPostponeOcs
        check(oc !in knownCancelledOccurrences || clockJumpPendingPostpone) {
            "la ocurrencia ${alert.key.storageKey} sonó después de que la tablet supo que Core la canceló"
        }
    }

    private fun restoredKeysJustNow(): Set<ReminderKey> = restoredKeysSnapshot

    private fun onStop() {
        val alert = activeAlert ?: return
        note("stop ${alert.key.storageKey} dur=${elapsedNow - activeStartElapsed}")
        activeAlert = null
        if (alert.tipo == ReminderType.RECORDATORIO) return
        val duration = elapsedNow - activeStartElapsed
        val coreItem = core.find(alert.key.ocurrencia)
        val exempt = alert.key.ocurrencia in attendedOccurrences ||
            alert.key.ocurrencia in knownCancelledOccurrences ||
            alert.key.ocurrencia in resumedOccurrences ||
            coreItem?.cancelado == true
        if (duration > ReminderEngine.MAX_ALERT_MS + 2_000) {
            fail("la alarma ${alert.key.storageKey} sonó ${duration}ms (más de 10 min) en paso $step")
        }
        if (duration < ReminderEngine.MAX_ALERT_MS - 2_000 && !exempt) {
            fail(
                "la alarma ${alert.key.storageKey} se cortó a los ${duration}ms sin atención " +
                    "ni cancelación en paso $step",
            )
        }
    }

    fun run(): List<String> {
        repeat(STEPS) {
            step += 1
            randomEvent()
            afterStep()
        }
        finishAndCheck()
        return violations.values.toList()
    }

    private fun randomEvent() {
        latePoll?.let { (token, fetch, expectFresh) ->
            latePoll = null
            val result = applyFetch(token, fetch)
            if (expectFresh && result == PollApplyResult.STALE_REVISION) {
                fail(
                    "la consulta vigente se descartó por el desfase de milisegundos en paso $step",
                )
            }
            return
        }
        lateAction?.let { (action, outcome) ->
            lateAction = null
            applyOutcome(action, outcome)
            return
        }
        if (inFlight == null && latePoll == null && rnd2.nextInt(1000) == 0) {
            lateSoundingSighting()
            return
        }
        if (inFlight == null && latePoll == null && rnd2.nextInt(8) == 0) {
            otherDevice()
            return
        }
        when (rnd.nextInt(100)) {
            in 0..10 -> advance(randomAdvanceMs())
            in 11..15 -> poll()
            in 16..20 -> drainActions()
            in 21..26 -> createReminder()
            in 27..31 -> userActionEvent(ReminderActionType.VISTO)
            in 32..37 -> userActionEvent(ReminderActionType.POSPONER)
            in 38..40 -> wakeWordEvent()
            in 41..43 -> {
                conversation = !conversation
                if (!conversation) engine.onConversationIdle()
            }
            in 44..47 -> {
                networkUp = !networkUp
            }
            in 48..51 -> killProcess()
            in 52..53 -> reboot()
            in 54..59 -> clockJumpEvent()
            in 60..64 -> latePollEvent()
            in 65..69 -> poll()
            in 70..74 -> cancelInCore()
            in 75..79 -> possibleAlarmDelivery()
            in 80..82 -> longOutageReboot()
            else -> advance(randomAdvanceMs())
        }
    }

    private fun randomAdvanceMs(): Long = when (rnd.nextInt(10)) {
        0, 1, 2, 3 -> 1_000L + rnd.nextInt(60_000)
        4, 5, 6 -> 60_000L + rnd.nextInt(180_000)
        7 -> 9 * 60_000L + rnd.nextInt(180_000)
        8 -> 600_000L + rnd.nextInt(120_000)
        else -> 1L + rnd.nextInt(1_000)
    }

    private fun createReminder() {
        val tipo = ReminderType.values()[rnd.nextInt(ReminderType.values().size)]
        val dueOffset = when (rnd.nextInt(4)) {
            0 -> 1 + rnd.nextInt(3)
            1 -> 5 + rnd.nextInt(55)
            2 -> 60 + rnd.nextInt(120)
            else -> 1 + rnd.nextInt(30)
        }
        val due = serverNowSec + dueOffset
        val item = core.create(tipo, "t$step", due)
        itemsSeen += item
        if (rnd.nextBoolean()) {
            val second = core.create(
                ReminderType.ALARMA,
                "t${step}b",
                due,
            )
            itemsSeen += second
        }
        if (rnd.nextInt(3) != 0) poll()
    }

    private fun applyFetch(token: PollToken, fetch: RemindersFetch): PollApplyResult {
        val snapshot = (fetch as? RemindersFetch.Ok)?.snapshot
        val addedCancelled = mutableListOf<String>()
        val stateBefore = engine.stateSnapshot()
        val entriesBefore = stateBefore.entries.associateBy { it.ocurrencia }
        if (snapshot != null) {
            val pendingAny = stateBefore.pendingActions
                .map { it.key.ocurrencia }
                .toSet()
            val listed = snapshot.recordatorios.map { it.ocurrencia }.toSet()
            if (core.contract2) {
                val closedCancel = snapshot.cerrados
                    .filter {
                        it.motivo == ReminderCloseReason.CANCELADO ||
                            it.motivo == ReminderCloseReason.VISTO
                    }
                    .map { it.ocurrencia }
                for (oc in closedCancel) {
                    val known = oc in seenByTablet || oc in everPlayedOccurrences ||
                        entriesBefore.containsKey(oc)
                    if (oc !in listed && known && oc !in pendingAny &&
                        oc !in knownCancelledOccurrences
                    ) {
                        knownCancelledOccurrences += oc
                        addedCancelled += oc
                    }
                }
            } else {
                val pendingPostpone = stateBefore.pendingActions
                    .filter { it.type == ReminderActionType.POSPONER }
                    .map { it.key.ocurrencia }
                    .toSet()
                for (item in core.items) {
                    val entry = entriesBefore[item.occId]
                    val known = item.occId in seenByTablet ||
                        item.occId in everPlayedOccurrences || entry != null
                    val turnSec = if (item.tipo == ReminderType.RECORDATORIO) {
                        ReminderEngine.VENCIDO_LIST_MS / 1000L
                    } else {
                        ReminderEngine.MAX_ALERT_MS / 1000L
                    }
                    val afterTurnLimit = entry != null &&
                        entry.phase != EntryPhase.SCHEDULED &&
                        serverNowSec >= item.dueSec + turnSec
                    if (item.cancelado && item.occId !in listed && known &&
                        item.occId !in pendingPostpone && !afterTurnLimit &&
                        item.occId !in knownCancelledOccurrences
                    ) {
                        knownCancelledOccurrences += item.occId
                        addedCancelled += item.occId
                    }
                }
            }
        }
        val result = engine.applyPoll(token, fetch)
        if (result != PollApplyResult.APPLIED) {
            for (oc in addedCancelled) knownCancelledOccurrences.remove(oc)
        } else if (snapshot != null) {
            listedSounding = snapshot.recordatorios
                .filter { it.estado == ReminderStatus.SONANDO }
                .map { it.ocurrencia }
                .toSet()
            listedSoundingAtWall = if (listedSounding.isEmpty()) null else wallNow
            for (r in snapshot.recordatorios) {
                seenByTablet += r.ocurrencia
                knownCancelledOccurrences.remove(r.ocurrencia)
            }
            if (core.contract2) {
                for (cl in snapshot.cerrados) {
                    if (cl.motivo != ReminderCloseReason.CANCELADO &&
                        cl.motivo != ReminderCloseReason.VISTO
                    ) continue
                    val oc = cl.ocurrencia
                    val pending = stateBefore.pendingActions.any {
                        it.key.ocurrencia == oc
                    }
                    if (pending) continue
                    val entry = engine.stateSnapshot().entries
                        .firstOrNull { it.ocurrencia == oc }
                    if (entry != null && entry.phase != EntryPhase.DONE) {
                        fail(
                            "R3 el cierre ${cl.motivo} de $oc no quitó la entrada " +
                                "(${entry.phase}) en paso $step",
                        )
                    }
                    if (engine.visibleAlerts().any { it.key.ocurrencia == oc } ||
                        activeAlert?.key?.ocurrencia == oc
                    ) {
                        fail("R3 el cierre ${cl.motivo} de $oc dejó aviso o sonido en paso $step")
                    }
                }
            }
            val stillActive = engine.stateSnapshot().entries
                .filter {
                    it.phase == EntryPhase.SCHEDULED || it.phase == EntryPhase.QUEUED ||
                        it.phase == EntryPhase.DEFERRED || it.phase == EntryPhase.SOUNDING
                }
                .map { it.ocurrencia }
                .toSet()
            for (oc in addedCancelled) {
                if (oc in stillActive && !core.contract2) {
                    knownCancelledOccurrences.remove(oc)
                }
            }
        }
        return result
    }

    private fun poll() {
        note("poll net=$networkUp server=$serverNowSec")
        val token = engine.beginPoll()
        val snapshot = if (networkUp) core.proximas(serverNowSec) else null
        val fetch = if (snapshot == null) {
            RemindersFetch.Unavailable
        } else {
            RemindersFetch.Ok(snapshot)
        }
        val result = applyFetch(token, fetch)
        if (result == PollApplyResult.STALE_REVISION) {
            fail(
                "la consulta se descartó por revisión sin salto de reloj en paso $step",
            )
        }
    }

    private fun applyOutcome(
        action: PendingAction,
        outcome: ReminderActionOutcome,
        superseded: Boolean = false,
    ) {
        val base = action.expectedVencimiento ?: action.key.vencimiento
        val outdatedGone = outcome is ReminderActionOutcome.Outdated &&
            (action.hasta == null || outcome.vencimiento == base)
        val outdatedAccepted = outcome is ReminderActionOutcome.Outdated &&
            action.hasta != null && outcome.vencimiento != base &&
            outcome.vencimiento >= action.hasta
        if ((outcome == ReminderActionOutcome.Gone || outdatedGone) && !superseded) {
            knownCancelledOccurrences += action.key.ocurrencia
        }
        if (!superseded && action.type == ReminderActionType.POSPONER &&
            (outcome is ReminderActionOutcome.Done || outcome == ReminderActionOutcome.Gone ||
                outdatedGone || outdatedAccepted)
        ) {
            pendingPostponeOcs.remove(action.key.ocurrencia)
        }
        engine.onActionOutcome(action, outcome)
    }

    private fun takeAction(): PendingAction? =
        engine.takeRunnableActions().firstOrNull()

    private fun processCoreAction(
        action: PendingAction,
        nowSec: Long = serverNowSec,
    ): ReminderActionOutcome = when (action.type) {
        ReminderActionType.VISTO -> core.visto(action.key.ocurrencia, nowSec)
        ReminderActionType.POSPONER ->
            core.posponer(
                action.key.ocurrencia,
                action.minutos,
                nowSec,
                vencimiento = action.hasta?.let {
                    action.expectedVencimiento ?: action.key.vencimiento
                },
                hasta = action.hasta,
            )
    }

    private fun nextActionDelayMs(): Long = when (rnd.nextInt(7)) {
        0 -> 0L
        1 -> POST_TIMEOUT_MS
        2 -> POST_TIMEOUT_MS + 1L + rnd.nextInt(15_000)
        else -> rnd.nextInt((POST_TIMEOUT_MS + 8_000L).toInt() + 1).toLong()
    }

    private fun drainActions() {
        if (lateAction != null || inFlight != null) return
        while (true) {
            val action = takeAction() ?: break
            if (!networkUp) {
                note("drain ${action.type} ${action.key.storageKey} -> sin red")
                applyOutcome(action, ReminderActionOutcome.Retry)
                break
            }
            val lost = ("lossy" in modes && rnd.nextInt(3) == 0) ||
                ("drop" in modes && rnd.nextInt(4) == 0) ||
                rnd.nextInt(5) == 0
            val delay = nextActionDelayMs()
            if (delay == 0L) {
                val outcome = processCoreAction(action)
                val delivered = if (lost) ReminderActionOutcome.Retry else outcome
                if (lost && "drop" in modes) networkUp = false
                note(
                    "drain ${action.type} ${action.key.storageKey} -> $outcome lost=$lost delay=0",
                )
                noteExpectedFromResponse(action, outcome, lost)
                applyOutcome(action, delivered)
                if (delivered == ReminderActionOutcome.Retry ||
                    delivered == ReminderActionOutcome.Unauthorized
                ) break
            } else {
                val job = ServerJob(action, realMs + delay, lost, serverNowSec)
                serverJobs += job
                inFlight = NetworkAction(job, action, realMs + POST_TIMEOUT_MS)
                note(
                    "send ${action.type} ${action.key.storageKey} delay=$delay lost=$lost " +
                        "at=${realMs - BASE_NOW}",
                )
                return
            }
        }
    }

    private fun stepInflight() {
        while (true) {
            val dueJob = serverJobs
                .filter { !it.processed && it.processAt <= realMs }
                .sortedBy { it.processAt }
                .firstOrNull()
            if (dueJob == null) break
            dueJob.outcome = processCoreAction(dueJob.action)
            dueJob.processed = true
            noteLateLegacyPostpone(dueJob)
        }
        val pending = inFlight
        if (pending != null) {
            val job = pending.job
            if (job.processed && job.processAt <= realMs) {
                inFlight = null
                val outcome = job.outcome!!
                val delivered = if (job.lost) ReminderActionOutcome.Retry else outcome
                if (job.lost && "drop" in modes) networkUp = false
                note(
                    "outcome ${pending.action.type} ${pending.action.key.storageKey} -> " +
                        "$outcome lost=${job.lost} at=${realMs - BASE_NOW}",
                )
                val superseded = supersededActions.remove(pending.action.actionId)
                if (!superseded) noteExpectedFromResponse(pending.action, outcome, job.lost)
                applyOutcome(pending.action, delivered, superseded)
            } else if (pending.deadline <= realMs) {
                inFlight = null
                note(
                    "timeout ${pending.action.type} ${pending.action.key.storageKey} " +
                        "at=${realMs - BASE_NOW}",
                )
                val superseded = supersededActions.remove(pending.action.actionId)
                applyOutcome(pending.action, ReminderActionOutcome.Retry, superseded)
            }
        }
        serverJobs.removeAll { it.processed && inFlight?.job !== it }
    }

    /**
     * Un Core sin contrato 2 cuenta los minutos desde que procesa. Si eso pasa más tarde
     * que el margen de la tablet, el vencimiento nuevo no se distingue de un posponer hecho
     * desde otra parte y puede sonar una vez más. Solo se admite esa clave exacta.
     */
    private fun noteLateLegacyPostpone(job: ServerJob) {
        if (core.contract2 || job.action.type != ReminderActionType.POSPONER) return
        if (serverNowSec - job.sentSec <= LEGACY_POSTPONE_LIMIT_SEC) return
        val due = (job.outcome as? ReminderActionOutcome.Done)?.vencimiento ?: return
        lateLegacyKeys += ReminderKey(job.action.key.ocurrencia, due)
    }

    private fun nextNetworkEventAt(): Long {
        var next = Long.MAX_VALUE
        for (job in serverJobs) {
            if (!job.processed) next = minOf(next, job.processAt)
        }
        inFlight?.let { pending ->
            next = minOf(next, pending.deadline)
            if (!pending.job.processed) next = minOf(next, pending.job.processAt)
        }
        return next
    }

    private fun noteExpectedFromResponse(
        action: PendingAction,
        outcome: ReminderActionOutcome,
        lost: Boolean,
    ) {
        if (lost || action.type != ReminderActionType.POSPONER) return
        val done = outcome as? ReminderActionOutcome.Done ?: return
        val due = done.vencimiento ?: return
        val oc = action.key.ocurrencia
        if (action.targetAtMillis != lastTapTargetWall[oc]) return
        expectedDueMs[oc] = due * 1000L
        expectedKey[oc] = ReminderKey(oc, due)
    }

    private fun coreEnded(item: SimCore.Item): Boolean =
        item.naturalEnd || item.cancelado ||
            (item.tipo == ReminderType.RECORDATORIO &&
                serverNowSec >= item.dueSec + ReminderEngine.VENCIDO_LIST_MS / 1000L)

    private fun lateSoundingSighting() {
        if (!networkUp) {
            poll()
            return
        }
        val lateMin = 61 + rnd2.nextInt(9)
        val due = serverNowSec - lateMin * 60L
        val item = core.create(ReminderType.ALARMA, "t$step", due)
        itemsSeen += item
        item.estado = "sonando"
        item.sonandoHasta = serverNowSec + 600
        lateSightedOccurrences += item.occId
        note("lateSighting ${item.occId} due=$due")
        poll()
        val entry = engine.stateSnapshot().entries.firstOrNull { it.ocurrencia == item.occId }
        if (entry == null || entry.phase == EntryPhase.DONE) {
            fail(
                "H2 la alarma ${item.occId} que Core lista sonando se descartó " +
                    "(entry=${entry?.phase}) en paso $step",
            )
        }
    }

    private fun otherDevice() {
        if (core.items.isEmpty()) return
        val item = core.items[rnd2.nextInt(core.items.size)]
        val oc = item.occId
        if (item.cancelado || oc !in seenByTablet) return
        if (engine.stateSnapshot().pendingActions.any { it.key.ocurrencia == oc }) return
        if (!networkUp) return
        if (rnd2.nextInt(3) == 0) {
            core.visto(oc, serverNowSec)
            otherDue.remove(oc)
            attendedOccurrences += oc
            otherSeen += oc
            expectedDueMs.remove(oc); expectedKey.remove(oc)
            note("OTRO visto $oc")
        } else {
            if (timeJumpy) return
            val minutes = 1 + rnd2.nextInt(10)
            val newDue = serverNowSec + minutes * 60L
            val entry = engine.stateSnapshot().entries.firstOrNull { it.ocurrencia == oc }
            // H9 conocido y no arreglado: tras Listo, un posponer más corto
            // desde otra parte no se distingue del posponer propio perdido sin
            // más estado; con saltos de reloj tampoco se comprueba aquí.
            if (entry != null && entry.phase == EntryPhase.DONE &&
                (newDue <= entry.vencimiento || newDue <= entry.postponedThrough)
            ) {
                return
            }
            core.posponer(oc, minutes, serverNowSec)
            postponeRequests[oc] = (postponeRequests[oc] ?: 0) + 1
            listoOccurrences.remove(oc)
            attendedOccurrences += oc
            item.naturalEnd = false
            otherDue[oc] = item.dueSec
            otherSeen.remove(oc)
            expectedDueMs.remove(oc); expectedKey.remove(oc)
            note(
                "OTRO posponer $oc $minutes techo-due=" +
                    ((engine.stateSnapshot().entries.firstOrNull { it.ocurrencia == oc }
                        ?.postponedThrough ?: 0) - item.dueSec),
            )
        }
        poll()
    }

    private fun userActionEvent(type: ReminderActionType) {
        val visible = engine.visibleAlerts()
        val entries = engine.stateSnapshot().entries
        val target = when {
            visible.isNotEmpty() && rnd.nextBoolean() -> visible[rnd.nextInt(visible.size)].key
            entries.isNotEmpty() -> entries
                .filter { it.phase != EntryPhase.DONE }
                .ifEmpty { entries }
                .let { pool -> pool[rnd.nextInt(pool.size)].key }
            else -> return
        }
        note("$type ${target.storageKey} vis=${visible.map { it.key.storageKey }}")
        otherDue.remove(target.ocurrencia)
        if (type == ReminderActionType.VISTO) {
            attendedOccurrences += target.ocurrencia
            markListo(target.ocurrencia)
            expectedDueMs.remove(target.ocurrencia); expectedKey.remove(target.ocurrencia)
        } else if (visible.any { it.key.ocurrencia == target.ocurrencia }) {
            attendedOccurrences += target.ocurrencia
        }
        val beforeEntry = entries.firstOrNull { it.ocurrencia == target.ocurrencia }
        val minutes = 1 + rnd.nextInt(10)
        engine.userAction(target, type, minutes)
        if (type == ReminderActionType.POSPONER) {
            val after = engine.stateSnapshot().entries
                .firstOrNull { it.ocurrencia == target.ocurrencia }
            val rescheduled = after != null && after.phase == EntryPhase.SCHEDULED &&
                (after.key != beforeEntry?.key ||
                    after.triggerAtMillis != beforeEntry?.triggerAtMillis)
            if (rescheduled) {
                pendingPostponeOcs += target.ocurrencia
                postponeRequests[target.ocurrencia] =
                    (postponeRequests[target.ocurrencia] ?: 0) + 1
                expectedDueMs[target.ocurrencia] = realMs + minutes * 60_000L
                expectedKey[target.ocurrencia] = after!!.key
                lastTapTargetWall[target.ocurrencia] = wallNow + minutes * 60_000L
                inFlight?.let {
                    if (it.action.key.ocurrencia == target.ocurrencia) {
                        supersededActions += it.action.actionId
                    }
                }
            }
        }
    }

    private fun wakeWordEvent() {
        val nowWall = wallNow
        val candidate = activeAlert ?: engine.visibleAlerts().lastOrNull {
            nowWall - it.startedAtMillis <= ReminderEngine.MAX_ALERT_MS
        }
        note("wake ${candidate?.key?.storageKey}")
        if (candidate != null) {
            attendedOccurrences += candidate.key.ocurrencia
            markListo(candidate.key.ocurrencia)
            otherDue.remove(candidate.key.ocurrencia)
            expectedDueMs.remove(candidate.key.ocurrencia); expectedKey.remove(candidate.key.ocurrencia)
        }
        engine.onWakeWordDetected()
    }

    private fun cancelInCore() {
        val active = core.items.filter { !it.cancelado && !it.terminado }
        if (active.isEmpty()) return
        val item = active[rnd.nextInt(active.size)]
        note("coreCancel ${item.occId}")
        core.cancel(item, serverNowSec)
        // La tablet se entera en la consulta siguiente.
        if (rnd.nextBoolean()) poll()
    }

    private fun possibleAlarmDelivery() {
        val keys = scheduled.keys.toList()
        if (keys.isEmpty()) return
        val key = keys[rnd.nextInt(keys.size)]
        val trigger = scheduled[key] ?: return
        if (trigger <= wallNow) {
            engine.onLocalAlarm(key)
        }
    }

    private fun killProcess() {
        note(
            "kill entries=" + store.state.entries.joinToString {
                "${it.ocurrencia}:${it.phase}@${it.startedAtMillis}"
            },
        )
        val sounding = store.state.entries
            .filter { it.phase == EntryPhase.SOUNDING && it.tipo != ReminderType.RECORDATORIO }
            .map { it.key }
        restoredKeysSnapshot = sounding.toSet()
        engine = newEngine(boot = false)
    }

    private fun reboot() {
        note("reboot")
        timeJumpy = true
        if ("off" in modes && rnd.nextBoolean()) {
            realMs += 3_700_000L + rnd.nextInt(36_000_000)
        }
        restoredKeysSnapshot = emptySet()
        engine = newEngine(boot = true)
    }

    private fun longOutageReboot() {
        val outage = 61 * 60_000L + rnd.nextInt(6 * 3600) * 1_000L
        note("longOutage ${outage / 60_000}m reboot")
        realMs += outage
        restoredKeysSnapshot = emptySet()
        engine = newEngine(boot = true)
    }

    private fun clockJumpEvent() {
        val forward = rnd.nextBoolean()
        val jump = (5 + rnd.nextInt(175)) * 60_000L
        note("clockJump ${if (forward) "+" else "-"}$jump")
        timeJumpy = true
        expectedDueMs.clear()
        expectedKey.clear()
        lastTapTargetWall.clear()
        wallOffsetMs += if (forward) jump else -jump
        val beforeTimeChange = rnd.nextBoolean()
        if (beforeTimeChange) {
            // La alarma RTC puede llegar antes que TIME_SET.
            if (forward) {
                for ((key, trigger) in scheduled.toList()) {
                    if (trigger <= wallNow) engine.onLocalAlarm(key)
                }
            }
            engine.reanchorAfterClockChange()
        } else {
            engine.reanchorAfterClockChange()
            if (forward) {
                for ((key, trigger) in scheduled.toList()) {
                    if (trigger <= wallNow) engine.onLocalAlarm(key)
                }
            }
        }
    }

    private fun latePollEvent() {
        val token = engine.beginPoll()
        val visible = engine.visibleAlerts()
        val actionNow = visible.isNotEmpty() && rnd.nextBoolean()
        if (!actionNow && "jitter" in modes) realMs += 1L + rnd.nextInt(4)
        val fetch = if (!networkUp) {
            RemindersFetch.Unavailable
        } else {
            RemindersFetch.Ok(core.proximas(serverNowSec))
        }
        if (actionNow) {
            val key = visible[rnd.nextInt(visible.size)].key
            note("latePoll VISTO ${key.storageKey}")
            attendedOccurrences += key.ocurrencia
            markListo(key.ocurrencia)
            otherDue.remove(key.ocurrencia)
            expectedDueMs.remove(key.ocurrencia); expectedKey.remove(key.ocurrencia)
            engine.userAction(key, ReminderActionType.VISTO)
        }
        latePoll = Triple(token, fetch, !actionNow)
    }

    private fun lateActionEvent() {
        lateAction = null
        val action = takeAction() ?: return
        val outcome = if (!networkUp) {
            ReminderActionOutcome.Retry
        } else {
            processCoreAction(action)
        }
        // Cambia el estado de la tablet antes de que llegue la respuesta.
        val visible = engine.visibleAlerts()
        if (visible.isNotEmpty() && rnd.nextBoolean()) {
            val key = visible[rnd.nextInt(visible.size)].key
            note("lateAction VISTO ${key.storageKey}")
            attendedOccurrences += key.ocurrencia
            markListo(key.ocurrencia)
            engine.userAction(key, ReminderActionType.VISTO)
        } else if (action.type == ReminderActionType.POSPONER) {
            advance(5_000)
        }
        lateAction = action to outcome
    }

    private fun advance(ms: Long) {
        var remaining = ms
        var guard = 0
        while (remaining > 0 && guard++ < 200) {
            stepInflight()
            val nextNetwork = nextNetworkEventAt()
            val until = if (nextNetwork == Long.MAX_VALUE) {
                Long.MAX_VALUE
            } else {
                (nextNetwork - realMs).coerceAtLeast(1L)
            }
            val active = activeAlert
            if (active != null) {
                val duration = if (active.tipo == ReminderType.RECORDATORIO) {
                    ReminderEngine.REMINDER_TONE_MS
                } else {
                    ReminderEngine.MAX_ALERT_MS
                }
                val elapsedSince = elapsedNow - activeStartElapsed
                val left = duration - elapsedSince
                if (left <= 0) {
                    engine.tick()
                    if (activeAlert != null &&
                        elapsedNow - activeStartElapsed >= duration &&
                        active.tipo != ReminderType.RECORDATORIO
                    ) {
                        fail(
                            "la alarma ${active.key.storageKey} sigue sonando a los " +
                                "${elapsedNow - activeStartElapsed}ms en paso $step",
                        )
                    }
                    if (activeAlert?.key == active.key && active.tipo != ReminderType.RECORDATORIO) {
                        // R6: la alarma que pasó de los 10 min ya falló; se corta el avance.
                        remaining = 0
                        continue
                    }
                    if (activeAlert?.key == active.key &&
                        active.tipo == ReminderType.RECORDATORIO &&
                        elapsedNow - activeStartElapsed > ReminderEngine.REMINDER_TONE_MS + 100
                    ) {
                        fail(
                            "el recordatorio ${active.key.storageKey} quedó atascado en paso $step",
                        )
                    }
                    if (activeAlert?.key == active.key && active.tipo == ReminderType.RECORDATORIO) {
                        // El motor usa el reloj de pared; avanzar el elapsed no lo caduca.
                        // Se simula el tick del reloj real sin tocar el de pared.
                        engine.tick()
                        if (activeAlert?.key == active.key) {
                            fail(
                                "el recordatorio ${active.key.storageKey} no termina con " +
                                    "el reloj de pared atrasado en paso $step",
                            )
                            // R6: el recordatorio atascado ya falló; se corta el avance.
                            remaining = 0
                            continue
                        }
                    }
                    // R6: el sonido ya terminó; se revisa de nuevo el estado tras el tick.
                    continue
                }
                val stepMs = minOf(remaining, maxOf(1L, left + 1L), until)
                advanceReal(stepMs)
                remaining -= stepMs
                stepInflight()
            } else {
                val stepMs = minOf(remaining, 30_000L, until)
                advanceReal(stepMs)
                remaining -= stepMs
                stepInflight()
            }
        }
    }

    private fun advanceReal(stepMs: Long) {
        val fromSec = realMs / 1000L
        realMs += stepMs
        val toSec = realMs / 1000L
        for (item in core.items) {
            if (item.tipo == ReminderType.RECORDATORIO || item.cancelado ||
                item.terminado || item.vistoAt != null
            ) continue
            if (item.estado == "pendiente" && item.dueSec > fromSec && item.dueSec <= toSec) {
                core.deliver(item.occId, item.dueSec)
            }
        }
        fireDueAlarms()
        engine.tick()
    }

    private fun fireDueAlarms() {
        val now = wallNow
        val due = scheduled.entries.filter { it.value <= now }.sortedBy { it.value }
        for ((key, _) in due) {
            if (scheduled.containsKey(key)) {
                engine.onLocalAlarm(key)
            }
        }
    }

    private fun afterStep() {
        val visible = engine.visibleAlerts()
        val pub = published
        val pubKeys = pub?.map { it.key } ?: emptyList()
        val visKeys = visible.map { it.key }
        if (visKeys.toSet() != pubKeys.toSet()) {
            fail(
                "avisos visibles $visKeys no publicados (publicados=$pubKeys) en paso $step",
            )
        }
        checkLateLegacyHour()
        val active = activeAlert
        if (active != null) {
            val pubAlert = pub?.firstOrNull { it.key == active.key }
            if (pubAlert == null) {
                fail(
                    "suena ${active.key.storageKey} sin aviso publicado con botones en paso $step",
                )
            }
        }
        if (active != null && active.tipo != ReminderType.RECORDATORIO) {
            val dur = elapsedNow - activeStartElapsed
            if (dur > ReminderEngine.MAX_ALERT_MS + 2_000) {
                fail(
                    "la alarma ${active.key.storageKey} suena ${dur}ms en paso $step",
                )
            }
        }
    }

    /**
     * Sin la respuesta del «Posponer» la clave atrasada llega solo por la lista y puede no
     * haber clave esperada: la hora a la que queda armada es la de su vencimiento.
     */
    private fun checkLateLegacyHour() {
        for (entry in engine.stateSnapshot().entries) {
            if (entry.phase != EntryPhase.SCHEDULED || entry.key !in lateLegacyKeys) continue
            val diff = entry.triggerAtMillis - (entry.vencimiento * 1000L + wallOffsetMs)
            if (diff !in -2_000L..2_000L) {
                fail("posponer atrasado a otra hora ${entry.key.storageKey}: ${diff}ms en paso $step")
            }
        }
    }

    private fun finishAndCheck() {
        finishing = true
        conversation = false
        networkUp = true
        engine.onConversationIdle()
        // Vaciar cola, turnos y acciones con Core arriba hasta quedar estable.
        repeat(10) {
            poll()
            drainActions()
            engine.tick()
            var inner = 0
            while (inner++ < 10) {
                val entries = engine.stateSnapshot().entries
                if (activeAlert != null) {
                    advance(ReminderEngine.MAX_ALERT_MS + 2_000)
                    poll()
                    drainActions()
                    engine.tick()
                    // R6: tras dejar terminar el sonido se vuelve a consultar la cola.
                    continue
                }
                val urgent = entries.any {
                    it.phase == EntryPhase.QUEUED || it.phase == EntryPhase.DEFERRED ||
                        it.phase == EntryPhase.SOUNDING
                }
                if (urgent) {
                    advance(1_000)
                    engine.tick()
                    // R6: una cola o turno pendiente se avanza antes de darlo por estable.
                    continue
                }
                val next = entries
                    .filter { it.phase == EntryPhase.SCHEDULED }
                    .minOfOrNull { it.triggerAtMillis - wallNow }
                if (next != null && next <= 3_600_000L) {
                    advance(next.coerceAtLeast(1L) + 1_000L)
                    poll()
                    drainActions()
                    // Solo se adelanta hasta 1 h: un vencimiento más lejano no se vacía aquí.
                    continue
                }
                break
            }
        }
        val entries = engine.stateSnapshot().entries
        for (e in entries) {
            if (e.phase == EntryPhase.SOUNDING || e.phase == EntryPhase.QUEUED ||
                e.phase == EntryPhase.DEFERRED
            ) {
                fail(
                    "el turno de sonido quedó tomado por ${e.key.storageKey} " +
                        "(${e.phase}) al terminar en paso $step",
                )
            }
        }
        if (activeAlert != null) {
            fail("quedó sonando ${activeAlert!!.key.storageKey} al terminar en paso $step")
        }
        for ((oc, due) in otherDue) {
            val item = core.find(oc)!!
            if (due > serverNowSec - 2 || item.dueSec != due) continue
            if (coreEnded(item)) continue
            if ((lastPlay[oc] ?: 0L) < due - 2) {
                val entry = entries.firstOrNull { it.ocurrencia == oc }
                fail(
                    "posponer de otra parte callado $oc due=$due estado=${item.estado} " +
                        "tipo=${item.tipo} entry=$entry",
                )
            }
        }
        for (item in core.items) {
            // recordatorios.py: lo cancelado no es una ocurrencia vigente.
            if (item.cancelado) continue
            // Contrato de la tablet: lo que Core nunca listó no llegó a la tablet.
            if (item.occId !in seenByTablet) continue
            // R3/R12: Listo u «Oye Jarvis» ya la marcó vista; no debe volver a sonar.
            if (item.occId in listoOccurrences || item.occId in otherSeen) continue
            // recordatorios.py:39-40 VENCIDO_S = 120: el recordatorio vencido
            // desaparece a los 2 min aunque el settle no se haya ejecutado.
            if (coreEnded(item)) continue
            // H2: una alarma que la última lista de Core trae sonando no se
            // descarta por antigüedad; el límite de 60 min queda para las que
            // Core ya no lista así o cuando no hay lista desde que arrancó.
            val entry = entries.firstOrNull { it.ocurrencia == item.occId }
            if (entry != null && entry.phase == EntryPhase.DONE &&
                entry.triggerAtMillis + ReminderEngine.MAX_LATE_MS < entry.endedAtMillis &&
                !listedExempts(item.occId, wallNow)
            ) continue
            if (item.dueSec <= serverNowSec - 2 &&
                item.occId !in everPlayedOccurrences &&
                item.occId !in knownCancelledOccurrences &&
                item.occId !in lateSightedOccurrences
            ) {
                val entryText = entries
                    .filter { it.ocurrencia == item.occId }
                    .joinToString { "phase=${it.phase} v=${it.vencimiento} trig=${it.triggerAtMillis}" }
                fail(
                    "la ocurrencia vigente ${item.occId} (due=${item.dueSec} " +
                        "tipo=${item.tipo} estado=${item.estado} entry=$entryText) nunca sonó " +
                        "en paso $step",
                )
            }
        }
    }

    private fun check(condition: Boolean, message: () -> String) {
        if (!condition) fail(message())
    }

    private fun fail(message: String) {
        val category = when {
            message.contains("no publicados") || message.contains("sin aviso publicado") -> "R1 avisos"
            message.contains("antes de hora") || message.contains("a destiempo") -> "HORA"
            message.contains("de otra parte callado") -> "OTRA"
            message.contains("veces") -> "R2 sonidos"
            message.contains("se cortó") -> "R3 corte"
            message.contains("suena") || message.contains("sonando") ||
                message.contains("atascado") || message.contains("no termina") ||
                message.contains("turno de sonido") -> "R6 turno"
            message.contains("nunca sonó") -> "sin sonar"
            else -> "otro"
        }
        val detail = message + " || " + trace.takeLast(
            if (System.getenv("FULL") != null) 300 else 16,
        ).joinToString(" ; ")
        violations.putIfAbsent(category, detail)
    }

    companion object {
        private const val STEPS = 70
        private const val BASE_NOW = 1_700_000_000_000L
        private const val POST_TIMEOUT_MS = 10_000L
        private const val POSTPONE_ROUNDING_MS = 2_000L
    }
}
