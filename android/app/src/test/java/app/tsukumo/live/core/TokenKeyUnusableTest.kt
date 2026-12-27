package app.tsukumo.live.core

import android.security.keystore.KeyPermanentlyInvalidatedException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URL

/**
 * Una clave del Keystore que existe pero no cifra no es un fallo de red: el
 * dueño tiene que desenrolar antes de registrar de nuevo, y la clave no se
 * borra por su cuenta.
 */
class TokenKeyUnusableTest {
    private val base = URL("https://127.0.0.1:8443")
    private val pin = "sha256/" + "A".repeat(43) + "="
    private val token = "ab".repeat(32)

    @Test
    fun `saving a token with an unusable key says the key cannot encrypt`() {
        val store = storeWithBrokenKey()
        assertThrows(TokenKeyUnusable::class.java) { store.save(base, pin, token) }
        assertNull(store.peek())
    }

    @Test
    fun `enrolling with an unusable key asks to unenroll instead of blaming the network`() {
        val store = storeWithBrokenKey()
        val coordinator = CoreCoordinator(
            store = store,
            erase = { store.delete() },
            openClient = { _, _ -> throw IllegalStateException("no stream") },
            checkHealth = { _, _ -> },
            probeEvents = { _, _, _ -> 200 },
            onPhase = {},
        )
        val result = coordinator.enroll(base.toString(), pin, token)
        assertTrue(result is EnrollResult.Rejected)
        assertEquals(EnrollProblem.KEY_UNUSABLE, (result as EnrollResult.Rejected).problem)
    }

    private fun storeWithBrokenKey(): EnrollmentStore {
        val directory = java.nio.file.Files.createTempDirectory("core-key-unusable").toFile()
        return EnrollmentStore(directory, BrokenCipher())
    }

    private class BrokenCipher : TokenCipher {
        override fun encrypt(plaintext: ByteArray): ByteArray =
            throw KeyPermanentlyInvalidatedException()

        override fun decrypt(payload: ByteArray): ByteArray =
            throw KeyPermanentlyInvalidatedException()
    }
}
