package app.tsukumo.live.reminders

import app.tsukumo.live.core.CoreHttpClient
import app.tsukumo.live.core.CoreHttpResult
import app.tsukumo.live.core.CoreUrl
import app.tsukumo.live.core.JsonMini
import app.tsukumo.live.core.StoredEnrollment
import app.tsukumo.live.core.coreJsonHeaders
import java.net.URL
import java.net.URLEncoder

/**
 * Cliente de `GET /v1/recordatorios` y de las acciones `visto` y `posponer`.
 * Usa el mismo pin y token del registro. Un 401 llama al mismo gancho que marca
 * el registro como revocado; el resto de fallos deja lo programado como está.
 */
class CoreRemindersClient(
    private val onUnauthorized: (String) -> Unit = {},
    private val transport: (
        method: String,
        url: URL,
        pin: String,
        headers: Map<String, String>,
        body: String?,
        timeoutMs: Int,
    ) -> CoreHttpResult = { method, url, pin, headers, body, timeoutMs ->
        val client = CoreHttpClient()
        if (method == "GET") {
            client.get(url, pin, headers, timeoutMs, timeoutMs)
        } else {
            client.post(
                url,
                pin,
                headers,
                (body ?: "").toByteArray(Charsets.UTF_8),
                timeoutMs,
                timeoutMs,
            )
        }
    },
) {
    fun fetch(enrollment: StoredEnrollment, timeoutMs: Int = FETCH_TIMEOUT_MS): RemindersFetch {
        val result = try {
            val url = CoreUrl.endpoint(enrollment.baseUrl, "/v1/recordatorios")
            transport(
                "GET",
                url,
                enrollment.pin,
                coreJsonHeaders(enrollment.token, sendsBody = false),
                null,
                timeoutMs,
            )
        } catch (_: Exception) {
            return RemindersFetch.Unavailable
        }
        return try {
            if (result.code == 401) {
                unauthorized(enrollment.token)
                RemindersFetch.Unauthorized
            } else if (result.code != 200) {
                RemindersFetch.Unavailable
            } else {
                parseSnapshot(result.body)?.let { RemindersFetch.Ok(it) }
                    ?: RemindersFetch.Unavailable
            }
        } catch (_: Exception) {
            RemindersFetch.Unavailable
        }
    }

    fun visto(enrollment: StoredEnrollment, ocurrencia: String): ReminderActionOutcome =
        postAction(enrollment, ocurrencia, "visto", "")

    fun posponer(
        enrollment: StoredEnrollment,
        ocurrencia: String,
        minutos: Int,
        vencimiento: Long? = null,
        hasta: Long? = null,
    ): ReminderActionOutcome {
        val clamped = minutos.coerceIn(1, 60)
        val body = if (vencimiento != null && hasta != null) {
            """{"minutos":$clamped,"vencimiento":$vencimiento,"hasta":$hasta}"""
        } else {
            """{"minutos":$clamped}"""
        }
        return postAction(enrollment, ocurrencia, "posponer", body, ordered = vencimiento != null && hasta != null)
    }

    private fun postAction(
        enrollment: StoredEnrollment,
        ocurrencia: String,
        action: String,
        body: String,
        ordered: Boolean = false,
    ): ReminderActionOutcome {
        val result = try {
            val safe = URLEncoder.encode(ocurrencia, "UTF-8").replace("+", "%20")
            val url = CoreUrl.endpoint(enrollment.baseUrl, "/v1/recordatorios/$safe/$action")
            transport(
                "POST",
                url,
                enrollment.pin,
                coreJsonHeaders(enrollment.token, sendsBody = true),
                body,
                ACTION_TIMEOUT_MS,
            )
        } catch (_: Exception) {
            return ReminderActionOutcome.Retry
        }
        return try {
            if (result.code == 401) {
                unauthorized(enrollment.token)
                ReminderActionOutcome.Unauthorized
            } else {
                when (result.code) {
                    in 200..299 -> ReminderActionOutcome.Done(
                        longField(result.body, "vencimiento"),
                    )
                    404 -> if (JsonMini.stringField(result.body, "error") == "ocurrencia_not_found") {
                        ReminderActionOutcome.Gone
                    } else {
                        ReminderActionOutcome.Retry
                    }
                    409 -> conflictOutcome(result.body, ordered)
                    403, in 500..599 -> ReminderActionOutcome.Retry
                    else -> ReminderActionOutcome.Retry
                }
            }
        } catch (_: Exception) {
            ReminderActionOutcome.Retry
        }
    }

    private fun conflictOutcome(body: String, ordered: Boolean): ReminderActionOutcome {
        if (!ordered) return ReminderActionOutcome.Gone
        if (JsonMini.stringField(body, "error")?.trim() != "desactualizado") {
            return ReminderActionOutcome.Gone
        }
        val vencimiento = longField(body, "vencimiento") ?: return ReminderActionOutcome.Gone
        if (vencimiento <= 0L) return ReminderActionOutcome.Gone
        return ReminderActionOutcome.Outdated(vencimiento)
    }

    private fun unauthorized(token: String) {
        runCatching { onUnauthorized(token) }
    }

    companion object {
        private const val FETCH_TIMEOUT_MS = 10_000
        const val ACTION_TIMEOUT_MS = 10_000

        internal fun parseSnapshot(body: String): ReminderSnapshot? {
            val servidor = longField(body, "servidor") ?: return null
            if (servidor <= 0L) return null
            val array = JsonMini.rawValue(body, "recordatorios") ?: return null
            val elements = arrayElements(array) ?: return null
            val reminders = mutableListOf<RemoteReminder>()
            for (element in elements) {
                parseReminder(element)?.let { reminders += it }
            }
            val closures = mutableListOf<ReminderClosure>()
            JsonMini.rawValue(body, "cerrados")?.let { closedRaw ->
                arrayElements(closedRaw)?.forEach { element ->
                    parseClosure(element)?.let { closures += it }
                }
            }
            return ReminderSnapshot(servidor, reminders, closures)
        }

        private fun parseClosure(raw: String): ReminderClosure? {
            val ocurrencia = JsonMini.stringField(raw, "ocurrencia")?.trim().orEmpty()
            if (ocurrencia.isEmpty()) return null
            val vencimiento = longField(raw, "vencimiento") ?: return null
            if (vencimiento <= 0L) return null
            val revision = longField(raw, "revision") ?: return null
            if (revision < 0L) return null
            val motivo = ReminderCloseReason.fromApi(JsonMini.stringField(raw, "motivo")) ?: return null
            return ReminderClosure(ocurrencia, vencimiento, revision, motivo)
        }

        private fun parseReminder(raw: String): RemoteReminder? {
            val ocurrencia = JsonMini.stringField(raw, "ocurrencia")?.trim().orEmpty()
            if (ocurrencia.isEmpty()) return null
            val tipo = ReminderType.fromApi(JsonMini.stringField(raw, "tipo")) ?: return null
            val texto = JsonMini.stringField(raw, "texto") ?: return null
            val vencimiento = longField(raw, "vencimiento") ?: return null
            if (vencimiento <= 0L) return null
            val estado = ReminderStatus.fromApi(JsonMini.stringField(raw, "estado")) ?: return null
            val pospuesto = JsonMini.boolField(raw, "pospuesto") ?: false
            return RemoteReminder(ocurrencia, tipo, texto, vencimiento, estado, pospuesto)
        }

        private fun longField(json: String, name: String): Long? {
            val raw = JsonMini.rawValue(json, name)?.trim() ?: return null
            if (raw.isEmpty()) return null
            return raw.toLongOrNull()
        }

        /** Elements of a top-level JSON array; brackets, braces and strings respected. */
        private fun arrayElements(raw: String): List<String>? {
            val text = raw.trim()
            if (text.length < 2 || text.first() != '[' || text.last() != ']') return null
            val elements = mutableListOf<String>()
            var depth = 0
            var inString = false
            var escaped = false
            var start = 1
            for (i in 1 until text.length - 1) {
                val ch = text[i]
                if (inString) {
                    when {
                        escaped -> escaped = false
                        ch == '\\' -> escaped = true
                        ch == '"' -> inString = false
                    }
                    continue
                }
                when (ch) {
                    '"' -> inString = true
                    '{', '[' -> depth++
                    '}', ']' -> {
                        depth--
                        if (depth < 0) return null
                    }
                    ',' -> if (depth == 0) {
                        val piece = text.substring(start, i).trim()
                        if (piece.isNotEmpty()) elements += piece
                        start = i + 1
                    }
                }
            }
            if (inString || depth != 0) return null
            val tail = text.substring(start, text.length - 1).trim()
            if (tail.isNotEmpty()) elements += tail
            return elements
        }
    }
}
