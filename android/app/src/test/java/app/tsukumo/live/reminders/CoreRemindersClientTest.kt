package app.tsukumo.live.reminders

import app.tsukumo.live.core.CoreHttpResult
import app.tsukumo.live.core.PinFailure
import app.tsukumo.live.core.StoredEnrollment
import app.tsukumo.live.core.base
import app.tsukumo.live.core.pin
import app.tsukumo.live.core.token
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URL
import java.security.cert.CertificateException

class CoreRemindersClientTest {
    private val base = URL("https://127.0.0.1:8443")
    private val token = "ab".repeat(32)
    private val enrollment = StoredEnrollment(base, "sha256/" + "A".repeat(43) + "=", token, false)

    private class FakeTransport {
        data class Call(
            val method: String,
            val url: String,
            val pin: String,
            val headers: Map<String, String>,
            val body: String?,
            val timeoutMs: Int,
        )
        val calls = mutableListOf<Call>()
        var responder: (Call) -> CoreHttpResult = { CoreHttpResult(200, "") }
        fun transport(): (String, URL, String, Map<String, String>, String?, Int) -> CoreHttpResult =
            { method, url, pin, headers, body, timeout ->
                val call = Call(method, url.toString(), pin, headers, body, timeout)
                calls += call
                responder(call)
            }
    }

    private val exampleBody = """
        {
          "servidor": 1797955200,
          "recordatorios": [
            {
              "ocurrencia": "ab12cd34:1797957900",
              "tipo": "alarma",
              "texto": "despertar \"fuerte\"",
              "vencimiento": 1797957900,
              "estado": "pendiente",
              "pospuesto": false
            },
            {
              "ocurrencia": "cd:1",
              "tipo": "recordatorio",
              "texto": "agua",
              "vencimiento": 1797955300,
              "estado": "sonando",
              "pospuesto": true
            }
          ]
        }
    """.trimIndent()

    @Test
    fun `fetch reads the list and sends the device token with the pinned transport`() {
        val fake = FakeTransport().apply { responder = { CoreHttpResult(200, exampleBody) } }
        val client = CoreRemindersClient(transport = fake.transport())

        val result = client.fetch(enrollment) as RemindersFetch.Ok
        assertEquals(1797955200L, result.snapshot.servidor)
        assertEquals(2, result.snapshot.recordatorios.size)
        val first = result.snapshot.recordatorios[0]
        assertEquals("ab12cd34:1797957900", first.ocurrencia)
        assertEquals(ReminderType.ALARMA, first.tipo)
        assertEquals("despertar \"fuerte\"", first.texto)
        assertEquals(1797957900L, first.vencimiento)
        assertEquals(ReminderStatus.PENDIENTE, first.estado)
        assertEquals(false, first.pospuesto)
        assertEquals(ReminderType.RECORDATORIO, result.snapshot.recordatorios[1].tipo)
        assertEquals(ReminderStatus.SONANDO, result.snapshot.recordatorios[1].estado)
        assertEquals(true, result.snapshot.recordatorios[1].pospuesto)

        val call = fake.calls.single()
        assertEquals("GET", call.method)
        assertEquals("https://127.0.0.1:8443/v1/recordatorios", call.url)
        assertEquals(enrollment.pin, call.pin)
        assertEquals("Bearer $token", call.headers["Authorization"])
        assertEquals("application/json", call.headers["Accept"])
    }

    @Test
    fun `a malformed body or a 403 404 5xx keeps what is scheduled`() {
        for (result in listOf(
            CoreHttpResult(200, "no es json"),
            CoreHttpResult(200, """{"recordatorios":[]}"""),
            CoreHttpResult(403, "forbidden"),
            CoreHttpResult(404, "not found"),
            CoreHttpResult(500, "boom"),
        )) {
            val fake = FakeTransport().apply { responder = { result } }
            val client = CoreRemindersClient(transport = fake.transport())
            assertEquals(result.code.toString(), RemindersFetch.Unavailable, client.fetch(enrollment))
        }
    }

    @Test
    fun `a 401 from fetch calls the revocation hook with the same token`() {
        val revoked = mutableListOf<String>()
        val fake = FakeTransport().apply { responder = { CoreHttpResult(401, "unauthorized") } }
        val client = CoreRemindersClient(
            onUnauthorized = { revoked += it },
            transport = fake.transport(),
        )
        assertEquals(RemindersFetch.Unauthorized, client.fetch(enrollment))
        assertEquals(listOf(token), revoked)
    }

