package app.tsukumo.live.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.URL
import java.nio.file.Files
import java.security.GeneralSecurityException
import javax.crypto.spec.SecretKeySpec

class EnrollmentSnapshotTest {
    private val cipher = AesGcmTokenCipher(SecretKeySpec(ByteArray(32) { 7 }, "AES"))
    private val pin = "sha256/" + "A".repeat(43) + "="
    private val token = "ab".repeat(32)

    /**
     * Reproduce la regresión: el estado se leía con un descifrado y el registro
     * con otro. Si el Keystore falla la segunda vez (o el registro se revoca
     * entre ambas), quedaba ENROLLED sin registro.
     */
    @Test
    fun `state and enrollment come from a single read and decrypt`() {
        val flaky = FailsAfterFirstDecrypt(cipher)
        val store = EnrollmentStore(tempDir(), flaky)
        store.save(URL("https://127.0.0.1:8443"), pin, token)

        val snapshot = store.snapshot()

        assertEquals(CoreEnrollmentState.ENROLLED, snapshot.state)
        val loaded = snapshot.enrollment
        assertNotNull("ENROLLED sin registro", loaded)
        assertEquals(token, loaded?.token)
        assertEquals("el registro se descifró dos veces por detección", 1, flaky.decrypts)
    }

    @Test
    fun `an enrolled snapshot cannot exist without its enrollment`() {
        assertThrows(IllegalArgumentException::class.java) {
            EnrollmentSnapshot(CoreEnrollmentState.ENROLLED, null)
        }
    }

    @Test
    fun `the other states never carry an enrollment`() {
        assertNull(EnrollmentSnapshot.from(null).enrollment)
        assertEquals(CoreEnrollmentState.MISSING, EnrollmentSnapshot.from(null).state)

        val revoked = store()
        revoked.save(URL("https://127.0.0.1:8443"), pin, token)
        revoked.markRevoked()
        val snapshot = revoked.snapshot()
        assertEquals(CoreEnrollmentState.REVOKED, snapshot.state)
        assertNull(snapshot.enrollment)

        assertEquals(CoreEnrollmentState.UNREADABLE, EnrollmentSnapshot.unreadable().state)
        assertNull(EnrollmentSnapshot.unreadable().enrollment)

        val emptyToken = StoredEnrollment(
            baseUrl = URL("https://127.0.0.1:8443"),
            pin = pin,
            token = "",
            revoked = false,
        )
        assertEquals(CoreEnrollmentState.REVOKED, EnrollmentSnapshot.from(emptyToken).state)
        assertNull(EnrollmentSnapshot.from(emptyToken).enrollment)
        assertThrows(IllegalArgumentException::class.java) {
            EnrollmentSnapshot(CoreEnrollmentState.MISSING, emptyToken.copy(token = token))
        }
    }

    private fun tempDir() = Files.createTempDirectory("core-snapshot").toFile()

    private fun store() = EnrollmentStore(tempDir(), cipher)

    private class FailsAfterFirstDecrypt(
        private val delegate: TokenCipher,
    ) : TokenCipher {
        var decrypts = 0

        override fun encrypt(plaintext: ByteArray): ByteArray = delegate.encrypt(plaintext)

        override fun decrypt(payload: ByteArray): ByteArray {
            decrypts += 1
            if (decrypts > 1) {
                throw GeneralSecurityException("keystore unavailable on second read")
            }
            return delegate.decrypt(payload)
        }
    }
}
