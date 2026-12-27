package app.tsukumo.live.webrtc

import app.tsukumo.live.core.JsonMini

/** Punto único: Gemini a veces entrega el nombre con el prefijo `google:`. */
internal fun normalizeToolName(raw: String): String {
    val name = raw.trim()
    return if (name.startsWith(GOOGLE_TOOL_PREFIX)) {
        name.removePrefix(GOOGLE_TOOL_PREFIX).trim()
    } else {
        name
    }
}

private const val GOOGLE_TOOL_PREFIX = "google:"

internal fun liveEventType(json: String): String {
    return JsonMini.stringValue(json, "event_type")
        ?: JsonMini.stringValue(json, "type")
        ?: ""
}

/** Texto que trae solo un `output.transcript.delta`; el resto no lo usa. */
internal fun liveTranscriptText(type: String, json: String): String? {
    if (!type.endsWith(".delta")) return null
    return JsonMini.stringValue(json, "text")
}

/** Eventos que la transcripción de depuración guarda además de las herramientas. */
internal fun isTranscribedLiveEvent(type: String): Boolean =
    type.startsWith("output.transcript.") ||
        type == "output.audio.start" ||
        type == "output.audio.stop" ||
        type == "output.interrupted" ||
        type == "interaction.connected"

/** Datos de un `function_result` ya enviado, tal como salieron por el canal. */
internal data class SentFunctionResult(
    val name: String,
    val isError: Boolean,
    val result: String,
)

internal fun parseSentFunctionResult(json: String): SentFunctionResult? {
    if (liveEventType(json) != "function_result") return null
    val name = JsonMini.stringValue(json, "name")?.trim().orEmpty()
    if (name.isEmpty()) return null
    return SentFunctionResult(
        name = name,
        isError = JsonMini.boolField(json, "is_error") == true,
        result = JsonMini.rawValue(json, "result") ?: "",
    )
}

internal fun interactionCancelEvent(): String = """{"event_type":"interaction.cancel"}"""

internal fun functionResultEvent(callId: String, name: String, isError: Boolean, result: String): String {
    return buildString {
        append("{\"event_type\":\"function_result\",\"call_id\":")
        append(JsonMini.string(callId))
        append(",\"name\":")
        append(JsonMini.string(name))
        append(",\"is_error\":")
        append(if (isError) "true" else "false")
        append(",\"result\":{\"mensaje\":")
        append(JsonMini.string(result))
        append("}}")
    }
}

/**
 * `arguments` puede llegar como objeto o como texto JSON. Si no es un objeto,
 * no se reenvía: la forma exacta no está verificada contra la API real.
 */
internal fun parseGeminiFunctionCall(json: String): LiveToolCall? {
    if (liveEventType(json) != "function_call") return null
    val callId = JsonMini.stringValue(json, "call_id")?.trim().orEmpty()
    if (callId.isEmpty()) return null
    val name = normalizeToolName(JsonMini.stringValue(json, "name")?.trim().orEmpty())
    val (arguments, ok) = argumentsOf(JsonMini.rawValue(json, "arguments"))
    return LiveToolCall(
        callId = callId,
        name = name,
        argumentsJson = arguments,
        argumentsOk = ok && callId.isNotEmpty() && name.isNotEmpty(),
    )
}

private fun argumentsOf(raw: String?): Pair<String, Boolean> {
    if (raw.isNullOrBlank()) return "{}" to false
    JsonMini.strictObject(raw)?.let { return it to true }
    val text = JsonMini.stringValue("""{"v":$raw}""", "v") ?: return "{}" to false
    val inner = JsonMini.strictObject(text) ?: return "{}" to false
    return inner to true
}

internal data class LiveEventDisposition(
    val terminal: Boolean,
    val failed: Boolean,
    val errorCode: String?,
)

/**
 * La guía de Live Interactions no dice qué códigos de `error` son fatales.
 * Por eso todo evento `error`, y `interaction.status_update` con `failed`,
 * cierran la sesión como fallo. `completed` y `cancelled` también terminan,
 * sin ser fallo. `interaction.requires_reconnection` no es un error y no cierra.
 * En el log solo entra `error.code`, nunca el mensaje.
 */
internal fun liveEventDisposition(json: String): LiveEventDisposition {
    val type = liveEventType(json)
    val status = JsonMini.stringValue(json, "status")?.trim().orEmpty()
    val terminalStatus = type == "interaction.status_update" &&
        status in setOf("completed", "failed", "cancelled")
    val terminalType = type == "session.closed" ||
        type == "interaction.completed" ||
        type == "interaction.cancelled" ||
        type == "error"
    val failed = type == "error" || (type == "interaction.status_update" && status == "failed")
    val errorCode = when {
        type == "error" -> {
            val nested = JsonMini.rawValue(json, "error")
            nested?.let { JsonMini.stringValue(it, "code") }?.trim()?.takeIf { it.isNotEmpty() }
        }
        failed -> "failed"
        else -> null
    }
    return LiveEventDisposition(
        terminal = terminalType || terminalStatus,
        failed = failed,
        errorCode = errorCode,
    )
}

internal fun liveErrorLogLine(errorCode: String?): String = "error.code=${errorCode ?: "unknown"}"
