package app.tsukumo.live.webrtc

import app.tsukumo.live.webrtc.dialect.LiveEvent
import app.tsukumo.live.webrtc.dialect.Speaker

/**
 * Por qué se cerró la conversación. El valor de [wire] es el que queda en
 * `close_reason` dentro de `WEBRTC_SESSION_REPORT`.
 */
internal enum class ConversationCloseReason(val wire: String) {
    IDLE("idle"),
    GOODBYE("goodbye"),
    BUDGET("budget"),
    SCREEN("screen"),
    EXPIRED("expired"),
    RECONNECTION("reconnection"),
    NOT_ADDRESSED("not_addressed"),
    REVOKED("revoked"),
    CORE_STOPPED("core_stopped"),
    OTHER("other"),
}

/** De dónde salió la sesión: la prueba solo existe en la palabra clave. */
enum class SessionOrigin {
    WAKE_WORD,
    SCREEN,
    RECONNECTION,
}

/**
 * La conversación a prueba solo tiene sentido cuando la abrió la palabra clave
 * contra Gemini. Una sesión de pantalla o la reconexión de una conversación ya
 * confirmada no se cierran por no haberse dirigido a Tsukumo.
 */
internal fun trialApplies(origin: SessionOrigin, usesCoreGemini: Boolean): Boolean =
    origin == SessionOrigin.WAKE_WORD && usesCoreGemini

/** Traduce el motivo interno de [LiveWebRtcSession.close] al del reporte. */
internal fun classifyCloseReason(reason: String): String {
    val text = reason.lowercase()
    return when {
        "manual" in text || "usuario" in text -> ConversationCloseReason.SCREEN.wire
        "budget" in text || "402" in text -> ConversationCloseReason.BUDGET.wire
        "max_seconds" in text || "expire" in text || "venc" in text -> ConversationCloseReason.EXPIRED.wire
        "not_addressed" in text || "no dirigido" in text -> ConversationCloseReason.NOT_ADDRESSED.wire
        "idle" in text || "silencio" in text -> ConversationCloseReason.IDLE.wire
        "goodbye" in text || "despedida" in text || GOODBYE_TOOL in text -> ConversationCloseReason.GOODBYE.wire
        "reconnection" in text || "reconex" in text -> ConversationCloseReason.RECONNECTION.wire
        "revoked" in text -> ConversationCloseReason.REVOKED.wire
        "core_stopped" in text -> ConversationCloseReason.CORE_STOPPED.wire
        else -> ConversationCloseReason.OTHER.wire
    }
}

/**
 * Política pura del silencio de una conversación Live.
 *
 * Cuenta como actividad una transcripción del usuario, un inicio o fin de
 * audio y una herramienta pendiente. Mientras haya una
 * `function_call` sin resultado no se cierra, y entre `output.audio.start` y
 * `output.audio.stop` tampoco. Un `start` sin `stop` no deja la sesión abierta
 * para siempre: pasado [audioStreamCapMs] el vigilante cierra igual.
 *
 * El reloj se inyecta para poder probarla sin esperar.
 */
