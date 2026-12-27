package app.tsukumo.live.reminders

import java.util.Base64

/**
 * Formato de líneas con campos en Base64 para el texto y la ocurrencia: el
 * texto de un recordatorio puede traer comillas, saltos de línea o dos puntos.
 * Un documento sin cabecera válida se rechaza; una línea corrupta se ignora
 * sin botar el resto del estado.
 */
object ReminderStateCodec {
    private const val HEADER = "v2"

    fun encode(state: ReminderState): String {
        val out = StringBuilder()
        out.append(HEADER).append('\n')
        out.append("C\t")
            .append(state.serverOffsetMs).append('\t')
            .append(if (state.actionsPaused) "1" else "0").append('\t')
            .append(state.savedElapsedRealtimeMs).append('\n')
        for (e in state.entries) {
            out.append("E\t")
                .append(b64(e.ocurrencia)).append('\t')
                .append(e.vencimiento).append('\t')
                .append(e.tipo.name).append('\t')
                .append(b64(e.texto)).append('\t')
                .append(e.triggerAtMillis).append('\t')
                .append(e.phase.name).append('\t')
                .append(e.dueAtMillis).append('\t')
                .append(if (e.quiet) "1" else "0").append('\t')
                .append(e.startedAtMillis).append('\t')
                .append(e.endedAtMillis).append('\t')
                .append(e.postponedThrough).append('\n')
        }
        // Línea aparte: una versión anterior la ignora sin botar la entrada.
        for (e in state.entries) {
            if (e.unattended) out.append("U\t").append(b64(e.ocurrencia)).append('\n')
        }
        for (a in state.pendingActions) {
            out.append("P\t")
                .append(b64(a.key.ocurrencia)).append('\t')
                .append(a.key.vencimiento).append('\t')
                .append(a.type.name).append('\t')
                .append(a.minutos).append('\t')
                .append(a.queuedAtMillis).append('\t')
                .append(a.attempts).append('\t')
                .append(a.nextAttemptAtMillis).append('\t')
                .append(a.targetAtMillis).append('\t')
                .append(a.sentAtMillis).append('\n')
        }
        for (a in state.pendingActions) {
            if (a.hasta == null && a.expectedVencimiento == null) continue
            out.append("Q\t")
                .append(b64(a.actionId)).append('\t')
                .append(a.hasta?.toString() ?: "").append('\t')
                .append(a.expectedVencimiento?.toString() ?: "").append('\n')
        }
        for (oc in state.listedSounding) {
            out.append("L\t")
                .append(state.listedSoundingAtMillis).append('\t')
                .append(b64(oc)).append('\n')
        }
        return out.toString()
    }

    fun decode(raw: String): ReminderState? {
        if (raw.isEmpty()) return ReminderState()
        val lines = raw.split('\n').map { it.trimEnd('\r') }.filter { it.isNotEmpty() }
        val header = lines.firstOrNull() ?: return null
        return when (header) {
            HEADER -> decodeV2(lines.drop(1))
            else -> null
        }
    }

    private fun decodeV2(lines: List<String>): ReminderState {
        val entries = mutableListOf<ReminderEntry>()
        val pending = mutableListOf<PendingAction>()
        val extras = mutableMapOf<String, Pair<Long?, Long?>>()
        val listed = linkedSetOf<String>()
        val unattended = mutableSetOf<String>()
        var listedAt = 0L
        var serverOffsetMs = 0L
        var actionsPaused = false
        var savedElapsed = -1L
        for (line in lines) {
            try {
                val fields = line.split('\t')
                when (fields[0]) {
                    "C" -> if (fields.size >= 3) {
                        serverOffsetMs = fields[1].toLongOrNull() ?: serverOffsetMs
                        actionsPaused = fields[2] == "1"
                        if (fields.size >= 4) {
                            savedElapsed = fields[3].toLongOrNull() ?: savedElapsed
                        }
                    }
                    "E" -> parseEntry(fields)?.let { entries += it }
                    "P" -> parseAction(fields)?.let { pending += it }
                    "Q" -> parseActionExtra(fields)?.let { (id, extra) -> extras[id] = extra }
                    "U" -> if (fields.size == 2) unb64(fields[1])?.let { unattended += it }
                    "L" -> if (fields.size == 3) {
                        val at = fields[1].toLongOrNull()
                        if (at != null && at > 0L) {
                            unb64(fields[2])?.let {
                                listed += it
                                if (at > listedAt) listedAt = at
                            }
                        }
                    }
                    else -> continue
                }
            } catch (_: RuntimeException) {
                continue
            }
        }
        val withExtras = pending.map { action ->
            extras[action.actionId]?.let { (hasta, expected) ->
                action.copy(hasta = hasta, expectedVencimiento = expected)
            } ?: action
        }
        return ReminderState(
            entries = entries.map {
                if (it.ocurrencia in unattended) it.copy(unattended = true) else it
            },
            pendingActions = withExtras,
            serverOffsetMs = serverOffsetMs,
            actionsPaused = actionsPaused,
            savedElapsedRealtimeMs = savedElapsed,
            listedSounding = listed,
            listedSoundingAtMillis = if (listed.isEmpty()) 0L else listedAt,
        )
    }

