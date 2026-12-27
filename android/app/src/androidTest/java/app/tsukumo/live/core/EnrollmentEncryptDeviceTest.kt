package app.tsukumo.live.core

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.URL
import java.security.GeneralSecurityException

/**
 * El reintento del cifrado contra el Keystore real: un fallo pasajero del
 * dispositivo no puede mandar a desenrolar. Compila e instala con
 * `assembleDebugAndroidTest`; se corre en la tablet cuando adb esté libre.
 */
@RunWith(AndroidJUnit4::class)
class EnrollmentEncryptDeviceTest {
    @Test
    fun aTransientKeystoreFailureOnEncryptIsRetriedAndSaves() {
        val context = InstrumentationRegistry.getInstrumentation()
            .targetContext
            .createDeviceProtectedStorageContext()
        val real = AndroidTokenCipher(context, ALIAS)
        val cipher = FlakyOnce(real)
        val directory = File(context.filesDir, "enroll-encrypt-probe").apply { mkdirs() }
        val store = EnrollmentStore(directory, cipher)
        try {
            store.save(URL("https://127.0.0.1:8443"), PIN, TOKEN)

            assertEquals(2, cipher.attempts)
            assertEquals(TOKEN, store.load()!!.token)
            assertTrue(store.snapshot().state == CoreEnrollmentState.ENROLLED)
        } finally {
            runCatching { store.delete() }
            runCatching { directory.deleteRecursively() }
            runCatching { real.deleteKey() }
        }
    }

    private class FlakyOnce(private val delegate: TokenCipher) : TokenCipher {
        var attempts = 0

        override fun encrypt(plaintext: ByteArray): ByteArray {
            attempts += 1
            if (attempts == 1) throw GeneralSecurityException("keystore busy")
            return delegate.encrypt(plaintext)
        }

        override fun decrypt(payload: ByteArray): ByteArray = delegate.decrypt(payload)
    }

    private companion object {
        const val ALIAS = "core_encrypt_retry_test"
        val PIN = "sha256/" + "A".repeat(43) + "="
        val TOKEN = "ab".repeat(32)
    }
}
