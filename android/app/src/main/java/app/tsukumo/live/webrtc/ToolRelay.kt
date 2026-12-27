package app.tsukumo.live.webrtc

import app.tsukumo.live.core.JsonMini
import app.tsukumo.live.webrtc.dialect.LiveCodec
import app.tsukumo.live.webrtc.idioma.IDIOMA_VOZ_ES
import app.tsukumo.live.webrtc.idioma.IdiomaVoz
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

internal data class LiveToolCall(
    val callId: String,
    val name: String,
    val argumentsJson: String,
    val argumentsOk: Boolean,
    /** Si la persona habló desde la llamada anterior con la misma orden; null si no se sabe. */
    val userSpoke: Boolean? = null,
)

/** Herramienta local de despedida: nunca se manda a `/tool`. */
internal const val GOODBYE_TOOL = "terminar_conversacion"

/**
 * Herramienta que pide callar: el audio no iba dirigido a Tsukumo. Se maneja en
 * la app y nunca va a `/tool`.
 */
internal const val NOT_ADDRESSED_TOOL = "no_es_para_mi"

/**
 * Única llave del `function_result` de [NOT_ADDRESSED_TOOL]: por defecto no se
 * envía y la medición decide. Ninguna otra herramienta se contesta aquí.
 */
internal const val SEND_NOT_ADDRESSED_RESULT = false

internal fun sendNotAddressedResult(): Boolean = SEND_NOT_ADDRESSED_RESULT

internal enum class GeminiLocalTool { GOODBYE, NOT_ADDRESSED, RELAY }

internal fun geminiToolRoute(name: String): GeminiLocalTool = when {
    isGoodbyeTool(name) -> GeminiLocalTool.GOODBYE
    name.trim() == NOT_ADDRESSED_TOOL -> GeminiLocalTool.NOT_ADDRESSED
    else -> GeminiLocalTool.RELAY
}

/** Herramienta que controla un aparato; su orden se agrupa por `nombre`. */
internal const val DISPOSITIVO_TOOL = "dispositivo"

internal fun isGoodbyeTool(name: String): Boolean = name.trim() == GOODBYE_TOOL

/**
 * Clave de orden de una herramienta: `luz` es una sola, y `dispositivo` se
 * agrupa por `nombre`, para que dos órdenes al mismo aparato salgan en orden y
 * dos aparatos distintos (o `luz` y un aparato) vayan a la vez.
 */
internal fun toolKey(call: LiveToolCall): String {
    if (call.name != DISPOSITIVO_TOOL) return call.name
    val name = JsonMini.stringValue(call.argumentsJson, "nombre")?.trim().orEmpty()
    return "$DISPOSITIVO_TOOL:$name"
}

/**
 * La llamada sale del hilo que recibió el canal. Si Core falla, el resultado
 * vuelve con `is_error` y el cierre de la sesión no espera esta red.
 */
internal class ToolRelay(
    executor: Executor,
    private val codec: LiveCodec,
    private val keyFor: (LiveToolCall) -> String = ::toolKey,
    maxQueuedPerKey: Int = DEFAULT_MAX_QUEUED_PER_KEY,
    private val idioma: IdiomaVoz = IDIOMA_VOZ_ES,
    private val submit: (
        callId: String,
        name: String,
        argumentsJson: String,
        userSpoke: Boolean?,
    ) -> LiveToolOutcome,
) {
    private val lanes = KeyedSerialExecutor(executor, maxQueuedPerKey)
    private val seenLock = Any()
    private val seen = LinkedHashSet<String>()

    fun handle(
        call: LiveToolCall,
        onAccepted: () -> Unit = {},
        send: (String) -> Unit,
    ): Boolean {
        if (!remember(call.callId)) return false
        onAccepted()
        val task = Runnable {
            var outcome = errorOutcome()
            try {
                outcome = if (!call.argumentsOk) {
                    errorOutcome()
                } else {
                    try {
                        submit(call.callId, call.name, call.argumentsJson, call.userSpoke)
                    } catch (_: Exception) {
                        errorOutcome()
                    }
                }
            } catch (_: Throwable) {
                outcome = errorOutcome()
            } finally {
                // El fin de la herramienta se avisa pase lo que pase.
                reply(call, outcome, send)
            }
        }
        val reject: () -> Unit = {
            // Cola llena, cerrada o carril detenido: igual hay que contestar el
            // error, desde el hilo que sea y sin caerse.
            reply(call, errorOutcome(), send)
        }
        try {
            lanes.execute(keyFor(call), task, reject)
        } catch (_: RejectedExecutionException) {
            reject()
            return false
        } catch (_: Throwable) {
            // Un fallo distinto del rechazo tampoco puede tumbar el hilo de
            // señalización: igual se contesta el error, una sola vez.
            reject()
            return false
        }
        return true
    }

    /**
     * La orden no va a Core: se contesta el error, salvo que ese `call_id` ya
     * se haya atendido.
     */
    fun reject(call: LiveToolCall, send: (String) -> Unit) {
        if (remember(call.callId)) reply(call, errorOutcome(), send)
    }

    fun close() {
        lanes.close()
    }

    private fun reply(call: LiveToolCall, outcome: LiveToolOutcome, send: (String) -> Unit) {
        runCatching { codec.toolResult(call, outcome).forEach(send) }
    }

    private fun errorOutcome() =
        LiveToolOutcome(isError = true, result = idioma.errorHerramienta, httpStatus = null)

    /** Un mismo `call_id` dos veces es una sola llamada a Core. */
    private fun remember(callId: String): Boolean = synchronized(seenLock) {
        if (!seen.add(callId)) return false
        while (seen.size > MAX_SEEN_CALLS) {
            val oldest = seen.iterator()
            oldest.next()
            oldest.remove()
        }
        true
    }

    private companion object {
        const val MAX_SEEN_CALLS = 256
        const val DEFAULT_MAX_QUEUED_PER_KEY = 16
    }
}