internal class ConversationIdlePolicy(
    private val clockMs: () -> Long,
    private val idleMs: Long = DEFAULT_IDLE_MS,
    private val audioStreamCapMs: Long = DEFAULT_AUDIO_STREAM_CAP_MS,
    private val toolCapMs: Long = DEFAULT_TOOL_CAP_MS,
) {
    private val lock = Any()
    private var lastActivityMs = clockMs()
    /**
     * Última actividad que prueba que Tsukumo habló o actuó: audio propio,
     * herramienta real o conexión. La llamada de audio ajeno vuelve aquí.
     */
    private var lastConfirmedMs = lastActivityMs
    private val openStreams = LinkedHashMap<String, Long>()
    private val pendingTools = LinkedHashMap<String, Long>()
    private var toolSequence = 0

    fun onEvent(event: LiveEvent) {
        synchronized(lock) {
            when (event) {
                is LiveEvent.Transcript -> if (event.speaker == Speaker.USER) touch()
                is LiveEvent.AudioStart -> {
                    // Un start nuevo reemplaza la marca vieja: si Gemini
                    // reutiliza el id (o llega vacío) la respuesta nueva no
                    // hereda un vencimiento ya gastado.
                    openStreams[event.streamId ?: ""] = clockMs()
                    touchConfirmed()
                }
                is LiveEvent.AudioStop -> {
                    openStreams.remove(event.streamId ?: "")
                    touchConfirmed()
                }
                else -> Unit
            }
        }
    }

    fun onToolCall(callId: String? = null) {
        synchronized(lock) {
            pendingTools[key(callId)] = clockMs()
            touchConfirmed()
        }
    }

    fun onToolResult(callId: String? = null) {
        synchronized(lock) {
            if (callId != null && pendingTools.remove(callId) == null) {
                // Nada que soltar para ese id.
            } else if (callId == null) {
                pendingTools.keys.firstOrNull()?.let { pendingTools.remove(it) }
            }
            touchConfirmed()
        }
    }

    /**
     * Gemini pidió callar: lo oído no iba dirigido. No cuenta como actividad y
     * deshace lo que sumó el transcript ajeno, para que la televisión de fondo
     * no mantenga la conversación abierta.
     */
    fun onNotAddressed() {
        synchronized(lock) {
            lastActivityMs = lastConfirmedMs
        }
    }

    /**
     * Una respuesta quedó muda por `no_es_para_mi`: no alarga la conversación
     * ni deja su stream abierto impidiendo el cierre.
     */
    fun onDiscardedAudio(streamId: String?) {
        synchronized(lock) {
            if (streamId != null) openStreams.remove(streamId)
            lastActivityMs = lastConfirmedMs
        }
    }

    /** La sesión acaba de conectar: el silencio empieza a contar desde aquí. */
    fun onConnected() {
        synchronized(lock) { touchConfirmed() }
    }

    fun audioStreaming(): Boolean = synchronized(lock) {
        val nowMs = clockMs()
        openStreams.values.any { nowMs - it < audioStreamCapMs }
    }

    /** null mientras la conversación sigue; [ConversationCloseReason.IDLE] si venció. */
    fun idleCloseReason(nowMs: Long = clockMs()): ConversationCloseReason? {
        synchronized(lock) {
            if (pendingTools.values.any { nowMs - it < toolCapMs }) return null
            if (openStreams.values.any { nowMs - it < audioStreamCapMs }) return null
            return if (nowMs - lastActivityMs >= idleMs) ConversationCloseReason.IDLE else null
        }
    }

    private fun key(callId: String?): String {
        val id = callId?.trim().orEmpty()
        return if (id.isNotEmpty()) id else "tool_${++toolSequence}"
    }

    private fun touch() {
        lastActivityMs = clockMs()
    }

    private fun touchConfirmed() {
        lastActivityMs = clockMs()
        lastConfirmedMs = lastActivityMs
    }

    companion object {
        const val DEFAULT_IDLE_MS = 60_000L
        const val DEFAULT_AUDIO_STREAM_CAP_MS = 120_000L
        const val DEFAULT_TOOL_CAP_MS = 60_000L
    }
}

/**
 * Prueba de la conversación abierta por palabra clave.
 *
 * El plazo de prueba arranca cuando se cumplen las dos cosas, en cualquier
 * orden: el audio guardado terminó de vaciarse ([onDrained]) e
 * `interaction.connected` se recibió ([onConnected]). Si Gemini nunca confirma
 * la interacción, la prueba no corre y el cierre por inactividad de
 * [ConversationIdlePolicy.DEFAULT_IDLE_MS] sigue siendo la red.
 *
 * Solo una respuesta hablada de Tsukumo (`output.audio.start`) o una
 * `function_call` demuestran que le hablaron a él; un transcript del usuario
 * por sí solo no. Si al vencer el plazo hay un transcript de usuario de los
 * últimos [DEFAULT_RECENT_TRANSCRIPT_MS] se concede una prórroga de
 * [DEFAULT_EXTENSION_MS], con tope duro de [DEFAULT_HARD_CAP_MS] desde que
 * arrancó el plazo. Sin prueba, la sesión se cierra en silencio como
 * [ConversationCloseReason.NOT_ADDRESSED].
 *
 * El reloj se inyecta para probarla sin esperar.
 */
