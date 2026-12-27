package app.tsukumo.live.core

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyStore

/**
 * Round-trips the token with the real Android Keystore, on a test alias so it
 * never reads, creates or deletes the app's enrollment key.
 */
@RunWith(AndroidJUnit4::class)
class AndroidTokenCipherTest {
    @Test
    fun encryptsAndDecryptsWithTheAndroidKeyStore() {
        val context = InstrumentationRegistry.getInstrumentation()
            .targetContext
            .createDeviceProtectedStorageContext()
        val cipher = AndroidTokenCipher(context, ALIAS)
        try {
            val token = "ab".repeat(32).toByteArray(Charsets.UTF_8)
            val first = cipher.encrypt(token)
            val second = cipher.encrypt(token)
            assertEquals(
                AesGcmTokenCipher.IV_BYTES + token.size + AesGcmTokenCipher.TAG_BYTES,
                first.size,
            )
            assertEquals(token.toList(), cipher.decrypt(first).toList())
            assertEquals(token.toList(), cipher.decrypt(second).toList())
            assertFalse(
                first.copyOfRange(0, AesGcmTokenCipher.IV_BYTES)
                    .contentEquals(second.copyOfRange(0, AesGcmTokenCipher.IV_BYTES)),
            )
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val key = keyStore.getKey(ALIAS, null)
            assertEquals("AES", key.algorithm)
        } finally {
            runCatching { cipher.deleteKey() }
        }
    }

    @Test
    fun decryptingWithoutAKeyFailsAndDoesNotCreateOne() {
        val context = InstrumentationRegistry.getInstrumentation()
            .targetContext
            .createDeviceProtectedStorageContext()
        val cipher = AndroidTokenCipher(context, ALIAS)
        cipher.deleteKey()
        try {
            cipher.decrypt(ByteArray(AesGcmTokenCipher.IV_BYTES + AesGcmTokenCipher.TAG_BYTES))
            throw AssertionError("descifrar sin clave no puede devolver texto")
        } catch (_: java.security.GeneralSecurityException) {
            // Esperado: faltaba la clave.
        }
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        assertFalse("descifrar no debe crear una clave nueva", keyStore.containsAlias(ALIAS))
    }

    private companion object {
        const val ALIAS = "core_device_token_test"
    }
}
