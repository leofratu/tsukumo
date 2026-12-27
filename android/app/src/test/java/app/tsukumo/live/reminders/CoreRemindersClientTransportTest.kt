package app.tsukumo.live.reminders

import app.tsukumo.live.core.CoreHttpResult
import app.tsukumo.live.core.JsonMini
import app.tsukumo.live.core.StoredEnrollment
import app.tsukumo.live.core.base
import app.tsukumo.live.core.pin
import app.tsukumo.live.core.token
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URL
import java.net.URLConnection
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito

class CoreRemindersClientTransportTest {
    @Test
    fun `the default transport fetches over a real get connection`() {
        val connection = FakeHttps(base)
        connection.code = 200
        connection.input = ByteArrayInputStream(
            """{"servidor":1,"recordatorios":[]}""".toByteArray(),
        )
        withFakeUrl(connection) {
            val result = CoreRemindersClient().fetch(enrollment)
            assertTrue(result is RemindersFetch.Ok)
            assertEquals(1L, (result as RemindersFetch.Ok).snapshot.servidor)
        }
        assertEquals("GET", connection.recordedMethod)
    }

    @Test
    fun `the default transport posts the action body over a real post connection`() {
        val connection = FakeHttps(base)
        connection.code = 200
        connection.input = ByteArrayInputStream("""{"vencimiento":123}""".toByteArray())
        withFakeUrl(connection) {
            val outcome = CoreRemindersClient().posponer(enrollment, "x:1", 10)
            assertEquals(ReminderActionOutcome.Done(123L), outcome)
        }
        assertEquals("POST", connection.recordedMethod)
        val body = connection.written.toString(Charsets.UTF_8.name())
        assertEquals(10, JsonMini.intField(body, "minutos"))
    }

    @Test
    fun `fetch reports unavailable for unexpected exceptions and default construction accepts default timeout`() {
        val client = CoreRemindersClient(
            transport = { _, _, _, _, _, _ -> throw IllegalStateException("boom") },
        )
        assertEquals(RemindersFetch.Unavailable, client.fetch(enrollment))
    }

    @Test
    fun `action reports retry for certificate errors`() {
        val client = CoreRemindersClient(
            transport = { _, _, _, _, _, _ -> throw java.security.cert.CertificateException("pin") },
        )
        assertEquals(ReminderActionOutcome.Retry, client.visto(enrollment, "x:1"))
        assertEquals(ReminderActionOutcome.Retry, client.posponer(enrollment, "x:1", 10))
    }

    @Test
    fun `action reports retry for unexpected exceptions`() {
        val client = CoreRemindersClient(
            transport = { _, _, _, _, _, _ -> throw IllegalStateException("boom") },
        )
        assertEquals(ReminderActionOutcome.Retry, client.visto(enrollment, "x:1"))
    }

    @Test
    fun `fetch still reports unauthorized when the revocation hook throws`() {
        val client = CoreRemindersClient(
            onUnauthorized = { throw IllegalStateException("hook") },
            transport = { _, _, _, _, _, _ -> CoreHttpResult(401, "") },
        )
        assertEquals(RemindersFetch.Unauthorized, client.fetch(enrollment))
    }

    @Test
    fun `action status codes outside the documented ranges retry`() {
        val codes = listOf(0, 100, 199, 300, 301, 599, 600)
        for (code in codes) {
            val client = CoreRemindersClient(
                transport = { _, _, _, _, _, _ -> CoreHttpResult(code, "") },
            )
            assertEquals("HTTP $code", ReminderActionOutcome.Retry, client.posponer(enrollment, "x:1", 10))
        }
    }

    @Test
    fun `postponer clamps minutes to one and sixty`() {
        for ((requested, expected) in listOf(0 to 1, 999 to 60, 10 to 10)) {
            var seen = ""
            val client = CoreRemindersClient(
                transport = { _, _, _, _, body, _ ->
                    seen = body.orEmpty()
                    CoreHttpResult(200, "")
                },
            )
            client.posponer(enrollment, "x:1", requested)
            assertEquals(expected, JsonMini.intField(seen, "minutos"))
        }
    }

    @Test
    fun `headers fall back to trimming when the token is not a valid device token`() {
        var seen: Map<String, String> = emptyMap()
        val client = CoreRemindersClient(
            transport = { _, _, _, headers, _, _ ->
                seen = headers
                CoreHttpResult(200, """{"servidor":1,"recordatorios":[]}""")
            },
        )
        client.fetch(enrollment.copy(token = "  short-token  "))
        assertEquals("Bearer short-token", seen["Authorization"])

        client.posponer(enrollment.copy(token = "  short-token  "), "x:1", 10)
        assertEquals("Bearer short-token", seen["Authorization"])
        assertEquals("application/json; charset=utf-8", seen["Content-Type"])
    }

    private val enrollment = StoredEnrollment(base, pin, token, false)

    private class FakeHttps(url: URL) : HttpsURLConnection(url) {
        var code = 200
        var input: InputStream? = ByteArrayInputStream(ByteArray(0))
        val written = java.io.ByteArrayOutputStream()
        var recordedMethod = ""

        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy(): Boolean = false
        override fun getCipherSuite(): String = "TLS"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate>? = null
        override fun getResponseCode(): Int = code
        override fun getInputStream(): InputStream? = input
        override fun getErrorStream(): InputStream? = null
        override fun getOutputStream(): OutputStream = written
        override fun setRequestMethod(method: String?) {
            recordedMethod = method.orEmpty()
            super.setRequestMethod(method)
        }
    }

    private fun withFakeUrl(connection: FakeHttps, block: () -> Unit) {
        val construction = Mockito.mockConstruction(URL::class.java) { mock, _ ->
            Mockito.`when`(mock.protocol).thenReturn("https")
            Mockito.`when`(mock.openConnection()).thenReturn(connection as URLConnection)
        }
        try {
            block()
        } finally {
            construction.close()
        }
    }
}
