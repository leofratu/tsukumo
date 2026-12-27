package app.tsukumo.live.reminders

import app.tsukumo.live.core.CoreHttpResult
import app.tsukumo.live.core.StoredEnrollment
import app.tsukumo.live.core.base
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URL

class CoreRemindersContract2Test {
    private val base = URL("https://127.0.0.1:8443")
    private val enrollment = StoredEnrollment(
        base,
        "sha256/" + "A".repeat(43) + "=",
        "ab".repeat(32),
        false,
    )

    private class Fake {
        data class Call(val method: String, val url: String, val body: String?)
        val calls = mutableListOf<Call>()
        var responder: (Call) -> CoreHttpResult = { CoreHttpResult(200, "") }
        fun transport(): (String, URL, String, Map<String, String>, String?, Int) -> CoreHttpResult =
            { method, url, _, _, body, _ ->
                val call = Call(method, url.toString(), body)
                calls += call
                responder(call)
            }
    }

    @Test
    fun `fetch reads cerrados and ignores only the bad entries`() {
        val body = """
            {
              "servidor": 1797955200,
              "recordatorios": [],
              "cerrados": [
                {"ocurrencia":"ok:1","vencimiento":1797955200,"revision":2,"motivo":"cancelado"},
                {"ocurrencia":"ok:2","vencimiento":1797955200,"revision":1,"motivo":"visto"},
                {"ocurrencia":"bad:1","vencimiento":1797955200,"revision":1,"motivo":"raro"},
                {"ocurrencia":"bad:2","vencimiento":1797955200,"revision":-1,"motivo":"visto"},
                {"ocurrencia":"","vencimiento":1797955200,"revision":1,"motivo":"visto"},
                {"ocurrencia":"bad:3","revision":1,"motivo":"visto"},
                "nota",
                {"ocurrencia":"bad:4","vencimiento":1797955200,"revision":1,"motivo":"agotado"}
              ]
            }
        """.trimIndent()
        val fake = Fake().apply { responder = { CoreHttpResult(200, body) } }
        val result = CoreRemindersClient(transport = fake.transport()).fetch(enrollment)
        assertTrue("resultado=$result", result is RemindersFetch.Ok)
        val snapshot = (result as RemindersFetch.Ok).snapshot
        assertEquals(listOf("ok:1", "ok:2", "bad:4"), snapshot.cerrados.map { it.ocurrencia })
        assertEquals(ReminderCloseReason.CANCELADO, snapshot.cerrados[0].motivo)
        assertEquals(ReminderCloseReason.VISTO, snapshot.cerrados[1].motivo)
        assertEquals(ReminderCloseReason.AGOTADO, snapshot.cerrados[2].motivo)
    }

    @Test
    fun `fetch works without cerrados or with a malformed cerrados field`() {
        for (body in listOf(
            """{"servidor":1797955200,"recordatorios":[]}""",
            """{"servidor":1797955200,"recordatorios":[],"cerrados":"roto"}""",
            """{"servidor":1797955200,"recordatorios":[],"cerrados":{}}""",
        )) {
            val fake = Fake().apply { responder = { CoreHttpResult(200, body) } }
            val result = CoreRemindersClient(transport = fake.transport()).fetch(enrollment)
            assertTrue("body=$body result=$result", result is RemindersFetch.Ok)
            assertTrue((result as RemindersFetch.Ok).snapshot.cerrados.isEmpty())
        }
    }

    @Test
    fun `M1 an unordered 409 is Gone even with a desactualizado body`() {
        val body = """{"error":"desactualizado","vencimiento":200,"revision":2}"""
        val fake = Fake().apply { responder = { CoreHttpResult(409, body) } }
        val client = CoreRemindersClient(transport = fake.transport())
        assertEquals(ReminderActionOutcome.Gone, client.posponer(enrollment, "x:1", 10))
        assertEquals(ReminderActionOutcome.Gone, client.visto(enrollment, "x:1"))
    }

    @Test
    fun `M4 fetch ignores closures with non positive vencimiento`() {
        val body = """
            {
              "servidor": 1797955200,
              "recordatorios": [],
              "cerrados": [
                {"ocurrencia":"zero:1","vencimiento":0,"revision":1,"motivo":"visto"},
                {"ocurrencia":"neg:1","vencimiento":-3,"revision":1,"motivo":"visto"}
              ]
            }
        """.trimIndent()
        val fake = Fake().apply { responder = { CoreHttpResult(200, body) } }
        val result = CoreRemindersClient(transport = fake.transport()).fetch(enrollment)
        assertTrue("resultado=$result", result is RemindersFetch.Ok)
        assertTrue((result as RemindersFetch.Ok).snapshot.cerrados.isEmpty())
    }

    @Test
    fun `posponer sends ordered fields only when both are present`() {
        val fake = Fake().apply { responder = { CoreHttpResult(200, """{"vencimiento":700}""") } }
        val client = CoreRemindersClient(transport = fake.transport())
        assertEquals(
            ReminderActionOutcome.Done(700),
            client.posponer(enrollment, "x:1", 10, vencimiento = 100, hasta = 700),
        )
        assertEquals("""{"minutos":10,"vencimiento":100,"hasta":700}""", fake.calls[0].body)
        assertEquals(
            ReminderActionOutcome.Done(700),
            client.posponer(enrollment, "x:1", 10),
        )
        assertEquals("""{"minutos":10}""", fake.calls[1].body)
    }

    @Test
    fun `ordered posponer 409 mappings distinguish outdated cancelado and unknown`() {
        val cases = listOf(
            """{"error":"desactualizado","vencimiento":200,"revision":2}""" to
                ReminderActionOutcome.Outdated(200),
            """{"error":"cancelado"}""" to ReminderActionOutcome.Gone,
            "" to ReminderActionOutcome.Gone,
            """no-json""" to ReminderActionOutcome.Gone,
            """{"error":"desactualizado"}""" to ReminderActionOutcome.Gone,
            """{"error":"desactualizado","vencimiento":-4}""" to ReminderActionOutcome.Gone,
        )
        for ((body, expected) in cases) {
            val fake = Fake().apply { responder = { CoreHttpResult(409, body) } }
            val client = CoreRemindersClient(transport = fake.transport())
            assertEquals(
                "body=$body",
                expected,
                client.posponer(enrollment, "x:1", 10, vencimiento = 100, hasta = 700),
            )
        }
        val fake = Fake().apply { responder = { CoreHttpResult(400, "mal") } }
        assertEquals(
            ReminderActionOutcome.Retry,
            CoreRemindersClient(transport = fake.transport())
                .posponer(enrollment, "x:1", 10, vencimiento = 100, hasta = 700),
        )
    }
}
