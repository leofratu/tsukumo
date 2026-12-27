package app.tsukumo.live.core

import android.content.Context
import java.security.GeneralSecurityException
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock

class TokenCipherTest {
    @Test
    fun `the keystore policy does not ask the user to authenticate`() {
        assertFalse(KeystorePolicy.USER_AUTHENTICATION_REQUIRED)
        assertFalse(KeystorePolicy.UNLOCKED_DEVICE_REQUIRED)
        assertEquals("core_device_token", KeystorePolicy.ALIAS)
    }

    @Test
    fun `aes-gcm matches the shared layout and hides the token text`() {
        val key = SecretKeySpec(ByteArray(32) { 0x11 }, "AES")
        val cipher = AesGcmTokenCipher(key)
        val iv = ByteArray(12) { 0x22 }
        val payload = cipher.encrypt("abcd".toByteArray(Charsets.UTF_8), iv)
        assertEquals(VECTOR, Base64.getEncoder().encodeToString(payload))
        assertEquals("abcd", String(cipher.decrypt(Base64.getDecoder().decode(VECTOR)), Charsets.UTF_8))

        val token = "cd".repeat(32).toByteArray(Charsets.UTF_8)
        val sealed = cipher.encrypt(token)
        assertFalse(String(sealed, Charsets.ISO_8859_1).contains("cd".repeat(32)))
        assertEquals("cd".repeat(32), String(cipher.decrypt(sealed), Charsets.UTF_8))
        val other = AesGcmTokenCipher(SecretKeySpec(ByteArray(32) { 0x33 }, "AES"))
        assertThrows(AEADBadTagException::class.java) { other.decrypt(sealed) }
    }

    @Test
    fun `token cipher rejects a short payload`() {
        val cipher = AesGcmTokenCipher(SecretKeySpec(ByteArray(32) { 1 }, "AES"))
        assertThrows(GeneralSecurityException::class.java) { cipher.decrypt(ByteArray(0)) }
        assertThrows(GeneralSecurityException::class.java) { cipher.decrypt(ByteArray(27)) }
        assertThrows(IllegalArgumentException::class.java) {
            cipher.encrypt("x".toByteArray(), ByteArray(11))
        }
        val encrypted = cipher.encrypt("hello".toByteArray())
        assertEquals("hello", String(cipher.decrypt(encrypted), Charsets.UTF_8))
    }

    @Test
    fun `aes gcm rejects malformed iv and short payloads`() {
        val cipher = AesGcmTokenCipher(SecretKeySpec(ByteArray(32) { 1 }, "AES"))
        assertThrows(IllegalArgumentException::class.java) {
            cipher.encrypt(byteArrayOf(1), ByteArray(11))
        }
        assertThrows(GeneralSecurityException::class.java) {
            cipher.decrypt(ByteArray(27))
        }
    }

    @Test
    fun `token cipher refuses a credential protected context`() {
        val context = mock(Context::class.java)
        `when`(context.isDeviceProtectedStorage).thenReturn(false)
        val error = assertThrows(IllegalStateException::class.java) {
            AndroidTokenCipher(context)
        }
        assertEquals(true, error.message!!.contains("device-protected"))
    }

    companion object {
        const val VECTOR = "IiIiIiIiIiIiIiIidpVkLTGIQRL6tIkjUDQr+V07Yuc="
    }
}
