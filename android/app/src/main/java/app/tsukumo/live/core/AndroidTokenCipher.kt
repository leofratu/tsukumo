package app.tsukumo.live.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * AES key in the Android Keystore. The keystore does not store the token.
 * [context] must be device-protected so the same key is the one Direct Boot
 * can use once the components are marked (task 1.8).
 */
class AndroidTokenCipher(
    context: Context,
    private val alias: String = KeystorePolicy.ALIAS,
) : TokenCipher {
    init {
        check(context.isDeviceProtectedStorage) {
            "token key is opened from device-protected storage"
        }
    }

    override fun encrypt(plaintext: ByteArray): ByteArray =
        AesGcmTokenCipher(createKeyIfMissing()).encrypt(plaintext)

    /**
     * Descifrar nunca crea la clave: una clave nueva no abre lo que se cifró
     * con la vieja y convertiría un fallo del Keystore en un registro corrupto.
     */
    override fun decrypt(payload: ByteArray): ByteArray =
        AesGcmTokenCipher(existingKey()).decrypt(payload)

    fun deleteKey() {
        synchronized(LOCK) {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (keyStore.containsAlias(alias)) {
                keyStore.deleteEntry(alias)
            }
        }
    }

    private fun existingKey(): SecretKey = synchronized(LOCK) {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        keyStore.getKey(alias, null) as? SecretKey
            ?: throw java.security.UnrecoverableKeyException("token key missing")
    }

    private fun createKeyIfMissing(): SecretKey = synchronized(LOCK) {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(alias, null) as? SecretKey
        if (existing != null) return existing
        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE,
        )
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .setUserAuthenticationRequired(KeystorePolicy.USER_AUTHENTICATION_REQUIRED)
            .setUnlockedDeviceRequired(KeystorePolicy.UNLOCKED_DEVICE_REQUIRED)
            .build()
        generator.init(spec)
        generator.generateKey()
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        val LOCK = Any()
    }
}
