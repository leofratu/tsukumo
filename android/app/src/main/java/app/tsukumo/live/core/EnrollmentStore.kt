package app.tsukumo.live.core

import java.io.File
import java.io.IOException
import java.net.URL
import java.security.GeneralSecurityException
import java.util.Base64
import android.security.keystore.KeyPermanentlyInvalidatedException

data class StoredEnrollment(
    val baseUrl: URL,
    val pin: String,
    val token: String,
    val revoked: Boolean,
) {
    override fun toString(): String =
        "StoredEnrollment(baseUrl=$baseUrl, pin=$pin, token=***, revoked=$revoked)"
}

data class EnrollmentPeek(
    val baseUrl: String,
    val pin: String,
    val revoked: Boolean,
)

class CorruptEnrollment : Exception()

/**
 * La clave del Keystore existe pero no puede cifrar (invalidada, sin uso, o
 * rota). No se borra sola: el dueño tiene que desenrolar antes de registrar de
 * nuevo.
 */
class TokenKeyUnusable(cause: Throwable? = null) : Exception(cause)

/**
 * El cifrado falló por algo que no es una clave permanentemente invalidada y
 * siguió fallando al reintentar. El registro anterior queda intacto: el dueño
 * solo tiene que volver a intentarlo; no hace falta desenrolar.
 */
class TokenEncryptFailed(cause: Throwable? = null) : Exception(cause)

/**
 * `core-enrollment.v1` in the directory the caller passes.
 * Production passes the files dir of a device-protected context, never
 * credential-encrypted storage. The token line is ciphertext, not the hex.
 */