    private fun parseActionExtra(fields: List<String>): Pair<String, Pair<Long?, Long?>>? {
        if (fields.size != 4) return null
        val id = unb64(fields[1]) ?: return null
        val hasta = if (fields[2].isEmpty()) null else fields[2].toLongOrNull() ?: return null
        val expected = if (fields[3].isEmpty()) null else fields[3].toLongOrNull() ?: return null
        if (hasta != null && hasta <= 0L) return null
        if (expected != null && expected <= 0L) return null
        if (hasta == null && expected == null) return null
        return id to (hasta to expected)
    }

    private fun parseEntry(fields: List<String>): ReminderEntry? {
        if (fields.size != 11 && fields.size != 12) return null
        val ocurrencia = unb64(fields[1]) ?: return null
        val vencimiento = fields[2].toLongOrNull() ?: return null
        val tipo = runCatching { ReminderType.valueOf(fields[3]) }.getOrNull() ?: return null
        val texto = unb64(fields[4]) ?: return null
        val trigger = fields[5].toLongOrNull() ?: return null
        val phase = runCatching { EntryPhase.valueOf(fields[6]) }.getOrNull() ?: return null
        val dueAt = fields[7].toLongOrNull() ?: return null
        val quiet = fields[8] == "1"
        val started = fields[9].toLongOrNull() ?: return null
        val ended = fields[10].toLongOrNull() ?: return null
        val postponedThrough = if (fields.size >= 12) {
            fields[11].toLongOrNull() ?: return null
        } else {
            0L
        }
        return ReminderEntry(
            ocurrencia = ocurrencia,
            tipo = tipo,
            texto = texto,
            vencimiento = vencimiento,
            triggerAtMillis = trigger,
            phase = phase,
            dueAtMillis = dueAt,
            quiet = quiet,
            startedAtMillis = started,
            endedAtMillis = ended,
            postponedThrough = postponedThrough,
        )
    }

    private fun parseAction(fields: List<String>): PendingAction? {
        if (fields.size != 9 && fields.size != 10) return null
        val ocurrencia = unb64(fields[1]) ?: return null
        val vencimiento = fields[2].toLongOrNull() ?: return null
        val type = runCatching { ReminderActionType.valueOf(fields[3]) }.getOrNull() ?: return null
        val minutos = fields[4].toIntOrNull() ?: return null
        val queuedAt = fields[5].toLongOrNull() ?: return null
        val attempts = fields[6].toIntOrNull() ?: return null
        val next = fields[7].toLongOrNull() ?: return null
        val target = fields[8].toLongOrNull() ?: return null
        val sentAt = if (fields.size >= 10) {
            fields[9].toLongOrNull() ?: return null
        } else {
            0L
        }
        return PendingAction(
            key = ReminderKey(ocurrencia, vencimiento),
            type = type,
            minutos = minutos,
            queuedAtMillis = queuedAt,
            attempts = attempts,
            nextAttemptAtMillis = next,
            targetAtMillis = target,
            sentAtMillis = sentAt,
        )
    }

    private fun b64(text: String): String =
        Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

    private fun unb64(raw: String): String? = try {
        String(Base64.getDecoder().decode(raw), Charsets.UTF_8)
    } catch (_: IllegalArgumentException) {
        null
    }
}
