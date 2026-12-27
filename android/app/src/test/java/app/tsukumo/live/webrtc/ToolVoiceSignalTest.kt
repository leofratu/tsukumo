package app.tsukumo.live.webrtc

import app.tsukumo.live.webrtc.dialect.GeminiDialect
import app.tsukumo.live.webrtc.dialect.LiveDialects
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.Mockito

/** La señal `hubo_voz`: si la persona habló desde la llamada anterior con la misma orden. */
class ToolVoiceSignalTest {
    private val signals = mutableListOf<Pair<String, Boolean?>>()
    private val codec = GeminiDialect.newCodec()
    private val dispatcher = LiveEventDispatcher(
        codec = codec,
        profile = LiveDialects.profile(usesCoreCap = true, provider = "gemini"),
        scheduler = Mockito.mock(ScheduledExecutorService::class.java),
        feeder = Mockito.mock(HandoverFeeder::class.java),
        trialPolicy = null,
        idlePolicy = null,
        trialWiring = null,
        toolRelay = ToolRelay({ it.run() }, codec) { callId, _, _, userSpoke ->
            signals += callId to userSpoke
            LiveToolOutcome(isError = false, result = "listo", httpStatus = null)
        },
        eventStats = SessionEventStats(),
        report = SessionReport(),
        transcript = { null },
        closed = AtomicBoolean(false),
        sessionDone = CountDownLatch(1),
        serverEnded = AtomicBoolean(false),
        closeFailure = AtomicReference(null),
        interactionConnectedAtNs = AtomicLong(0L),
        sendDataChannelText = { _, _ -> },
        closeWith = { _, _ -> },
    )

    private fun call(
        callId: String,
        device: String = "bomba",
        action: String = "encender",
        value: String? = null,
    ) {
        val extra = if (value == null) "" else ""","valor":"$value""""
        dispatcher.onMessage(
            """{"event_type":"function_call","call_id":"$callId","name":"dispositivo",""" +
                """"arguments":{"nombre":"$device","accion":"$action"$extra}}""",
        )
    }

    private fun heard(id: String, source: String = "user", text: String = "sí") {
        dispatcher.onMessage(
            """{"event_type":"output.transcript.start","transcript_id":"$id","source":"$source"}""",
        )
        dispatcher.onMessage(
            """{"event_type":"output.transcript.delta","transcript_id":"$id","text":"$text"}""",
        )
    }

    @Test
    fun laPrimeraLlamadaAUnAparatoNoLlevaSenal() {
        heard("t1")
        call("c1")

        assertEquals(listOf("c1" to null), signals)
    }

    @Test
    fun sinVozEntreDosLlamadasVaEnFalsoYConVozEnVerdadero() {
        heard("t1")
        call("c1")
        heard("t2", source = "model")
        heard("t3", text = "  ")
        call("c2")
        heard("t4")
        call("c3")

        assertEquals(listOf("c1" to null, "c2" to false, "c3" to true), signals)
    }

    @Test
    fun laTranscripcionQueLlegaDespuesDeLaLlamadaCuentaParaLaSiguiente() {
        heard("t1")
        call("c1")
        call("c2")
        heard("t2")
        call("c3")

        assertEquals(listOf("c1" to null, "c2" to false, "c3" to true), signals)
    }

    @Test
    fun cadaAparatoTieneSuMarca() {
        heard("t1")
        call("c1")
        heard("t2")
        call("c2", device = "otra")
        call("c3")

        assertEquals(listOf("c1" to null, "c2" to null, "c3" to true), signals)
    }

    @Test
    fun unaLlamadaRepetidaNoMueveLaMarca() {
        heard("t1")
        call("c1")
        heard("t2")
        call("c1")
        call("c2")

        assertEquals(listOf("c1" to null, "c2" to true), signals)
    }

    @Test
    fun sinNingunaTranscripcionEnLaSesionNoSeMandaSenal() {
        call("c1")
        call("c2")

        assertEquals(listOf("c1" to null, "c2" to null), signals)
    }

    @Test
    fun unaConsultaEntreElSiYLaConfirmacionNoGastaLaVoz() {
        heard("t1")
        call("c1")
        heard("t2")
        call("c2", action = "estado")
        call("c3")

        assertEquals(listOf("c1" to null, "c2" to null, "c3" to true), signals)
    }

    @Test
    fun unaConsultaSinVozNoHaceVerdaderaLaConfirmacion() {
        heard("t1")
        call("c1")
        call("c2", action = "estado")
        call("c3")

        assertEquals(listOf("c1" to null, "c2" to null, "c3" to false), signals)
    }

    @Test
    fun cadaValorTieneSuMarca() {
        heard("t1")
        call("c1", value = "uno")
        call("c2", value = "dos")
        call("c3", value = "uno")

        assertEquals(listOf("c1" to null, "c2" to null, "c3" to false), signals)
    }

    @Test
    fun elValorSeComparaComoEnCore() {
        heard("t1")
        call("c1", value = "  Modo   Frío ")
        call("c2", value = "modo\\u00a0frio")
        call("c3", value = "MODO\\tFRI\\u0301O")
        call("c4", value = "modo\\u0085frio")
        call("c5")
        call("c6", value = "   ")

        assertEquals(
            listOf("c1" to null, "c2" to false, "c3" to false, "c4" to false, "c5" to null, "c6" to false),
            signals,
        )
    }
}