open class EnrollmentStore(
    private val directory: File,
    private val cipher: TokenCipher,
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
) {
    @Synchronized
    open fun load(): StoredEnrollment? {
        val values = read() ?: return null
        val revoked = parsedRevoked(values)
        return StoredEnrollment(
            baseUrl = parsedUrl(values),
            pin = parsedPin(values),
            token = if (revoked) "" else decryptToken(values),
            revoked = revoked,
        )
    }

    /**
     * Estado y registro concordantes de una sola lectura (y un solo descifrado).
     * Así no puede salir [CoreEnrollmentState.ENROLLED] sin registro: una
     * segunda lectura podía ver el registro revocado o fallar en el Keystore.
     * Never throws.
     */
    @Synchronized
    fun snapshot(): EnrollmentSnapshot = try {
        EnrollmentSnapshot.from(load())
    } catch (_: Exception) {
        EnrollmentSnapshot.unreadable()
    }

    /** Usable state without decrypting more than needed. Never throws. */
    @Synchronized
    fun state(): CoreEnrollmentState = snapshot().state

    @Synchronized
    fun peek(): EnrollmentPeek? {
        val values = read() ?: return null
        return EnrollmentPeek(
            baseUrl = CoreUrl.format(parsedUrl(values)),
            pin = parsedPin(values),
            revoked = parsedRevoked(values),
        )
    }

    @Synchronized
    fun save(url: URL, pin: String, token: String) {
        val canonicalPin = CertificatePin.normalize(pin) ?: throw IllegalArgumentException("pin")
        val canonicalToken = DeviceToken.normalize(token) ?: throw IllegalArgumentException("token")
        val payload = encryptOrFail(canonicalToken.toByteArray(Charsets.UTF_8))
        write(
            mapOf(
                "url" to CoreUrl.format(url),
                "pin" to canonicalPin,
                "token" to Base64.getEncoder().encodeToString(payload),
                "revoked" to "0",
            ),
        )
    }

    /**
     * Un fallo pasajero del Keystore al cifrar no manda a desenrolar: se
     * reintenta con espera creciente (el registro corre fuera del hilo
     * principal). Solo [KeyPermanentlyInvalidatedException] es
     * [TokenKeyUnusable]. Si los reintentos se agotan por otro fallo, se
     * reporta [TokenEncryptFailed] y el dueño solo vuelve a intentarlo. El
     * archivo anterior no se toca hasta que el cifrado sale bien.
     */
    private fun encryptOrFail(plaintext: ByteArray): ByteArray {
        var last: Exception? = null
        for (attempt in 0 until ENCRYPT_ATTEMPTS) {
            try {
                return cipher.encrypt(plaintext)
            } catch (error: KeyPermanentlyInvalidatedException) {
                throw TokenKeyUnusable(error)
            } catch (error: Exception) {
                last = error
                if (attempt < ENCRYPT_ATTEMPTS - 1) {
                    pause(RETRY_BASE_DELAY_MS shl attempt)
                }
            }
        }
        throw TokenEncryptFailed(last)
    }

    /** Drops the ciphertext. A later enroll replaces the file. */
    @Synchronized
    open fun markRevoked() {
        val values = read() ?: return
        write(values + ("token" to "") + ("revoked" to "1"))
    }

    /**
     * Identidad del token guardado sin descifrarlo. Sirve para no revocar un
     * registro nuevo cuando el Keystore falla justo al leer: el cifrado de un
     * registro nuevo cambia aunque el token sea el mismo.
     */
    @Synchronized
    open fun tokenFingerprint(): String? {
        val values = read() ?: return null
        return values.getValue("token").takeUnless { it.isEmpty() }
    }

    @Synchronized
    fun delete() {
        remove(File(directory, FILE_NAME))
        remove(File(directory, "$FILE_NAME.tmp"))
    }

    private fun remove(file: File) {
        if (file.exists() && !file.delete()) throw IOException("delete")
    }

    private fun read(): Map<String, String>? {
        val file = File(directory, FILE_NAME)
        if (!file.isFile) return null
        val values = linkedMapOf<String, String>()
        for (line in file.readText(Charsets.UTF_8).split('\n')) {
            val trimmed = line.trim('\r')
            if (trimmed.isEmpty()) continue
            val eq = trimmed.indexOf('=')
            if (eq <= 0) throw CorruptEnrollment()
            val key = trimmed.substring(0, eq)
            if (key in values || key !in KEYS) throw CorruptEnrollment()
            values[key] = trimmed.substring(eq + 1)
        }
        if (values.keys != KEYS) throw CorruptEnrollment()
        return values
    }

    private fun parsedUrl(values: Map<String, String>): URL =
        CoreUrl.parse(values.getValue("url")) ?: throw CorruptEnrollment()

    private fun parsedPin(values: Map<String, String>): String =
        CertificatePin.normalize(values.getValue("pin")) ?: throw CorruptEnrollment()

    private fun parsedRevoked(values: Map<String, String>): Boolean = when (values.getValue("revoked")) {
        "0" -> false
        "1" -> true
        else -> throw CorruptEnrollment()
    }

    private fun decryptToken(values: Map<String, String>): String {
        val payload = try {
            Base64.getDecoder().decode(values.getValue("token"))
        } catch (_: IllegalArgumentException) {
            throw CorruptEnrollment()
        }
        val text = try {
            String(cipher.decrypt(payload), Charsets.UTF_8)
        } catch (_: GeneralSecurityException) {
            throw CorruptEnrollment()
        }
        val canonical = DeviceToken.normalize(text) ?: throw CorruptEnrollment()
        if (canonical != text) throw CorruptEnrollment()
        return text
    }

    private fun write(values: Map<String, String>) {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("directory")
        val body = buildString {
            for (key in KEYS) {
                append(key).append('=').append(values.getValue(key)).append('\n')
            }
        }
        val target = File(directory, FILE_NAME)
        val tmp = File(directory, "$FILE_NAME.tmp")
        tmp.writeText(body, Charsets.UTF_8)
        restrict(tmp)
        if (!tmp.renameTo(target)) {
            tmp.delete()
            throw IOException("rename")
        }
        restrict(target)
    }

    private fun restrict(file: File) {
        file.setReadable(false, false)
        file.setWritable(false, false)
        file.setExecutable(false, false)
        file.setReadable(true, true)
        file.setWritable(true, true)
    }

    companion object {
        const val FILE_NAME = "core-enrollment.v1"
        private const val ENCRYPT_ATTEMPTS = 3
        private const val RETRY_BASE_DELAY_MS = 150L
        private val KEYS = setOf("url", "pin", "token", "revoked")
    }
}
