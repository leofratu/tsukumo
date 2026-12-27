package app.tsukumo.live.webrtc.dialect

import app.tsukumo.live.webrtc.LiveToolCall
import app.tsukumo.live.webrtc.LiveToolOutcome
import app.tsukumo.live.webrtc.SentFunctionResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Hoy la app lee igual los mensajes de cualquier canal: el contrato vale para todos. */
class LiveDialectContractTest {

    private val dialects = LiveDialects.all + StubDialect

    private fun events(json: String): List<List<LiveEvent>> =
        dialects.map { it.newCodec().decode(json).events }

    private fun assertEvents(json: String, vararg expected: LiveEvent) {
        assertEquals(json, List(dialects.size) { expected.toList() }, events(json))
    }

    @Test
    fun `listo, audio y reconexion`() {
        assertEvents("""{"type":"interaction.connected"}""", LiveEvent.Ready)
        assertEvents("""{"type":"output.audio.start","stream_id":"s1"}""", LiveEvent.AudioStart("s1"))
        assertEvents("""{"type":"output.audio.stop"}""", LiveEvent.AudioStop(null))
        assertEvents("""{"type":"interaction.requires_reconnection"}""", LiveEvent.ReconnectRequired)
    }

    @Test
    fun `la transcripcion lleva quien habla, la fase y el texto solo del delta`() {
        fun transcript(speaker: Speaker, phase: Phase, text: String? = null) =
            LiveEvent.Transcript(speaker, phase, "t1", text)
        for (dialect in dialects) {
            val codec = dialect.newCodec()
            fun decode(kind: String, extra: String = "") = codec.decode(
                """{"type":"output.transcript.$kind","transcript_id":"t1","text":"hola"$extra}""",
            ).events
            assertEquals(listOf(transcript(Speaker.UNKNOWN, Phase.START)), decode("start"))
            assertEquals(listOf(transcript(Speaker.USER, Phase.START)), decode("start", ""","source":"user""""))
            // El delta y el stop heredan la fuente del `start`.
            assertEquals(listOf(transcript(Speaker.USER, Phase.DELTA, "hola")), decode("delta"))
            assertEquals(listOf(transcript(Speaker.USER, Phase.STOP)), decode("stop"))
            assertEquals(listOf(transcript(Speaker.ASSISTANT, Phase.OTHER)), decode("done", ""","source":"model""""))
        }
    }

    @Test
    fun `herramienta y su resultado`() {
        val call = LiveToolCall("c1", "luz", """{"a":1}""", argumentsOk = true)
        assertEvents(
            """{"type":"function_call","call_id":"c1","name":"google:luz","arguments":{"a":1}}""",
            LiveEvent.ToolCall(call),
        )
        for (dialect in dialects) {
            val codec = dialect.newCodec()
            val payloads = codec.toolResult(call, LiveToolOutcome(isError = false, result = "listo", httpStatus = 200))
            assertEquals(
                listOf(
                    """{"event_type":"function_result","call_id":"c1","name":"luz",""" +
                        """"is_error":false,"result":{"mensaje":"listo"}}""",
                ),
                payloads,
            )
            assertEquals(
                SentFunctionResult("luz", isError = false, result = """{"mensaje":"listo"}"""),
                codec.sentResult(payloads.single()),
            )
        }
    }

    @Test
    fun `fin y error`() {
        assertEvents("""{"type":"session.closed"}""", LiveEvent.Ended(failed = false, code = null))
        assertEvents(
            """{"type":"error","error":{"code":"quota"}}""",
            LiveEvent.Ended(failed = true, code = "quota"),
        )
        assertEvents(
            """{"type":"interaction.status_update","status":"failed"}""",
            LiveEvent.Ended(failed = true, code = "failed"),
        )
    }

    @Test
    fun `lo desconocido o roto no produce eventos ni lanza`() {
        for (json in listOf("""{"type":"output.something","source":"user"}""", """{"type": """, "hola", "")) {
            assertEvents(json)
        }
    }

    @Test
    fun `se guardan en depuracion la transcripcion, el audio y la conexion`() {
        for (dialect in dialects) {
            val codec = dialect.newCodec()
            val message = codec.decode("""{"type":"output.interrupted","source":"model","stream_id":"s1"}""")
            assertEquals("output.interrupted", message.wireType)
            assertEquals(LiveRecord(source = "model", streamId = "s1"), message.record)
            assertNull(codec.decode("""{"type":"session.closed"}""").record)
        }
    }

    @Test
    fun `solo gemini cancela por el canal`() {
        assertEquals("""{"event_type":"interaction.cancel"}""", GeminiDialect.newCodec().cancel())
        assertNull(OpenAiDialect.newCodec().cancel())
        assertNull(StubDialect.newCodec().cancel())
        assertNull(LiveDialects.newCodec(usesCoreCap = true, provider = "otro").cancel())
        assertNull(LiveDialects.newCodec(usesCoreCap = false, provider = "gemini").cancel())
        assertEquals(
            """{"event_type":"interaction.cancel"}""",
            LiveDialects.newCodec(usesCoreCap = true, provider = "gemini").cancel(),
        )
    }
}
