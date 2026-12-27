package app.tsukumo.live.core

import android.security.keystore.KeyPermanentlyInvalidatedException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URL
import java.security.GeneralSecurityException
import java.security.InvalidKeyException

/**
 * Un fallo pasajero al cifrar no puede mandar al dueño a desenrolar. Se
 * reintenta el cifrado con espera creciente; KEY_UNUSABLE queda solo para una
 * clave permanentemente invalidada, y un fallo pasajero que persiste pide
 * volver a intentar (STORAGE).
 */
class EnrollmentEncryptRetryTest {
    private val base = URL("https://127.0.0.1:8443")
    private val pin = "sha256/" + "A".repeat(43) + "="
    private val token = "ab".repeat(32)
    private val oldToken = "cd".repeat(32)

    @Test
    fun `a transient encrypt failure is retried and the enrollment is saved`() {
        val cipher = FailFirstEncrypt()
        val store = store(cipher)

        store.save(base, pin, token)

        assertEquals(2, cipher.attempts)
        assertEquals(token, store.load()!!.token)
    }

    @Test
    fun `a single invalid key exception is retried instead of saying the key is unusable`() {
        val cipher = InvalidKeyOnce()
        val store = store(cipher)

        store.save(base, pin, token)

        assertEquals(2, cipher.attempts)
        assertEquals(token, store.load()!!.token)
    }

    @Test
    fun `a failure that persists across attempts is not called an unusable key`() {
        val store = store(FailingEncrypt { GeneralSecurityException("keystore busy") })

        assertThrows(TokenEncryptFailed::class.java) { store.save(base, pin, token) }

        assertNull(store.peek())
    }

    @Test
    fun `the retries wait and the wait grows between attempts`() {
        val waits = mutableListOf<Long>()
        val store = store(FailingEncrypt { GeneralSecurityException("keystore busy") }, waits::add)

        assertThrows(TokenEncryptFailed::class.java) { store.save(base, pin, token) }

        assertEquals(2, waits.size)
        assertTrue("first wait ${waits[0]}", waits[0] > 0)
        assertTrue("waits $waits", waits[1] > waits[0])
    }

    @Test
    fun `a previous enrollment survives a failed save`() {
        val store = store(FailAfterFirstEncrypt())
        store.save(base, pin, oldToken)

        assertThrows(TokenEncryptFailed::class.java) { store.save(base, pin, token) }

        assertEquals(oldToken, store.load()!!.token)
        assertEquals(CoreEnrollmentState.ENROLLED, store.snapshot().state)
    }

    @Test
    fun `a permanently invalidated key still says the key cannot encrypt`() {
        val store = store(FailingEncrypt { KeyPermanentlyInvalidatedException() })

        assertThrows(TokenKeyUnusable::class.java) { store.save(base, pin, token) }
    }

    @Test
    fun `the coordinator turns a persistent transient failure into storage`() {
        val store = store(FailingEncrypt { GeneralSecurityException("keystore busy") })
        val coordinator = CoreCoordinator(
            store = store,
            erase = { store.delete() },
            openClient = { _, _ -> throw IllegalStateException("no stream") },
            checkHealth = { _, _ -> },
            probeEvents = { _, _, _ -> 200 },
            onPhase = {},
        )

        val result = coordinator.enroll(base.toString(), pin, token)

        assertEquals(
            EnrollProblem.STORAGE,
            (result as EnrollResult.Rejected).problem,
        )
    }

    private fun store(cipher: TokenCipher, pause: (Long) -> Unit = {}): EnrollmentStore {
        val directory = java.nio.file.Files.createTempDirectory("core-encrypt-retry").toFile()
        return EnrollmentStore(directory, cipher, pause)
    }

    private class FailFirstEncrypt : TokenCipher {
        var attempts = 0
        private val delegate = AesGcmTokenCipher(
            javax.crypto.spec.SecretKeySpec(ByteArray(32) { 5 }, "AES"),
        )

        override fun encrypt(plaintext: ByteArray): ByteArray {
            attempts += 1
            if (attempts == 1) throw GeneralSecurityException("keystore busy")
            return delegate.encrypt(plaintext)
        }

        override fun decrypt(payload: ByteArray): ByteArray = delegate.decrypt(payload)
    }

    private class InvalidKeyOnce : TokenCipher {
        var attempts = 0
        private val delegate = AesGcmTokenCipher(
            javax.crypto.spec.SecretKeySpec(ByteArray(32) { 5 }, "AES"),
        )

        override fun encrypt(plaintext: ByteArray): ByteArray {
            attempts += 1
            if (attempts == 1) throw InvalidKeyException("keystore busy")
            return delegate.encrypt(plaintext)
        }

        override fun decrypt(payload: ByteArray): ByteArray = delegate.decrypt(payload)
    }

    private class FailAfterFirstEncrypt : TokenCipher {
        private var encrypts = 0
        private val delegate = AesGcmTokenCipher(
            javax.crypto.spec.SecretKeySpec(ByteArray(32) { 5 }, "AES"),
        )

        override fun encrypt(plaintext: ByteArray): ByteArray {
            encrypts += 1
            if (encrypts > 1) throw GeneralSecurityException("keystore busy")
            return delegate.encrypt(plaintext)
        }

        override fun decrypt(payload: ByteArray): ByteArray = delegate.decrypt(payload)
    }

    private class FailingEncrypt(private val failure: () -> Exception) : TokenCipher {
        override fun encrypt(plaintext: ByteArray): ByteArray = throw failure()
        override fun decrypt(payload: ByteArray): ByteArray = throw failure()
    }
}
