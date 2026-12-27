package app.tsukumo.live.core

import java.net.URI
import java.net.URL

/** HTTPS origin of Core. No user, path, query or fragment. Cleartext is rejected. */
object CoreUrl {
    fun parse(raw: String): URL? {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it <= ' ' || it == '\u007f' }) return null
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return null
        }
        if (uri.scheme?.equals("https", ignoreCase = true) != true) return null
        if (uri.userInfo != null) return null
        val host = uri.host
        if (host.isNullOrEmpty()) return null
        if (host.any { it <= ' ' || it == '\u007f' }) return null
        if (!uri.path.isNullOrEmpty()) return null
        if (uri.query != null || uri.fragment != null) return null
        if (uri.port != -1 && uri.port !in 1..65535) return null
        return try {
            uri.toURL()
        } catch (_: Exception) {
            null
        }
    }

    fun format(url: URL): String = "https://${url.authority}"

    fun endpoint(base: URL, path: String): URL = URL(format(base) + path)
}

/**
 * Device token as shown once by Core: 32 random bytes, lowercase hex.
 * The wire value is this text. Core stores SHA-256 of the raw 32 bytes.
 */
object DeviceToken {
    fun normalize(raw: String): String? {
        val text = raw.trim().lowercase()
        if (text.length != 64) return null
        if (!text.all { it in '0'..'9' || it in 'a'..'f' }) return null
        return text
    }
}
