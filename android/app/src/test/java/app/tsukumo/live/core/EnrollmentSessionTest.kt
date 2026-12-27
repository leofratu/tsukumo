package app.tsukumo.live.core

import java.io.File
import java.io.IOException
import java.net.URL
import java.nio.file.Files
import java.security.cert.CertificateException
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class EnrollmentSessionTest {
    @Test
    fun `enrollment does not save the token unless health and the stream both accept it`() {
        val directory = java.nio.file.Files.createTempDirectory("core-session").toFile()
        val store = EnrollmentStore(
            directory,
            AesGcmTokenCipher(SecretKeySpec(ByteArray(32) { 9 }, "AES")),
        )
        val pin = CertificatePin.ofPublicKey(keyPair().public)
        val token = "11".repeat(32)
        var healthCalls = 0
        var probeStatus = 200
        val session = EnrollmentSession(
            checkHealth = { _, gotPin ->
                healthCalls += 1
                if (gotPin != pin) throw CertificateException(PinFailure.MESSAGE)
            },
            probeEvents = { _, _, _ -> probeStatus },
            store = store,
        )
        assertEquals(EnrollProblem.URL, (session.enroll("http://127.0.0.1", pin, token) as EnrollResult.Rejected).problem)
        assertEquals(0, healthCalls)
        assertNull(store.peek())

        assertEquals(
            EnrollProblem.PIN_MISMATCH,
            (session.enroll("https://127.0.0.1:8443", "sha256/" + "A".repeat(43) + "=", token) as EnrollResult.Rejected).problem,
        )
        assertNull(store.peek())

        probeStatus = 401
        assertEquals(
            EnrollProblem.TOKEN_REJECTED,
            (session.enroll("https://127.0.0.1:8443", pin, token) as EnrollResult.Rejected).problem,
        )
        assertNull(store.peek())

        probeStatus = 200
        val saved = session.enroll("https://127.0.0.1:8443", pin, token) as EnrollResult.Saved
        assertEquals(pin, saved.pin)
        assertEquals(token, store.load()?.token)
        assertFalse(directory.resolve(EnrollmentStore.FILE_NAME).readText().contains(token))
    }

    @Test
    fun `enrollment session rejects malformed inputs before any probe`() {
        val dir = tempDir()
        val store = store(dir)
        var calls = 0
        val session = EnrollmentSession(
            checkHealth = { _, _ -> calls++ },
            probeEvents = { _, _, _ -> calls++; 200 },
            store = store,
        )
        assertEquals(EnrollResult.Rejected(EnrollProblem.URL), session.enroll("http://x", pin, token))
        assertEquals(EnrollResult.Rejected(EnrollProblem.PIN), session.enroll(url.toString(), "bad", token))
        assertEquals(EnrollResult.Rejected(EnrollProblem.TOKEN), session.enroll(url.toString(), pin, "bad"))
        assertEquals(0, calls)
    }

    @Test
    fun `enrollment session classifies probe failures and non-success codes`() {
        val store = store()
        fun session(
            health: (URL, String) -> Unit = { _, _ -> },
            probe: (URL, String, String) -> Int = { _, _, _ -> 200 },
            commit: (URL, String, String) -> Boolean = { _, _, _ -> true },
        ) = EnrollmentSession(health, probe, store, commit)

        assertEquals(
            EnrollResult.Rejected(EnrollProblem.UNREACHABLE),
            session(health = { _, _ -> throw java.io.IOException("down") }).enroll(url.toString(), pin, token),
        )
        assertEquals(
            EnrollResult.Rejected(EnrollProblem.PIN_MISMATCH),
            session(health = { _, _ -> throw java.security.cert.CertificateException(PinFailure.MESSAGE) })
                .enroll(url.toString(), pin, token),
        )
        assertEquals(
            EnrollResult.Rejected(EnrollProblem.UNREACHABLE),
            session(probe = { _, _, _ -> throw java.io.IOException("down") }).enroll(url.toString(), pin, token),
        )
        assertEquals(
            EnrollResult.Rejected(EnrollProblem.TOKEN_REJECTED),
            session(probe = { _, _, _ -> 401 }).enroll(url.toString(), pin, token),
        )
        assertEquals(
            EnrollResult.Rejected(EnrollProblem.UNREACHABLE),
            session(probe = { _, _, _ -> 503 }).enroll(url.toString(), pin, token),
        )
        assertEquals(
            EnrollResult.Rejected(EnrollProblem.UNREACHABLE),
            session(commit = { _, _, _ -> false }).enroll(url.toString(), pin, token),
        )
        assertEquals(
            EnrollResult.Saved(url, pin),
            session().enroll(url.toString(), pin, token),
        )
    }

    private val url = URL("https://127.0.0.1:8443")

    private fun store(dir: File = tempDir(), crypto: TokenCipher = cipher) = EnrollmentStore(dir, crypto)
}
