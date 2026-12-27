package app.tsukumo.live.core

import java.io.File
import java.io.IOException
import java.net.URL
import java.nio.file.Files
import java.security.GeneralSecurityException
import java.util.Base64
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.`when`

class EnrollmentStoreTest {
    @Test
    fun `the enrollment file stores ciphertext and a revocation drops the token`() {
        val directory = java.nio.file.Files.createTempDirectory("core-enroll").toFile()
        val cipher = AesGcmTokenCipher(SecretKeySpec(ByteArray(32) { 7 }, "AES"))
        val store = EnrollmentStore(directory, cipher)
        val token = "ef".repeat(32)
        val pin = CertificatePin.ofPublicKey(keyPair().public)
        store.save(URL("https://127.0.0.1:8443"), pin, token.uppercase())
        val text = directory.resolve(EnrollmentStore.FILE_NAME).readText()
        assertFalse(text.contains(token))
        assertTrue(text.contains(pin))
        assertTrue(text.contains("revoked=0"))
        val loaded = store.load()
        assertEquals(token, loaded?.token)
        assertEquals("https://127.0.0.1:8443", loaded?.baseUrl?.let(CoreUrl::format))
        assertFalse(loaded!!.revoked)
        assertFalse(loaded.toString().contains(token))
        assertTrue(loaded.toString().contains("***"))
        store.markRevoked()
        val revoked = store.load()!!
        assertTrue(revoked.revoked)
        assertEquals("", revoked.token)
        val after = directory.resolve(EnrollmentStore.FILE_NAME).readText()
        assertFalse(after.contains(token))
        assertTrue(after.lines().any { it == "token=" })
        assertTrue(store.peek()!!.revoked)
        store.delete()
        assertNull(store.load())
        assertNull(store.peek())
        store.save(URL("https://10.0.0.8:8443"), pin, token)
        assertFalse(store.load()!!.revoked)
        assertEquals("https://10.0.0.8:8443", CoreUrl.format(store.load()!!.baseUrl))
    }

    @Test
    fun `a revoked enrollment is not decrypted`() {
        val directory = java.nio.file.Files.createTempDirectory("core-revoked").toFile()
        val pin = CertificatePin.ofPublicKey(keyPair().public)
        val file = directory.resolve(EnrollmentStore.FILE_NAME)
        file.writeText(
            "url=https://127.0.0.1:8443\npin=$pin\ntoken=YQ==\nrevoked=1\n",
        )
        val store = EnrollmentStore(directory, object : TokenCipher {
            override fun encrypt(plaintext: ByteArray) = plaintext
            override fun decrypt(payload: ByteArray): ByteArray = error("revoked token was decrypted")
        })
        val loaded = store.load()
        assertEquals(true, loaded?.revoked)
        assertEquals("", loaded?.token)
    }

    @Test
    fun `delete throws when the enrollment file is still there`() {
        val directory = java.nio.file.Files.createTempDirectory("core-delete").toFile()
        val file = directory.resolve(EnrollmentStore.FILE_NAME)
        assertTrue(file.mkdir())
        directory.resolve(EnrollmentStore.FILE_NAME + "/child").writeText("x")
        val store = EnrollmentStore(directory, object : TokenCipher {
            override fun encrypt(plaintext: ByteArray) = plaintext
            override fun decrypt(payload: ByteArray) = payload
        })
        val error = assertThrows(IOException::class.java) { store.delete() }
        assertEquals("delete", error.message)
        assertTrue(file.exists())
    }

    @Test
    fun `save rejects a malformed pin or token and markRevoked ignores an absent file`() {
        val dir = tempDir()
        val store = store(dir)
        assertThrows(IllegalArgumentException::class.java) { store.save(url, "bad", token) }
        assertThrows(IllegalArgumentException::class.java) { store.save(url, pin, "bad") }
        store.markRevoked()
        assertFalse(dir.resolve(EnrollmentStore.FILE_NAME).exists())
    }

    @Test
    fun `snapshot turns a corrupt record into unreadable`() {
        val dir = tempDir()
        val store = store(dir)
        write(dir, listOf("url=https://127.0.0.1:8443", "pin=$pin", "token=@@", "revoked=0"))
        assertEquals(CoreEnrollmentState.UNREADABLE, store.snapshot().state)
        val meta = store.peek()
        assertEquals("https://127.0.0.1:8443", meta?.baseUrl)
        assertEquals(pin, meta?.pin)
        assertFalse(meta!!.revoked)
    }

    @Test
    fun `malformed lines duplicate keys unknown keys and missing keys are corrupt`() {
        val cases = listOf(
            listOf("noequals"),
            listOf("=value"),
            listOf("url=https://127.0.0.1:8443", "url=https://127.0.0.1:8444", "pin=$pin", "token=x", "revoked=0"),
            listOf("url=https://127.0.0.1:8443", "pin=$pin", "token=x", "revoked=0", "extra=1"),
            listOf("url=https://127.0.0.1:8443", "pin=$pin", "token=x"),
        )
        for (lines in cases) {
            val dir = tempDir()
            write(dir, lines)
            assertThrows(CorruptEnrollment::class.java) { store(dir).load() }
        }
    }