internal class ConversationTrialPolicy(
    private val clockMs: () -> Long,
    private val trialMs: Long = DEFAULT_TRIAL_MS,
    private val extensionMs: Long = DEFAULT_EXTENSION_MS,
    private val recentTranscriptMs: Long = DEFAULT_RECENT_TRANSCRIPT_MS,
    private val hardCapMs: Long = DEFAULT_HARD_CAP_MS,
) {
    private val lock = Any()
    private var startedAtMs: Long? = null
    private var deadlineMs = 0L
    private var lastUserTranscriptMs: Long? = null
    private var addressed = false
    private var drained = false
    private var connected = false

    /** El audio guardado terminó de vaciarse: uno de los dos arranques. */
    fun onDrained() {
        synchronized(lock) {
            if (drained) return
            drained = true
            startIfReady()
        }
    }

    /** Llegó `interaction.connected`: el otro arranque, en cualquier orden. */
    fun onConnected() {
        synchronized(lock) {
            if (connected) return
            connected = true
            startIfReady()
        }
    }

    private fun startIfReady() {
        if (!drained || !connected || addressed || startedAtMs != null) return
        val start = clockMs()
        startedAtMs = start
        deadlineMs = start + minOf(trialMs, hardCapMs)
    }

    fun onEvent(event: LiveEvent) {
        synchronized(lock) {
            if (addressed) return
            when (event) {
                is LiveEvent.AudioStart -> addressed = true
                is LiveEvent.Transcript ->
                    if (event.speaker == Speaker.USER) lastUserTranscriptMs = clockMs()
                else -> Unit
            }
        }
    }

    /** Una herramienta pedida por Tsukumo también prueba que le hablaron. */
    fun onFunctionCall() {
        synchronized(lock) { addressed = true }
    }

    /** La compuerta se abrió por duda: la respuesta hablada ya es dirigida. */
    fun onAddressedAudio() {
        synchronized(lock) { addressed = true }
    }

    /**
     * Gemini pidió callar porque lo oído no iba dirigido. No prueba que le
     * hablaran y, además, quita la prórroga que hubiera dado el transcript
     * ajeno ya descartado.
     */
    fun onNotAddressed() {
        synchronized(lock) { lastUserTranscriptMs = null }
    }

    /** true en cuanto hubo `output.audio.start` o `function_call`. */
    fun passed(): Boolean = synchronized(lock) { addressed }

    /** null mientras la prueba sigue; [ConversationCloseReason.NOT_ADDRESSED] si venció. */
    fun closeReason(nowMs: Long = clockMs()): ConversationCloseReason? {
        synchronized(lock) {
            if (addressed) return null
            val start = startedAtMs ?: return null
            if (nowMs < deadlineMs) return null
            if (nowMs - start >= hardCapMs) return ConversationCloseReason.NOT_ADDRESSED
            val transcript = lastUserTranscriptMs
            if (transcript != null && nowMs - transcript <= recentTranscriptMs) {
                deadlineMs = minOf(deadlineMs + extensionMs, start + hardCapMs)
            }
            if (nowMs < deadlineMs) return null
            return ConversationCloseReason.NOT_ADDRESSED
        }
    }

    companion object {
        const val DEFAULT_TRIAL_MS = 15_000L
        const val DEFAULT_EXTENSION_MS = 5_000L
        const val DEFAULT_RECENT_TRANSCRIPT_MS = 3_000L
        const val DEFAULT_HARD_CAP_MS = 25_000L
    }
}
