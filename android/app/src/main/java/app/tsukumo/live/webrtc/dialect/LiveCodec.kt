package app.tsukumo.live.webrtc.dialect

import app.tsukumo.live.webrtc.LiveToolCall
import app.tsukumo.live.webrtc.LiveToolOutcome
import app.tsukumo.live.webrtc.SentFunctionResult

/** Traduce los mensajes de un canal. Uno por sesión: puede guardar estado. */
internal interface LiveCodec {
    fun decode(text: String): LiveMessage

    /**
     * Mensajes a enviar, en orden, con el resultado de una herramienta. La
     * sesión espera exactamente uno. La herramienta reenviada a Core se da por
     * terminada después de cada mensaje enviado: con la lista vacía queda
     * pendiente hasta su tope de silencio, y con varios se avisa una vez por
     * mensaje.
     */
    fun toolResult(call: LiveToolCall, outcome: LiveToolOutcome): List<String>

    /** Lee un mensaje ya enviado; null si no es un resultado de herramienta. */
    fun sentResult(payload: String): SentFunctionResult?

    /** null: el cierre lo hace Core. */
    fun cancel(): String?
}

internal data class LiveMessage(
    /** Nombre original del evento, para estadísticas y depuración. */
    val wireType: String,
    val events: List<LiveEvent>,
    /** No es null si la transcripción de depuración guarda este mensaje. */
    val record: LiveRecord? = null,
)

internal data class LiveRecord(val source: String?, val streamId: String?)

internal enum class Speaker { USER, ASSISTANT, UNKNOWN }

internal enum class Phase { START, DELTA, STOP, OTHER }

internal sealed interface LiveEvent {
    /** El proveedor ya acepta la orden. */
    data object Ready : LiveEvent

    data class AudioStart(val streamId: String?) : LiveEvent

    data class AudioStop(val streamId: String?) : LiveEvent

    /** [text] solo viene en [Phase.DELTA]. */
    data class Transcript(
        val speaker: Speaker,
        val phase: Phase,
        val id: String?,
        val text: String?,
    ) : LiveEvent

    data class ToolCall(val call: LiveToolCall) : LiveEvent

    data object ReconnectRequired : LiveEvent

    data class Ended(val failed: Boolean, val code: String?) : LiveEvent
}
