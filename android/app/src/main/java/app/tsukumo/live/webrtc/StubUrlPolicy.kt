package app.tsukumo.live.webrtc

import app.tsukumo.live.R
import java.net.URI

/**
 * El stub de desarrollo no tiene autenticacion. Solo se acepta loopback o una
 * direccion RFC1918, para que un ajuste o intent no pueda mandar el microfono a
 * un host publico.
 */
object StubUrlPolicy {
    fun normalize(raw: String, texto: TextoPantalla): String {
        val trimmed = raw.trim()
        val uri = try {
            URI(trimmed)
        } catch (e: Exception) {
            throw IllegalArgumentException(texto(R.string.session_error_stub_url_invalid, emptyArray()) + ": $trimmed")
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            throw IllegalArgumentException(texto(R.string.session_error_stub_url_scheme, emptyArray()))
        }
        if (uri.userInfo != null) {
            throw IllegalArgumentException(texto(R.string.session_error_stub_url_credentials, emptyArray()))
        }
        if (!uri.query.isNullOrEmpty() || uri.fragment != null) {
            throw IllegalArgumentException(texto(R.string.session_error_stub_url_query, emptyArray()))
        }
        val host = uri.host?.trim()?.lowercase()
            ?.removePrefix("[")
            ?.removeSuffix("]")
            .orEmpty()
        if (host.isEmpty() || !isLoopbackOrRfc1918(host)) {
            throw IllegalArgumentException(texto(R.string.session_error_stub_url_host, arrayOf(host)))
        }
        val port = if (uri.port == -1) "" else ":${uri.port}"
        val path = uri.path?.takeUnless { it.isEmpty() || it == "/" }.orEmpty()
        val hostLiteral = if (host.contains(':')) "[$host]" else host
        return "$scheme://$hostLiteral$port$path"
    }

    /** Host ya normalizado o no: loopback (`localhost`, `127.0.0.0/8`, `::1`) o IPv4 RFC1918. */
    fun isLoopbackOrRfc1918(host: String): Boolean {
        val normalized = host.trim().lowercase().removePrefix("[").removeSuffix("]")
        if (normalized.isEmpty()) return false
        return isLoopback(normalized) || isRfc1918(normalized)
    }

    private fun isLoopback(host: String): Boolean {
        if (host == "localhost" || host == "::1" || host == "0:0:0:0:0:0:0:1") return true
        val v4 = ipv4(host) ?: return false
        return v4[0] == 127
    }

    private fun isRfc1918(host: String): Boolean {
        val v4 = ipv4(host) ?: return false
        val a = v4[0]
        val b = v4[1]
        return a == 10 ||
            (a == 192 && b == 168) ||
            (a == 172 && b in 16..31)
    }

    private fun ipv4(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val nums = IntArray(4)
        for (i in 0 until 4) {
            val n = parts[i].toIntOrNull() ?: return null
            if (n !in 0..255) return null
            if (parts[i] != n.toString()) return null
            nums[i] = n
        }
        return nums
    }
}
