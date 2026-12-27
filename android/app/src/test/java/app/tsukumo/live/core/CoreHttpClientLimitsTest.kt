package app.tsukumo.live.core

import app.tsukumo.live.reminders.CoreRemindersClient
import app.tsukumo.live.webrtc.CoreSignalingClient
import app.tsukumo.live.webrtc.idioma.IDIOMA_VOZ_ES
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.net.URL
import java.net.URLConnection
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito

/** Límites de [CoreHttpClient] y de quienes lo usan por defecto. */
class CoreHttpClientLimitsTest {
    @Test
    fun `renewing a session waits five seconds for the answer`() {
        val connection = FakeHttps()
        connection.body = """{"max_seconds":60}"""
        withFakeUrl(connection) {
            CoreSignalingClient(base, pin, token, "1", idioma = IDIOMA_VOZ_ES, quotaText = { "provider_quota" }).renewSession("abc")
        }
        assertTrue("${connection.readTimeout}", connection.readTimeout in 4_000..5_000)
    }

    @Test
    fun `fetching reminders counts the elapsed time against a total deadline`() {
        val connection = slowReminders()
        withFakeUrl(connection) { CoreRemindersClient().fetch(enrollment, 3_000) }
        assertTrue("${connection.readTimeout}", connection.readTimeout in 2_000..2_999)
    }

    @Test
    fun `marking a reminder as seen counts the elapsed time against a total deadline`() {
        val connection = slowReminders()
        withFakeUrl(connection) { CoreRemindersClient().visto(enrollment, "x:1") }
        assertTrue("${connection.readTimeout}", connection.readTimeout in 9_000..9_999)
    }

    @Test
    fun `postponing a reminder counts the elapsed time against a total deadline`() {
        val connection = slowReminders()
        withFakeUrl(connection) { CoreRemindersClient().posponer(enrollment, "x:1", 10) }
        assertTrue("${connection.readTimeout}", connection.readTimeout in 9_000..9_999)
    }

    @Test
    fun `a finished request closes its connection`() {
        val connection = FakeHttps()
        CoreHttpClient().get(urlFor(connection), pin, emptyMap(), 1_000)
        assertEquals(1, connection.disconnects)
    }

    @Test
    fun `a failed request closes its connection`() {
        val connection = FakeHttps()
        connection.failure = IOException("drop")
        assertThrows(IOException::class.java) {
            CoreHttpClient().get(urlFor(connection), pin, emptyMap(), 1_000)
        }
        assertEquals(1, connection.disconnects)
    }

    @Test
    fun `an answer of exactly the cap is read whole`() {
        val connection = FakeHttps()
        connection.body = "a".repeat(CoreHttpClient.MAX_BODY_CHARS)
        val result = CoreHttpClient().get(urlFor(connection), pin, emptyMap(), 1_000)
        assertEquals(CoreHttpClient.MAX_BODY_CHARS, result.body.length)
    }

    @Test
    fun `an answer over the cap is rejected`() {
        val connection = FakeHttps()
        connection.body = "a".repeat(CoreHttpClient.MAX_BODY_CHARS + 1)
        val error = assertThrows(IOException::class.java) {
            CoreHttpClient().get(urlFor(connection), pin, emptyMap(), 1_000)
        }
        assertEquals("respuesta demasiado grande", error.message)
    }

    private val enrollment = StoredEnrollment(base, pin, token, false)

    /** La demora es a propósito: deja ver que el plazo ya descontó lo gastado. */
    private fun slowReminders() = FakeHttps().apply {
        body = """{"servidor":1,"recordatorios":[]}"""
        connectDelayMs = 50
    }

    private fun withFakeUrl(connection: FakeHttps, block: () -> Unit) {
        val construction = Mockito.mockConstruction(URL::class.java) { mock, context ->
            val spec = context.arguments().filterIsInstance<String>().last()
            Mockito.`when`(mock.protocol).thenReturn("https")
            Mockito.`when`(mock.path).thenReturn(URI(spec).path)
            Mockito.`when`(mock.openConnection()).thenReturn(connection as URLConnection)
        }
        try {
            block()
        } finally {
            construction.close()
        }
    }

    private class FakeHttps : HttpsURLConnection(urlForDummy()) {
        var body = ""
        var failure: IOException? = null
        var connectDelayMs = 0L
        var disconnects = 0

        override fun connect() {
            if (connectDelayMs > 0) Thread.sleep(connectDelayMs)
        }

        override fun disconnect() {
            disconnects++
        }

        override fun usingProxy(): Boolean = false
        override fun getCipherSuite(): String = "TLS"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate>? = null
        override fun getResponseCode(): Int {
            failure?.let { throw it }
            return 200
        }

        override fun getInputStream(): InputStream = ByteArrayInputStream(body.toByteArray())
        override fun getErrorStream(): InputStream? = null
        override fun getOutputStream(): OutputStream = java.io.ByteArrayOutputStream()
    }
}
