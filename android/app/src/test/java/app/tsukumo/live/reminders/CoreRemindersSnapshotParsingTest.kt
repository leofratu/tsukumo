package app.tsukumo.live.reminders

import app.tsukumo.live.core.CoreHttpResult
import app.tsukumo.live.core.StoredEnrollment
import app.tsukumo.live.core.base
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreRemindersSnapshotParsingTest {
    @Test
    fun `parse snapshot rejects missing fields and malformed arrays`() {
        assertNull(CoreRemindersClient.parseSnapshot("{}"))
        assertNull(CoreRemindersClient.parseSnapshot("""{"servidor":0,"recordatorios":[]}"""))
        assertNull(CoreRemindersClient.parseSnapshot("""{"servidor":1}"""))
        assertNull(CoreRemindersClient.parseSnapshot("""{"servidor":1,"recordatorios":{}}"""))
        assertEquals(
            0,
            CoreRemindersClient.parseSnapshot("""{"servidor":1,"recordatorios":[]""")!!.recordatorios.size,
        )
        assertNull(CoreRemindersClient.parseSnapshot("""{"servidor":1,"recordatorios":[}"""))
        assertNull(CoreRemindersClient.parseSnapshot("""{"servidor":1,"recordatorios":["a]}"""))
        assertNull(CoreRemindersClient.parseSnapshot("""{"servidor":1,"recordatorios":[[}]}"""))
        assertTrue(CoreRemindersClient.parseSnapshot("""{"servidor":1,"recordatorios":[,]}""")!!.recordatorios.isEmpty())
        assertTrue(CoreRemindersClient.parseSnapshot("""{"servidor":1,"recordatorios":[]}""")!!.recordatorios.isEmpty())
        assertTrue(CoreRemindersClient.parseSnapshot("""{"servidor":1,"recordatorios":[ ]}""")!!.recordatorios.isEmpty())
    }

    @Test
    fun `parse snapshot skips bad elements and handles strings with escapes and empty entries`() {
        val body = """
            {
              "servidor": 1,
              "recordatorios": [
                ,
                {"ocurrencia":"","tipo":"alarma","texto":"x","vencimiento":1,"estado":"pendiente"},
                {"ocurrencia":"a","tipo":"nada","texto":"x","vencimiento":1,"estado":"pendiente"},
                {"ocurrencia":"b","tipo":"alarma","texto":"x","vencimiento":0,"estado":"pendiente"},
                {"ocurrencia":"c","tipo":"alarma","texto":"x","vencimiento":1,"estado":"nada"},
                {"ocurrencia":"d","tipo":"alarma","texto":"x","vencimiento":1,"estado":"pendiente","pospuesto":null},
                {"ocurrencia":"e","tipo":"alarma","texto":"a\"b,c]\\\"d","vencimiento":1,"estado":"pendiente","pospuesto":true}
              ]
            }
        """.trimIndent()
        val snapshot = CoreRemindersClient.parseSnapshot(body)
        assertNotNull(snapshot)
        val items = snapshot!!.recordatorios
        assertEquals(listOf("d", "e"), items.map { it.ocurrencia })
        assertEquals(ReminderType.ALARMA, items[0].tipo)
        assertEquals(ReminderStatus.PENDIENTE, items[0].estado)
        assertEquals(false, items[0].pospuesto)
        assertEquals(true, items[1].pospuesto)
    }

    @Test
    fun `parse snapshot rejects an element without text and handles bad escaping`() {
        assertEquals(
            0,
            CoreRemindersClient.parseSnapshot(
                """{"servidor":1,"recordatorios":[{"ocurrencia":"a","tipo":"alarma","vencimiento":1,"estado":"pendiente"}]}""",
            )!!.recordatorios.size,
        )
        assertNull(
            CoreRemindersClient.parseSnapshot(
                """{"servidor":"x","recordatorios":[]}""",
            ),
        )
        assertNull(
            CoreRemindersClient.parseSnapshot(
                """{"servidor":1,"recordatorios":["unterminated]}""",
            ),
        )
        val kept = CoreRemindersClient.parseSnapshot(
            """{"servidor":1,"recordatorios":[{"ocurrencia":"a","tipo":"alarma","texto":"t","vencimiento":1,"estado":"pendiente"}]}""",
        )!!.recordatorios
        assertEquals(1, kept.size)
        assertEquals("a", kept.single().ocurrencia)
        assertEquals("t", kept.single().texto)
    }

    @Test
    fun `parse snapshot covers every field guard`() {
        assertNull(CoreRemindersClient.parseSnapshot("""{"servidor": ,"recordatorios":[]}"""))
        assertNull(CoreRemindersClient.parseSnapshot("""{"servidor":1,"recordatorios":]}"""))
        assertNull(CoreRemindersClient.parseSnapshot("""{"servidor":1,"recordatorios":[}]}"""))
        assertNull(CoreRemindersClient.parseSnapshot("""{"servidor":1,"recordatorios":[{"a":1]}"""))
        assertEquals(
            0,
            CoreRemindersClient.parseSnapshot("""{"servidor":1,"recordatorios":[{"a":1}]}""")!!.recordatorios.size,
        )
        assertTrue(CoreRemindersClient.parseSnapshot("""{"servidor":1,"recordatorios":["x"]}""")!!.recordatorios.isEmpty())

        fun snapshotWith(element: String) = CoreRemindersClient.parseSnapshot(
            """{"servidor":1,"recordatorios":[$element]}""",
        )!!.recordatorios
        assertTrue(snapshotWith("""{"ocurrencia":"  ","tipo":"alarma","texto":"t","vencimiento":1,"estado":"pendiente"}""").isEmpty())
        assertTrue(snapshotWith("""{"ocurrencia":"a","tipo":"alarma","texto":"t","vencimiento":,"estado":"pendiente"}""").isEmpty())
        assertTrue(snapshotWith("""{"ocurrencia":"a","tipo":"alarma","texto":"t","vencimiento":-1,"estado":"pendiente"}""").isEmpty())
        assertTrue(snapshotWith("""{"ocurrencia":"a","tipo":"alarma","texto":"t","vencimiento":"x","estado":"pendiente"}""").isEmpty())
        assertTrue(snapshotWith("""{"ocurrencia":"a","tipo":"alarma","texto":"t","vencimiento":1,"estado":}""").isEmpty())
        assertEquals(
            false,
            snapshotWith("""{"ocurrencia":"a","tipo":"alarma","texto":"t","vencimiento":1,"estado":"pendiente","pospuesto":"x"}""")
                .single().pospuesto,
        )
        assertEquals(
            true,
            snapshotWith("""{"ocurrencia":"a","tipo":"alarma","texto":"t","vencimiento":1,"estado":"pendiente","pospuesto":true}""")
                .single().pospuesto,
        )
        assertEquals(
            false,
            snapshotWith("""{"ocurrencia":"a","tipo":"alarma","texto":"t","vencimiento":1,"estado":"pendiente","pospuesto":false}""")
                .single().pospuesto,
        )
        assertEquals(
            false,
            snapshotWith("""{"ocurrencia":"a","tipo":"alarma","texto":"t","vencimiento":1,"estado":"pendiente","pospuesto":null}""")
                .single().pospuesto,
        )
    }

    @Test
    fun `parse snapshot handles an element with an escaped quote`() {
        val body = """{"servidor":1,"recordatorios":[{"ocurrencia":"a","tipo":"alarma","texto":"a\"b,c]\"d","vencimiento":1,"estado":"pendiente"}]}"""
        val snapshot = CoreRemindersClient.parseSnapshot(body)
        assertNotNull(snapshot)
        assertEquals("a\"b,c]\"d", snapshot!!.recordatorios.single().texto)
    }

    @Test
    fun `parse snapshot tolerates an escaped quote inside an array string`() {
        val body = """{"servidor":1,"recordatorios":["a\"b,c"]}"""
        val snapshot = CoreRemindersClient.parseSnapshot(body)
        assertNotNull(snapshot)
        assertTrue(snapshot!!.recordatorios.isEmpty())
    }

    @Test
    fun `a response with one unreadable element skips only that element`() {
        val body = """
            {
              "servidor": 1797955200,
              "recordatorios": [
                {
                  "ocurrencia": "ok:1",
                  "tipo": "alarma",
                  "texto": "buena",
                  "vencimiento": 1797957900,
                  "estado": "pendiente",
                  "pospuesto": false
                },
                {
                  "ocurrencia": "mala:2",
                  "tipo": "desconocido",
                  "texto": "rota",
                  "vencimiento": 1797957900,
                  "estado": "pendiente",
                  "pospuesto": false
                },
                {
                  "ocurrencia": "mala:3",
                  "tipo": "recordatorio",
                  "texto": "sin vencimiento",
                  "estado": "pendiente",
                  "pospuesto": false
                }
              ]
            }
        """.trimIndent()
        val result = client(body).fetch(enrollment)
        assertTrue("resultado=$result", result is RemindersFetch.Ok)
        val snapshot = (result as RemindersFetch.Ok).snapshot
        assertEquals(listOf("ok:1"), snapshot.recordatorios.map { it.ocurrencia })
    }

    @Test
    fun `all readable elements still produce a snapshot`() {
        val body = """
            {"servidor":1797955200,"recordatorios":[{"ocurrencia":"ok:1","tipo":"alarma","texto":"buena","vencimiento":1797957900,"estado":"pendiente","pospuesto":false}]}
        """.trimIndent()
        val result = client(body).fetch(enrollment)
        assertTrue(result is RemindersFetch.Ok)
        assertNotNull(result as RemindersFetch.Ok)
        assertEquals(1, result.snapshot.recordatorios.size)
    }

    private val enrollment = StoredEnrollment(base, "sha256/" + "A".repeat(43) + "=", "ab".repeat(32), false)

    private fun client(body: String) = CoreRemindersClient(
        transport = { _, _, _, _, _, _ -> CoreHttpResult(200, body) },
    )
}
