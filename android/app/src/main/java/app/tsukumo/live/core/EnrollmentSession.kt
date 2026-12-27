package app.tsukumo.live.core

import java.net.URL

enum class EnrollProblem {
    URL,
    PIN,
    TOKEN,
    PIN_MISMATCH,
    UNREACHABLE,
    TOKEN_REJECTED,
    KEY_UNUSABLE,
    STORAGE,
}

sealed class EnrollResult {
    data class Saved(val baseUrl: URL, val pin: String) : EnrollResult()
    data class Rejected(val problem: EnrollProblem) : EnrollResult()
}

/**
 * Enrollment checks the pin with `GET /v1/health` (no token) and the token
 * with `GET /v1/live/events`. Nothing is written unless both succeed.
 */
class EnrollmentSession(
    private val checkHealth: (URL, String) -> Unit,
    private val probeEvents: (URL, String, String) -> Int,
    private val store: EnrollmentStore,
    private val commit: (URL, String, String) -> Boolean = { url, pin, token ->
        store.save(url, pin, token)
        true
    },
) {
    fun enroll(rawUrl: String, rawPin: String, rawToken: String): EnrollResult {
        val url = CoreUrl.parse(rawUrl) ?: return EnrollResult.Rejected(EnrollProblem.URL)
        val pin = CertificatePin.normalize(rawPin) ?: return EnrollResult.Rejected(EnrollProblem.PIN)
        val token = DeviceToken.normalize(rawToken) ?: return EnrollResult.Rejected(EnrollProblem.TOKEN)
        try {
            checkHealth(url, pin)
        } catch (error: Exception) {
            return transport(error)
        }
        val status = try {
            probeEvents(url, pin, token)
        } catch (error: Exception) {
            return transport(error)
        }
        if (status == 401) return EnrollResult.Rejected(EnrollProblem.TOKEN_REJECTED)
        if (status != 200) return EnrollResult.Rejected(EnrollProblem.UNREACHABLE)
        if (!commit(url, pin, token)) return EnrollResult.Rejected(EnrollProblem.UNREACHABLE)
        return EnrollResult.Saved(url, pin)
    }

    private fun transport(error: Exception): EnrollResult.Rejected {
        return if (PinFailure.isPinMismatch(error)) {
            EnrollResult.Rejected(EnrollProblem.PIN_MISMATCH)
        } else {
            EnrollResult.Rejected(EnrollProblem.UNREACHABLE)
        }
    }
}
