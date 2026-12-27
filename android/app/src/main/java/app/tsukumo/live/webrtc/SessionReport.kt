package app.tsukumo.live.webrtc

import org.json.JSONObject
import org.webrtc.RTCStatsReport

/**
 * Reporte de la sesión detrás de un único candado. Todas las escrituras y la
 * lectura final pasan por aquí, así una renovación tardía o un evento del
 * canal no choca con las escrituras de cierre. Ningún `put` hace JNI ni llama
 * callbacks: el que necesita trabajo externo lo hace fuera y entra solo a
 * dejar el resultado.
 */
internal class SessionReport {
    private val lock = Any()
    private val values = LinkedHashMap<String, Any?>()

    fun put(key: String, value: Any?) {
        synchronized(lock) {
            if (value == null) values.remove(key) else values[key] = value
        }
    }

    fun optInt(key: String, fallback: Int = 0): Int =
        synchronized(lock) { (values[key] as? Number)?.toInt() ?: fallback }

    /** Suma uno al contador y devuelve el valor nuevo, bajo el mismo candado. */
    fun incrementInt(key: String): Int = synchronized(lock) {
        val next = ((values[key] as? Number)?.toInt() ?: 0) + 1
        values[key] = next
        next
    }

    /** Copia para leer o guardar sin bloquear a quien siga escribiendo. */
    fun snapshot(): JSONObject = synchronized(lock) { JSONObject(values) }
}

/**
 * Contadores del reporte de sesión. Nunca guarda texto de transcripción ni
 * argumentos: solo nombres de evento y números.
 */
internal class SessionEventStats {
    private val lock = Any()
    private val counts = mutableMapOf<String, Int>()
    private var functionCalls = 0
    private var functionResults = 0
    private var notAddressedTools = 0

    fun onEvent(type: String) {
        if (type.isBlank()) return
        synchronized(lock) {
            counts[type] = (counts[type] ?: 0) + 1
        }
    }

    fun onFunctionCallReceived() {
        synchronized(lock) { functionCalls += 1 }
    }

    fun onFunctionResultSent() {
        synchronized(lock) { functionResults += 1 }
    }

    fun onNotAddressedToolReceived() {
        synchronized(lock) { notAddressedTools += 1 }
    }

    fun functionCallsReceived(): Int = synchronized(lock) { functionCalls }

    fun functionResultsSent(): Int = synchronized(lock) { functionResults }

    fun notAddressedToolsReceived(): Int = synchronized(lock) { notAddressedTools }

    /** Copia de los conteos por tipo de evento, sin texto ni argumentos. */
    fun counts(): Map<String, Int> = synchronized(lock) { counts.toMap() }
}

internal data class RtpAudioCounters(
    val packetsSent: Long,
    val bytesSent: Long,
    val packetsReceived: Long,
    val bytesReceived: Long,
)

internal fun rtpAudioCounters(stats: List<Map<String, Any?>>): RtpAudioCounters {
    var packetsSent = 0L
    var bytesSent = 0L
    var packetsReceived = 0L
    var bytesReceived = 0L
    for (stat in stats) {
        val type = stat["type"] as? String ?: continue
        val kind = (stat["kind"] as? String) ?: (stat["mediaType"] as? String) ?: continue
        if (kind != "audio") continue
        when (type) {
            "outbound-rtp" -> {
                packetsSent += number(stat["packetsSent"])
                bytesSent += number(stat["bytesSent"])
            }
            "inbound-rtp" -> {
                packetsReceived += number(stat["packetsReceived"])
                bytesReceived += number(stat["bytesReceived"])
            }
        }
    }
    return RtpAudioCounters(packetsSent, bytesSent, packetsReceived, bytesReceived)
}

private fun number(value: Any?): Long = when (value) {
    is Number -> value.toLong()
    else -> 0L
}

internal fun rtcStatsSnapshot(report: RTCStatsReport): List<Map<String, Any?>> =
    report.statsMap.values.map { stat -> stat.members + mapOf("type" to stat.type) }
