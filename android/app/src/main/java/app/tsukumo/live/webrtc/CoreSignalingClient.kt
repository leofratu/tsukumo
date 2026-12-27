package app.tsukumo.live.webrtc

import app.tsukumo.live.core.CoreHttpClient
import app.tsukumo.live.core.CoreHttpResult
import app.tsukumo.live.core.CoreUrl
import app.tsukumo.live.core.CoreVoice
import app.tsukumo.live.core.JsonMini
import app.tsukumo.live.core.coreJsonHeaders
import app.tsukumo.live.webrtc.idioma.IdiomaVoz
import java.io.IOException
import java.net.URL
import java.security.cert.CertificateException
import java.util.concurrent.atomic.AtomicBoolean

class CoreSignalingException(
    val httpStatus: Int?,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * `POST /v1/live/session` contra Tsukumo Core. Una respuesta que no es 201,
 * o un fallo de red, no se reintenta: el llamador vuelve a escuchar.
 * El cierre se pide una sola vez. Un 404 significa que esta rama de Core
 * todavía no expone `POST /v1/live/session/{id}/close`.
 */
class CoreSignalingClient(
    private val base: URL,
    private val pin: String,
    private val token: String,
    private val clientVersion: String,
    private val liveProvider: String? = null,
    private val onUnauthorized: (String) -> Unit = {},
    private val onVoice: (CoreVoice) -> Unit = {},
    private val idioma: IdiomaVoz,
    /** Texto de pantalla del rechazo por cupo; la app lo toma de sus recursos. */
    private val quotaText: () -> String,
    private val transport: (URL, String, Map<String, String>, String, Int) -> CoreHttpResult =
        { url, requestPin, headers, body, timeoutMs ->
            CoreHttpClient().post(
                url,
                requestPin,
                headers,
                body.toByteArray(Charsets.UTF_8),
                timeoutMs,
            )
        },
) : SdpSignalingClient {
    override val usesCoreCap: Boolean = true

    private val closeSent = AtomicBoolean(false)

    override fun exchangeOffer(offerSdp: String, metadata: OfferMetadata): OfferExchangeResult {
        val payload = buildString {
            append("{\"mode\":")
            append(JsonMini.string(metadata.mode))
            append(",\"offer_sdp\":")
            append(JsonMini.string(offerSdp))
            append(",\"client_version\":")
            append(JsonMini.string(clientVersion))
            val provider = liveProvider?.trim().orEmpty()
            if (provider.isNotEmpty()) {
                append(",\"provider\":")
                append(JsonMini.string(provider))
            }
            append("}")
        }
        val result = post(CoreUrl.endpoint(base, "/v1/live/session"), payload)
        // Core cambió de proveedor: se guarda para que el próximo intento ya lo pida.
        if (result.code == 409 && JsonMini.stringField(result.body, "error") == "provider_mismatch") {
            report(result.body)
        }
        if (result.code == 429 && JsonMini.stringField(result.body, "error") == "provider_quota") {
            throw CoreSignalingException(result.code, quotaText())
        }
        if (result.code != 201) {
            throw CoreSignalingException(result.code, "Core rechazo la sesion: HTTP ${result.code}")
        }
        val sessionId = JsonMini.stringField(result.body, "session_id")?.trim().orEmpty()
        val answer = JsonMini.stringField(result.body, "answer_sdp").orEmpty()
        val maxSeconds = JsonMini.intField(result.body, "max_seconds")
        val provider = JsonMini.stringField(result.body, "provider")?.trim()?.ifEmpty { null }
        if (sessionId.isNotEmpty() && !safeSessionId(sessionId)) {
            throw CoreSignalingException(result.code, "session_id invalido")
        }
        if (sessionId.isEmpty() || answer.isBlank() || maxSeconds == null) {
            throw CoreSignalingException(result.code, "respuesta de Core sin sesion, answer o max_seconds")
        }
        report(result.body)
        return OfferExchangeResult(
            sessionId = sessionId,
            answerSdp = answer,
            maxSeconds = maxSeconds,
            provider = provider,
            renewable = JsonMini.boolField(result.body, "renewable") == true,
            dialect = JsonMini.stringField(result.body, "dialect")?.trim()?.ifEmpty { null },
        )
    }

    private fun report(body: String) {
        CoreVoice.from(body)?.let { voice -> runCatching { onVoice(voice) } }
    }

    override fun submitTool(
        sessionId: String,
        callId: String,
        name: String,
        argumentsJson: String,
        userSpoke: Boolean?,
    ): LiveToolOutcome {
        val safe = sessionId.trim()
        val arguments = JsonMini.strictObject(argumentsJson)
        if (!safeSessionId(safe) || callId.isEmpty() || name.isEmpty() || arguments == null) {
            return LiveToolOutcome(isError = true, result = idioma.errorHerramienta, httpStatus = null)
        }
        val body = buildString {
            append("{\"call_id\":")
            append(JsonMini.string(callId))
            append(",\"name\":")
            append(JsonMini.string(name))
            append(",\"arguments\":")
            append(arguments)
            if (userSpoke != null) {
                append(",\"hubo_voz\":")
                append(userSpoke)
            }
            append("}")
        }
        val result = try {
            post(CoreUrl.endpoint(base, "/v1/live/session/$safe/tool"), body, toolReadTimeoutMs(name))
        } catch (error: CoreSignalingException) {
            return LiveToolOutcome(
                isError = true,
                result = idioma.errorHerramienta,
                httpStatus = error.httpStatus,
            )
        }
        if (result.code != 200) {
            return LiveToolOutcome(
                isError = true,
                result = idioma.errorHerramienta,
                httpStatus = result.code,
            )
        }
        return LiveToolOutcome(
            isError = JsonMini.boolField(result.body, "is_error") ?: true,
            result = JsonMini.stringField(result.body, "result") ?: idioma.errorHerramienta,
            httpStatus = result.code,
        )
    }

    override fun closeLiveSession(sessionId: String) {
        if (!closeSent.compareAndSet(false, true)) return
        val safe = sessionId.trim()
        require(safeSessionId(safe)) { "session_id" }
        val result = post(CoreUrl.endpoint(base, "/v1/live/session/$safe/close"), "")
        if (result.code == 404) return
        if (result.code != 202 && result.code != 200) {
            throw CoreSignalingException(result.code, "Core rechazo el cierre: HTTP ${result.code}")
        }
    }

    /**
     * Una sola petición por intento: reintentar es decisión de
     * `SessionRenewal`. Un 402/404/409 no se insiste; un fallo de red o un 5xx
     * vuelve como [RenewOutcome.Network] para reintentar mientras quede tiempo.
     * Un pin o token rechazado tampoco se reintenta.
     */
    override fun renewSession(sessionId: String): RenewOutcome {
        val safe = sessionId.trim()
        if (!safeSessionId(safe)) return RenewOutcome.NotFound
        val result = try {
            post(CoreUrl.endpoint(base, "/v1/live/session/$safe/renew"), "{}")
        } catch (error: CoreSignalingException) {
            return when (error.httpStatus) {
                null -> RenewOutcome.Network
                402 -> RenewOutcome.Budget
                401, 404, 409 -> RenewOutcome.NotFound
                429, in 500..599 -> RenewOutcome.Network
                else -> RenewOutcome.NotFound
            }
        } catch (_: CertificateException) {
            return RenewOutcome.NotFound
        }
        return when (result.code) {
            200 -> JsonMini.intField(result.body, "max_seconds")
                ?.takeIf { it > 0 }
                ?.let { RenewOutcome.Extended(it) }
                ?: RenewOutcome.Network
            401, 402, 404, 409 -> if (result.code == 402) {
                RenewOutcome.Budget
            } else {
                RenewOutcome.NotFound
            }
            in 500..599 -> RenewOutcome.Network
            429 -> RenewOutcome.Network
            else -> RenewOutcome.NotFound
        }
    }

    private fun post(url: URL, body: String, readTimeoutMs: Int = corePostTimeoutMs(url.path)): CoreHttpResult {
        val result = try {
            transport(url, pin, coreJsonHeaders(token, sendsBody = true), body, readTimeoutMs)
        } catch (error: IOException) {
            throw CoreSignalingException(null, "Core no respondio: ${error.message}", error)
        }
        if (result.code == 401) {
            runCatching { onUnauthorized(token) }
            throw CoreSignalingException(result.code, "Core rechazo el token: HTTP ${result.code}")
        }
        return result
    }

    private fun safeSessionId(value: String): Boolean {
        if (!SESSION_ID.matches(value)) return false
        if (value == "." || value == ".." || ".." in value) return false
        return true
    }

    private companion object {
        val SESSION_ID = Regex("^[A-Za-z0-9._-]{1,128}$")
    }
}

internal fun corePostTimeoutMs(path: String): Int = when {
    path.endsWith("/close") -> 3_000
    path.endsWith("/tool") -> 13_000
    path.endsWith("/renew") -> 5_000
    else -> 30_000
}

/** La tele puede tardar hasta 45 s: su herramienta lleva más margen que el resto. */
internal fun toolReadTimeoutMs(name: String): Int =
    if (name.trim() == "dispositivo") 50_000 else 13_000
