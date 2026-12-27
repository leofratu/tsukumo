package app.tsukumo.live.core

import java.security.cert.CertificateException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CertificatePinTest {
    @Test
    fun `a public key pins to sha256 of its SPKI and a different key does not match`() {
        val first = keyPair()
        val second = keyPair()
        val pin = CertificatePin.ofPublicKey(first.public)
        assertEquals(pin, CertificatePin.normalize("  $pin  "))
        assertTrue(CertificatePin.matches(pin, CertificatePin.ofPublicKey(first.public)))
        assertFalse(CertificatePin.matches(pin, CertificatePin.ofPublicKey(second.public)))
        assertNull(CertificatePin.normalize("sha256/not-a-pin"))
        assertNull(CertificatePin.normalize("sha1/" + pin.removePrefix("sha256/")))
    }

    @Test
    fun `certificate pin matches only two valid equal pins`() {
        val pin = "sha256/" + "A".repeat(43) + "="
        assertFalse(CertificatePin.matches("bad", pin))
        assertFalse(CertificatePin.matches(pin, "bad"))
        assertFalse(CertificatePin.matches(pin, "sha256/" + "B".repeat(43) + "="))
        assertTrue(CertificatePin.matches(pin, pin))
    }

    @Test
    fun `pin mismatch walks the cause chain and ignores other failures`() {
        assertFalse(PinFailure.isPinMismatch(IllegalStateException("other")))
        assertTrue(PinFailure.isPinMismatch(CertificateException(PinFailure.MESSAGE)))
        assertTrue(
            PinFailure.isPinMismatch(
                IllegalStateException("wrap", CertificateException(PinFailure.MESSAGE)),
            ),
        )
        assertFalse(PinFailure.isPinMismatch(CertificateException("other")))
    }

    @Test
    fun `pinned tls rejects invalid pins, client auth and empty chains`() {
        assertThrows(CertificateException::class.java) { PinnedTls.trustManager("bad") }
        val pin = "sha256/" + "A".repeat(43) + "="
        val manager = PinnedTls.trustManager(pin)
        assertEquals(0, manager.acceptedIssuers.size)
        assertThrows(CertificateException::class.java) {
            manager.checkClientTrusted(null, "RSA")
        }
        assertThrows(CertificateException::class.java) {
            manager.checkServerTrusted(null, "RSA")
        }
        assertThrows(CertificateException::class.java) {
            manager.checkServerTrusted(emptyArray<java.security.cert.X509Certificate>(), "RSA")
        }
    }
}
