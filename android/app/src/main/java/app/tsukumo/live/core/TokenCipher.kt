package app.tsukumo.live.core

import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts the token text. The Keystore holds only the AES key.
 * Layout: 12-byte IV, then AES-GCM ciphertext with the 16-byte tag appended.
 * The cipher chooses the IV. Android Keystore rejects a caller-supplied one.
 * Plaintext is the UTF-8 hex token.
 */
interface TokenCipher {
    fun encrypt(plaintext: ByteArray): ByteArray

    fun decrypt(payload: ByteArray): ByteArray
}

/**
 * Keystore flags fixed by the owner: the key must be usable before the first
 * unlock after a power cut, so it does not ask for user authentication.
 */
object KeystorePolicy {
    const val ALIAS = "core_device_token"
    const val USER_AUTHENTICATION_REQUIRED = false
    const val UNLOCKED_DEVICE_REQUIRED = false
}

class AesGcmTokenCipher(
    private val key: SecretKey,
) : TokenCipher {
    override fun encrypt(plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val sealed = cipher.doFinal(plaintext)
        val iv = cipher.iv
        if (iv == null || iv.size != IV_BYTES) throw GeneralSecurityException("iv")
        return iv + sealed
    }

    /** Fixed IV for JVM test vectors. Android Keystore keys cannot use it. */
    internal fun encrypt(plaintext: ByteArray, iv: ByteArray): ByteArray {
        require(iv.size == IV_BYTES)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        val sealed = cipher.doFinal(plaintext)
        return iv + sealed
    }

    override fun decrypt(payload: ByteArray): ByteArray {
        if (payload.size < IV_BYTES + TAG_BYTES) {
            throw GeneralSecurityException("short")
        }
        val iv = payload.copyOfRange(0, IV_BYTES)
        val sealed = payload.copyOfRange(IV_BYTES, payload.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(sealed)
    }

    companion object {
        const val IV_BYTES = 12
        const val TAG_BITS = 128
        const val TAG_BYTES = 16
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
