package app.tsukumo.live.webrtc

import app.tsukumo.live.BuildConfig
import app.tsukumo.live.core.JsonMini
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Lee los mismos casos JSON que la prueba de Python para que la regla de la
 * compuerta no se separe entre la app y el banco. `org.json` es un stub en la
 * JVM de pruebas, así que usa el parser mínimo de la app.
 */
class SharedGateCasesTest {
    @Test
    fun everySharedCaseMatchesTheGate() {
        val raw = File(System.getProperty("contratos.dir"), "callar_gate_cases.json").readText()
        val cases = loadCases(raw)
        for (case in cases) {
            val id = JsonMini.stringValue(case, "id") ?: "?"
            val events = objectsOf(JsonMini.rawValue(case, "events") ?: "[]")
            val expected = JsonMini.rawValue(case, "expected") ?: "{}"
            var now = 0L
            val gate = TrialAudioGate({ now })
            for (event in events) {
                now = JsonMini.rawValue(event, "at_ms")?.toLongOrNull() ?: 0L
                val transcriptId = JsonMini.stringValue(event, "transcript_id") ?: ""
                when (JsonMini.stringValue(event, "event")) {
                    "transcript" -> gate.onUserTranscriptDelta(
                        transcriptId,
                        JsonMini.stringValue(event, "text") ?: "",
                    )
                    "transcript_close" -> gate.onUserTranscriptClose(transcriptId)
                    "audio_start" -> gate.onAudioStart(null)
                    "audio_stop" -> gate.onAudioStop(null)
                    "not_addressed" -> gate.onNotAddressed()
                    "real_function" -> gate.onRealFunction()
                    else -> gate.onDoubtDeadline(now)
                }
            }
            assertEquals("$id: open", JsonMini.boolField(expected, "open"), gate.isOpen())
            assertEquals("$id: passed", JsonMini.boolField(expected, "passed"), gate.passed())
            assertEquals("$id: sounded", JsonMini.boolField(expected, "sounded"), gate.sounded())
        }
    }

    @Test
    fun `residual or misspelled markers are rejected`() {
        val template = """{"cases": [{"id": "x", "events": [{"at_ms": 0, "event": "transcript", "transcript_id": "u1", "text": "Oye {{palabra}}"}, {"at_ms": 10, "event": "transcript", "transcript_id": "u2", "text": "%s"}], "expected": {"open": false, "passed": false, "sounded": false}}]}"""
        val missing = assertThrows(IllegalArgumentException::class.java) {
            loadCases("""{"cases": [{"id": "x", "events": [{"at_ms": 0, "event": "transcript", "transcript_id": "u1", "text": "Le pregunté a Jarvis ayer"}], "expected": {"open": false, "passed": false, "sounded": false}}]}""")
        }
        assertTrue(missing.message.orEmpty().contains(WAKE_MARKER))
        for (marker in listOf("{{palabras}}", "{{ palabra }}", "{palabra}}", "{{Palabra}}")) {
            val error = assertThrows(IllegalArgumentException::class.java) {
                loadCases(template.format("Le pregunté a $marker ayer por el clima"))
            }
            assertTrue("${error.message}", error.message.orEmpty().contains(marker))
        }
    }

    private fun loadCases(raw: String): List<String> {
        if (!raw.contains(WAKE_MARKER)) {
            throw IllegalArgumentException("faltan casos con el marcador $WAKE_MARKER")
        }
        val json = raw.replace(WAKE_MARKER, palabraActivacion(BuildConfig.WAKE_WORD))
        for (literal in stringLiteralsOf(json)) {
            if (literal.contains("{{") || literal.contains("}}")) {
                throw IllegalArgumentException("quedó un marcador sin reemplazar en los casos compartidos: $literal")
            }
        }
        return objectsOf(JsonMini.rawValue(json, "cases") ?: error("sin cases"))
    }

    /** Devuelve el contenido de cada cadena JSON para no confundir llaves de la estructura. */
    private fun stringLiteralsOf(json: String): List<String> {
        val result = mutableListOf<String>()
        var index = 0
        while (index < json.length) {
            if (json[index] != '"') {
                index += 1
                continue
            }
            index += 1
            val value = StringBuilder()
            while (index < json.length) {
                val char = json[index]
                if (char == '\\' && index + 1 < json.length) {
                    value.append(char).append(json[index + 1])
                    index += 2
                } else if (char == '"') {
                    index += 1
                    break
                } else {
                    value.append(char)
                    index += 1
                }
            }
            result.add(value.toString())
        }
        return result
    }

    private companion object {
        const val WAKE_MARKER = "{{palabra}}"
    }

    /** Separa objetos `{...}` de nivel superior respetando cadenas y anidación. */
    private fun objectsOf(array: String): List<String> {
        val result = mutableListOf<String>()
        var depth = 0
        var start = -1
        var inString = false
        var escaped = false
        for (index in array.indices) {
            val char = array[index]
            if (inString) {
                when {
                    escaped -> escaped = false
                    char == '\\' -> escaped = true
                    char == '"' -> inString = false
                }
                continue
            }
            when (char) {
                '"' -> inString = true
                '{' -> {
                    if (depth == 0) start = index
                    depth += 1
                }
                '}' -> {
                    depth -= 1
                    if (depth == 0 && start >= 0) {
                        result.add(array.substring(start, index + 1))
                        start = -1
                    }
                }
            }
        }
        return result
    }
}