    @Test
    fun `fetch treats a pin mismatch as unavailable and never calls unauthorized`() {
        var revoked = 0
        val client = CoreRemindersClient(
            onUnauthorized = { revoked++ },
            transport = { _, _, _, _, _, _ -> throw CertificateException(PinFailure.MESSAGE) },
        )
        assertEquals(RemindersFetch.Unavailable, client.fetch(enrollment))
        assertEquals(0, revoked)
    }

    @Test
    fun `visto and posponer post the expected paths and bodies`() {
        val fake = FakeTransport().apply { responder = { CoreHttpResult(200, "{}") } }
        val client = CoreRemindersClient(transport = fake.transport())

        assertEquals(
            ReminderActionOutcome.Done(null),
            client.visto(enrollment, "ab12cd34:1797957900"),
        )
        val vistoCall = fake.calls[0]
        assertEquals("POST", vistoCall.method)
        assertEquals(
            "https://127.0.0.1:8443/v1/recordatorios/ab12cd34%3A1797957900/visto",
            vistoCall.url,
        )
        assertEquals("", vistoCall.body)

        assertEquals(
            ReminderActionOutcome.Done(null),
            client.posponer(enrollment, "ab12cd34:1797957900", 10),
        )
        val posponerCall = fake.calls[1]
        assertEquals("POST", posponerCall.method)
        assertTrue(posponerCall.url.endsWith("/v1/recordatorios/ab12cd34%3A1797957900/posponer"))
        assertEquals("""{"minutos":10}""", posponerCall.body)
    }

    @Test
    fun `action statuses map to done retry and unauthorized`() {
        val outcomes = listOf(
            200 to ReminderActionOutcome.Done(null),
            204 to ReminderActionOutcome.Done(null),
            409 to ReminderActionOutcome.Gone,
            404 to ReminderActionOutcome.Retry,
            500 to ReminderActionOutcome.Retry,
            503 to ReminderActionOutcome.Retry,
            403 to ReminderActionOutcome.Retry,
        )
        for ((code, expected) in outcomes) {
            val fake = FakeTransport().apply { responder = { CoreHttpResult(code, "") } }
            val client = CoreRemindersClient(transport = fake.transport())
            assertEquals("HTTP $code", expected, client.posponer(enrollment, "x:1", 10))
        }
        val revoked = mutableListOf<String>()
        val unauthorized = FakeTransport().apply { responder = { CoreHttpResult(401, "") } }
        val client = CoreRemindersClient(
            onUnauthorized = { revoked += it },
            transport = unauthorized.transport(),
        )
        assertEquals(ReminderActionOutcome.Unauthorized, client.visto(enrollment, "x:1"))
        assertEquals(listOf(token), revoked)
    }

    @Test
    fun `a 404 only unprograms when its error says the occurrence does not exist`() {
        val cases = listOf(
            """{"error":"ocurrencia_not_found"}""" to ReminderActionOutcome.Gone,
            """{"error":"not_found"}""" to ReminderActionOutcome.Retry,
            """{"error":"recordatorios_ilegibles"}""" to ReminderActionOutcome.Retry,
            "" to ReminderActionOutcome.Retry,
        )
        for ((body, expected) in cases) {
            val fake = FakeTransport().apply { responder = { CoreHttpResult(404, body) } }
            val client = CoreRemindersClient(transport = fake.transport())
            assertEquals("body=$body", expected, client.posponer(enrollment, "x:1", 10))
            assertEquals("body=$body", expected, client.visto(enrollment, "x:1"))
        }
        val conflict = FakeTransport().apply {
            responder = { CoreHttpResult(409, """{"error":"cancelado"}""") }
        }
        assertEquals(
            ReminderActionOutcome.Gone,
            CoreRemindersClient(transport = conflict.transport()).posponer(enrollment, "x:1", 10),
        )
    }

    @Test
    fun `posponer response adopts Core vencimiento`() {
        val fake = FakeTransport().apply {
            responder = { CoreHttpResult(200, """{"ocurrencia":"x:1","estado":"pendiente","vencimiento":1797958500}""") }
        }
        val client = CoreRemindersClient(transport = fake.transport())
        assertEquals(
            ReminderActionOutcome.Done(1797958500),
            client.posponer(enrollment, "x:1", 10),
        )
    }

    @Test
    fun `network errors are retry`() {
        val client = CoreRemindersClient(
            transport = { _, _, _, _, _, _ -> throw java.io.IOException("sin red") },
        )
        assertEquals(ReminderActionOutcome.Retry, client.posponer(enrollment, "x:1", 10))
        assertEquals(RemindersFetch.Unavailable, client.fetch(enrollment))
    }
}
