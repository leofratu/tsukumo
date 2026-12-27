package app.tsukumo.live.core

/**
 * Decisión de un evento de control mientras la sesión se arma o ya corre.
 * Un evento SSE `close`, `revoked` o `budget.revoked` cierra la sesión activa.
 * Si el evento nombra otra `session_id`, no se toca la sesión en curso.
 * Con la sesión todavía sin id, `closesActive` queda en false: el armado
 * se aborta o se anota el id, no se trata como la sesión ya conocida.
 * `reason=revoked` (y el nombre viejo `revoked`) revoca el enrolamiento.
 * Un cierre sin `session_id` aborta el armado; con id, se recuerda hasta
 * que el POST /session devuelva ese mismo id.
 */
data class SseSessionSignal(
    val closesActive: Boolean,
    val abortArming: Boolean,
    val pendingSessionId: String?,
    val revokesEnrollment: Boolean,
)

fun sseSessionSignal(event: SseEvent, activeSessionId: String?): SseSessionSignal {
    val type = controlType(event) ?: return idleSignal()
    if (type != LiveEvent.CLOSE && type != "revoked" && type != LiveEvent.BUDGET_REVOKED) {
        return idleSignal()
    }
    val reason = jsonField(event.data, "reason")
    val revokes = type == "revoked" || reason == "revoked"
    val target = jsonField(event.data, "session_id")
    if (revokes) {
        return if (activeSessionId == null) {
            SseSessionSignal(
                closesActive = false,
                abortArming = true,
                pendingSessionId = null,
                revokesEnrollment = true,
            )
        } else {
            SseSessionSignal(
                closesActive = true,
                abortArming = false,
                pendingSessionId = null,
                revokesEnrollment = true,
            )
        }
    }
    if (activeSessionId == null) {
        return if (target == null) {
            SseSessionSignal(false, true, null, false)
        } else {
            SseSessionSignal(false, false, target, false)
        }
    }
    val matches = target == null || target == activeSessionId
    return SseSessionSignal(matches, false, null, false)
}

private fun idleSignal() = SseSessionSignal(
    closesActive = false,
    abortArming = false,
    pendingSessionId = null,
    revokesEnrollment = false,
)

fun applyLiveControl(
    event: SseEvent,
    hasSession: Boolean,
    activeSessionId: String?,
    closeSession: () -> Unit,
    notePending: (String) -> Unit,
    revokeEnrollment: () -> Unit,
) {
    val signal = sseSessionSignal(event, activeSessionId)
    if (signal.revokesEnrollment) revokeEnrollment()
    if (!hasSession) return
    if (signal.closesActive || signal.abortArming) {
        closeSession()
    } else if (signal.pendingSessionId != null) {
        notePending(signal.pendingSessionId)
    }
}

/**
 * Texto con que se cierra la sesión por un evento SSE. El nombre y el motivo
 * llegan de la red y después se clasifican por su texto: solo pasan los conocidos.
 */
fun sseCloseSource(event: SseEvent): String {
    val name = when (event.name) {
        "revoked", LiveEvent.BUDGET_REVOKED -> event.name
        else -> LiveEvent.CLOSE
    }
    val reason = jsonField(event.data, "reason")
    return if (name == LiveEvent.CLOSE && reason in CORE_CLOSE_REASONS) "sse $name $reason" else "sse $name"
}

private val CORE_CLOSE_REASONS = setOf("expired", "revoked", "core_stopped")

private fun controlType(event: SseEvent): String? {
    if (event.name == LiveEvent.CLOSE || event.name == "revoked" || event.name == LiveEvent.BUDGET_REVOKED) {
        return event.name
    }
    return jsonField(event.data, "type")
}

private fun jsonField(data: String, field: String): String? {
    return JsonMini.stringField(data, field)?.trim()?.ifEmpty { null }
}
