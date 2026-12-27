package app.tsukumo.live.core

import java.security.MessageDigest
import java.security.PublicKey
import java.security.cert.CertificateException
import java.util.Base64

/**
 * Public-key pin of Core's leaf certificate.
 * `sha256/` plus standard Base64 of SHA-256(SubjectPublicKeyInfo DER).
 * The system CA store is not consulted.
 */
object CertificatePin {
    private val PATTERN = Regex("^sha256/[A-Za-z0-9+/]{43}=$")

    fun normalize(raw: String): String? {
        val text = raw.trim()
        if (!PATTERN.matches(text)) return null
        return text
    }

    fun ofPublicKey(key: PublicKey): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.encoded)
        return "sha256/" + Base64.getEncoder().encodeToString(digest)
    }

    fun matches(expected: String, actual: String): Boolean {
        val left = normalize(expected) ?: return false
        val right = normalize(actual) ?: return false
        return MessageDigest.isEqual(
            left.toByteArray(Charsets.US_ASCII),
            right.toByteArray(Charsets.US_ASCII),
        )
    }
}

object PinFailure {
    const val MESSAGE = "pin mismatch"

    fun isPinMismatch(error: Throwable): Boolean {
        var current: Throwable? = error
        while (current != null) {
            if (current is CertificateException && current.message == MESSAGE) return true
            current = current.cause
        }
        return false
    }
}