    @Test
    fun `invalid url pin or revoked flag are corrupt`() {
        val base = listOf("url=https://127.0.0.1:8443", "pin=$pin", "token=x", "revoked=0")
        val badUrl = base.toMutableList().also { it[0] = "url=http://127.0.0.1:8443" }
        val badPin = base.toMutableList().also { it[1] = "pin=bad" }
        val badRevoked = base.toMutableList().also { it[3] = "revoked=yes" }
        for (lines in listOf(badUrl, badPin, badRevoked)) {
            val dir = tempDir()
            write(dir, lines)
            assertThrows(CorruptEnrollment::class.java) { store(dir).load() }
        }
    }

    @Test
    fun `invalid base64 or failing decrypt is corrupt`() {
        val base = listOf("url=https://127.0.0.1:8443", "pin=$pin", "token=bad", "revoked=0")
        val badBase64 = base.toMutableList().also { it[2] = "token=%%%" }
        for (lines in listOf(base, badBase64)) {
            val dir = tempDir()
            write(dir, lines)
            assertThrows(CorruptEnrollment::class.java) { store(dir).load() }
        }

        val dir = tempDir()
        val realPayload = cipher.encrypt(token.toByteArray())
        val broken = object : TokenCipher {
            override fun encrypt(plaintext: ByteArray): ByteArray = realPayload
            override fun decrypt(payload: ByteArray): ByteArray = throw GeneralSecurityException("bad")
        }
        write(
            dir,
            listOf(
                "url=https://127.0.0.1:8443",
                "pin=$pin",
                "token=${Base64.getEncoder().encodeToString(realPayload)}",
                "revoked=0",
            ),
        )
        assertThrows(CorruptEnrollment::class.java) { store(dir, broken).load() }
    }

    @Test
    fun `a decrypted token that is not canonical or not hex is corrupt`() {
        for (plain in listOf("AB".repeat(32), "not-a-token")) {
            val dir = tempDir()
            val payload = cipher.encrypt(plain.toByteArray())
            write(
                dir,
                listOf(
                    "url=https://127.0.0.1:8443",
                    "pin=$pin",
                    "token=${Base64.getEncoder().encodeToString(payload)}",
                    "revoked=0",
                ),
            )
            assertThrows(CorruptEnrollment::class.java) { store(dir).load() }
        }
    }

    @Test
    fun `save creates a missing directory and fails when the target is a file`() {
        val root = tempDir()
        val nested = File(root, "nested/deeper")
        store(nested).save(url, pin, token)
        assertEquals(token, store(nested).load()?.token)

        val file = File(tempDir(), "not-a-dir")
        file.writeText("x")
        assertThrows(java.io.IOException::class.java) { store(file).save(url, pin, token) }
    }

    @Test
    fun `peek reports the revoked flag without decrypting`() {
        val dir = tempDir()
        val store = store(dir)
        store.save(url, pin, token)
        assertEquals(false, store.peek()?.revoked)
        assertEquals(url.toString(), store.peek()?.baseUrl)
        store.markRevoked()
        val peek = store.peek()!!
        assertTrue(peek.revoked)
        assertEquals("", store.load()!!.token)
        assertTrue(store.load()!!.revoked)
    }

    @Test
    fun `token fingerprint is null for a missing or revoked token`() {
        val dir = Files.createTempDirectory("fingerprint-edge").toFile()
        val cipher = AesGcmTokenCipher(SecretKeySpec(ByteArray(32) { 1 }, "AES"))
        val store = EnrollmentStore(dir, cipher)
        assertNull(store.tokenFingerprint())
        store.save(
            URL("https://127.0.0.1:8443"),
            "sha256/" + "A".repeat(43) + "=",
            "ab".repeat(32),
        )
        assertEquals(true, store.tokenFingerprint() != null)
        store.markRevoked()
        assertNull(store.tokenFingerprint())
    }

    @Test
    fun `a failed rename throws without rewriting the record in place`() {
        val dir = tempDir()
        // Un directorio en el lugar del registro: el renombrado falla.
        val target = dir.resolve(EnrollmentStore.FILE_NAME)
        assertTrue(target.mkdir())
        target.resolve("child").writeText("x")
        val error = assertThrows(IOException::class.java) { store(dir).save(url, pin, token) }
        assertEquals("rename", error.message)
        assertFalse(dir.resolve(EnrollmentStore.FILE_NAME + ".tmp").exists())
    }

    companion object {
        const val VECTOR = "IiIiIiIiIiIiIiIidpVkLTGIQRL6tIkjUDQr+V07Yuc="
    }

    private val url = URL("https://127.0.0.1:8443")

    private fun store(dir: File = tempDir(), crypto: TokenCipher = cipher) = EnrollmentStore(dir, crypto)

    private fun write(dir: File, lines: List<String>) {
        dir.resolve(EnrollmentStore.FILE_NAME).writeText(lines.joinToString("\n"))
    }
}
