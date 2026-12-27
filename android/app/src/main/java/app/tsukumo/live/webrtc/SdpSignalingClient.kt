package app.tsukumo.live.webrtc

import app.tsukumo.live.webrtc.idioma.IDIOMA_VOZ_ES
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

data class OfferMetadata(
    val mode: String = "station",
    val codec: String = "opus",
    val sampleRate: Int = HandoverFeeder.DEFAULT_SAMPLE_RATE,
    val includeVideo: Boolean = true,
    val preRollMs: Int = 1500,
    val maxRingDelayMs: Int = HandoverFeeder.DEFAULT_MAX_RING_DELAY_MS,
    val liveDurationMs: Int? = null,
)

data class OfferExchangeResult(
    val sessionId: String,
    val answerSdp: String,
    val maxSeconds: Int? = null,
    val provider: String? = null,
    /** Core puede renovar esta sesión; `max_seconds` es solo el primer tramo. */
    val renewable: Boolean = false,
    /** El dialecto que Core dice hablar; null si es un Core que no lo informa. */
    val dialect: String? = null,
)

data class LiveToolOutcome(
    val isError: Boolean,
    val result: String,
    val httpStatus: Int?,
)

/**
 * Intercambio SDP. [StubSignalingClient] habla con el stub local.
 * [app.tsukumo.live.webrtc.CoreSignalingClient] habla con Tsukumo Core.
 */
interface SdpSignalingClient {
    /** La sesión dura `max_seconds` de Core, no el tope local de 900 s. */
    val usesCoreCap: Boolean get() = false

    fun exchangeOffer(offerSdp: String, metadata: OfferMetadata): OfferExchangeResult

    /** `POST /v1/live/session/{id}/close`. El stub no lo usa. */
    fun closeLiveSession(sessionId: String) {}

    /**
     * `POST /v1/live/session/{id}/renew`. Solo Core con `renewable: true`;
     * el stub y GPT-Live devuelven [RenewOutcome.Unsupported].
     */
    fun renewSession(sessionId: String): RenewOutcome = RenewOutcome.Unsupported

    /** `POST /v1/live/session/{id}/tool`. El stub no ejecuta herramientas. */
    fun submitTool(
        sessionId: String,
        callId: String,
        name: String,
        argumentsJson: String,
        userSpoke: Boolean? = null,
    ): LiveToolOutcome {
        return LiveToolOutcome(isError = true, result = IDIOMA_VOZ_ES.sinHerramienta, httpStatus = null)
    }

    /**
     * Notificacion opcional de cierre con estadisticas del feeder para que el
     * stub local devuelva su verificacion RTP/PCM.
     */
    fun completeSession(sessionId: String, feederStats: JSONObject? = null): JSONObject? = null
}

/**
 * Cliente HTTP minimo contra el stub local (`android/spike-stub/server.mjs`).
 * Solo acepta direcciones loopback o RFC1918 via [StubUrlPolicy].
 */
class StubSignalingClient(
    rawBaseUrl: String,
    private val connectTimeoutMs: Int = 20_000,
    private val readTimeoutMs: Int = 30_000,
    texto: TextoPantalla = textoSinRecursos,
) : SdpSignalingClient {
    val baseUrl: String = StubUrlPolicy.normalize(rawBaseUrl, texto)

    override fun exchangeOffer(offerSdp: String, metadata: OfferMetadata): OfferExchangeResult {
        val payload = JSONObject().apply {
            put("type", "offer")
            put("sdp", offerSdp)
            put("mode", metadata.mode)
            put("codec", metadata.codec)
            put("sample_rate", metadata.sampleRate)
            put("drain_mode", HandoverFeeder.DRAIN_MODE)
            put("clip_sent", false)
            put("include_video", metadata.includeVideo)
            put("pre_roll_ms", metadata.preRollMs)
            put("max_ring_delay_ms", metadata.maxRingDelayMs)
            if (metadata.liveDurationMs != null) {
                put("live_duration_ms", metadata.liveDurationMs)
            }
        }
        val response = postJson("${baseUrl.trimEnd('/')}/offer", payload)
        val sessionId = response.optString("session_id", "").trim()
        val answerSdp = response.optString("sdp", "")
        check(sessionId.isNotEmpty()) { "Respuesta del stub sin session_id" }
        check(answerSdp.isNotBlank()) { "Respuesta del stub sin answer sdp" }
        // Solo el stub de desarrollo: el answer no puede mandar el medio a una IP publica.
        StubAnswerPolicy.rejectPublicMediaAddresses(answerSdp)
        val maxSeconds = if (response.has("max_seconds") && !response.isNull("max_seconds")) {
            response.getInt("max_seconds")
        } else {
            null
        }
        return OfferExchangeResult(
            sessionId = sessionId,
            answerSdp = answerSdp,
            maxSeconds = maxSeconds,
        )
    }

    override fun completeSession(sessionId: String, feederStats: JSONObject?): JSONObject {
        val payload = JSONObject().apply {
            put("session_id", sessionId)
            if (feederStats != null) {
                put("feeder", feederStats)
            }
        }
        return postJson("${baseUrl.trimEnd('/')}/complete", payload)
    }

    private fun postJson(urlStr: String, body: JSONObject): JSONObject {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            applyDevelopmentStubPolicy()
        }
        try {
            OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { writer ->
                writer.write(body.toString())
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.let { s ->
                BufferedReader(InputStreamReader(s, StandardCharsets.UTF_8)).use { it.readText() }
            }.orEmpty()
            check(code in 200..299) { "HTTP $code desde $urlStr: $text" }
            return JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }
}

/**
 * Solo el stub de desarrollo. No seguir redirects: un 30x podria sacar la
 * senalizacion del host loopback/RFC1918 que ya valido [StubUrlPolicy].
 */
internal fun HttpURLConnection.applyDevelopmentStubPolicy() {
    instanceFollowRedirects = false
}
