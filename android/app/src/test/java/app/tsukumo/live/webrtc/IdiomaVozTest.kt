package app.tsukumo.live.webrtc

import app.tsukumo.live.BuildConfig
import app.tsukumo.live.core.CoreHttpResult
import app.tsukumo.live.webrtc.dialect.GeminiDialect
import app.tsukumo.live.webrtc.idioma.IDIOMA_VOZ_ES
import app.tsukumo.live.webrtc.idioma.IdiomaVoz
import app.tsukumo.live.webrtc.idioma.idiomaVoz
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.webrtc.DataChannel
import org.mockito.Mockito
import org.webrtc.MediaStreamTrack
import org.webrtc.RtpReceiver
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Lo que se interpreta y se contesta sale del idioma, probado con uno de juguete. */
class IdiomaVozTest {
    private val wake = palabraActivacion(BuildConfig.WAKE_WORD)

    private val juguete = IdiomaVoz(
        codigo = "zz",
        palabrasLlamado = setOf("zum"),
        errorHerramienta = "⟦error⟧",
        sinHerramienta = "⟦sin⟧",
        entendido = "⟦entendido⟧",
        despedida = "⟦despedida⟧",
    )

    @Test
    fun `un idioma conocido no deja registro`() {
        val avisos = mutableListOf<String>()
        assertEquals(IDIOMA_VOZ_ES, idiomaVoz("es") { avisos += it })
        assertTrue(avisos.isEmpty())
    }

    @Test
    fun `un idioma desconocido usa es y lo deja en una linea de registro`() {
        val avisos = mutableListOf<String>()
        assertEquals(IDIOMA_VOZ_ES, idiomaVoz("zz") { avisos += it })
        assertEquals(listOf("idioma de voz desconocido «zz»; se usa es"), avisos)
    }

    @Test
    fun `la compuerta interpreta las palabras de llamado del idioma`() {
        val frase = "bueno ya, zum $wake"
        assertEquals(TranscriptVerdict.LLAMA, classifyTranscript(frase, idioma = juguete))
        assertEquals(TranscriptVerdict.AJENO, classifyTranscript(frase))

        val conJuguete = TrialAudioGate(clockMs = { 0L }, idioma = juguete)
        conJuguete.onUserTranscriptDelta("a", "zum $wake ")
        assertTrue(conJuguete.passed())
        // Los saludos en español no se descartan: cuentan como habla ajena.
        assertEquals(TranscriptVerdict.AJENO, classifyTranscript("oye hola ok", idioma = juguete))
        assertEquals(TranscriptVerdict.INDECISO, classifyTranscript("oye hola ok"))
    }

    @Test(timeout = 12_000)
    fun `la sesion interpreta y contesta en el idioma de su configuracion`() {
        val harness = LiveWebRtcSessionJvmTest()
        val rig = harness.Rig(
            config = harness.baseConfig().copy(idioma = juguete),
            signaling = LiveWebRtcSessionJvmTest.FakeSignaling(usesCore = true, sessionId = " "),
        )
        rig.setup()
        try {
            rig.start()
            assertTrue(rig.awaitRunning())
            val channel = rig.clientChannel
            channel.signalState(DataChannel.State.OPEN)
            channel.deliver("""{"type":"function_call","call_id":"c1","name":"luz","arguments":{}}""")
            harness.waitUntil { channel.sent.any { it.contains("⟦error⟧") } }
            channel.deliver("""{"type":"function_call","call_id":"c2","name":"terminar_conversacion","arguments":{}}""")
            harness.waitUntil { channel.sent.any { it.contains("⟦despedida⟧") } }
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `la compuerta de la sesion usa el idioma de su configuracion`() {
        val harness = LiveWebRtcSessionJvmTest()
        val rig = harness.Rig(
            config = harness.baseConfig().copy(
                idioma = juguete,
                sessionOrigin = SessionOrigin.WAKE_WORD,
                liveDurationMs = 5_000,
            ),
            signaling = LiveWebRtcSessionJvmTest.FakeSignaling(usesCore = true),
        )
        rig.setup()
        try {
            val opened = CountDownLatch(1)
            val receiver = Mockito.mock(RtpReceiver::class.java)
            val remoteTrack = Mockito.mock(MediaStreamTrack::class.java)
            Mockito.`when`(receiver.track()).thenReturn(remoteTrack)
            Mockito.doAnswer {
                if (it.getArgument<Boolean>(0)) opened.countDown()
                true
            }.`when`(remoteTrack).setEnabled(Mockito.anyBoolean())
            rig.start()
            assertTrue(rig.awaitRunning())
            val channel = rig.clientChannel
            channel.signalState(DataChannel.State.OPEN)
            channel.deliver("""{"type":"interaction.connected"}""")
            rig.observerRef.get()!!.onAddTrack(receiver, emptyArray())
            rig.driveOneLiveFrame()
            channel.deliver(
                """{"type":"output.transcript.delta","source":"user","transcript_id":"t1",""" +
                    """"text":"bueno ya, zum $wake "}""",
            )
            assertTrue("la compuerta no abrio la pista", opened.await(3, TimeUnit.SECONDS))
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `el relay de la sesion contesta el error en el idioma de su configuracion`() {
        val harness = LiveWebRtcSessionJvmTest()
        val signaling = LiveWebRtcSessionJvmTest.FakeSignaling(usesCore = true)
        signaling.tool = { error("sin red") }
        val rig = harness.Rig(config = harness.baseConfig().copy(idioma = juguete), signaling = signaling)
        rig.setup()
        try {
            rig.start()
            assertTrue(rig.awaitRunning())
            val channel = rig.clientChannel
            channel.signalState(DataChannel.State.OPEN)
            channel.deliver("""{"type":"function_call","call_id":"c1","name":"luz","arguments":{}}""")
            harness.waitUntil { channel.sent.any { it.contains("⟦error⟧") } }
        } finally {
            rig.close()
        }
    }

    @Test
    fun `los textos en es que ninguna sesion llega a mostrar aqui quedan fijados`() {
        // `entendido` solo se envia con SEND_NOT_ADDRESSED_RESULT, hoy apagado.
        assertEquals("Entendido.", IDIOMA_VOZ_ES.entendido)
        val stub = StubSignalingClient("http://127.0.0.1:8765")
        assertEquals("No tengo esa herramienta.", stub.submitTool("s1", "c1", "luz", "{}").result)
    }

    @Test
    fun `el relay contesta el error en el idioma`() {
        val sent = mutableListOf<String>()
        val relay = ToolRelay({ it.run() }, GeminiDialect.newCodec(), idioma = juguete) { _, _, _, _ ->
            error("sin red")
        }
        relay.handle(LiveToolCall("c1", "luz", "{}", argumentsOk = true)) { sent += it }
        assertTrue(sent.single().contains("⟦error⟧"))
    }

    @Test
    fun `Core sin resultado se contesta en el idioma`() {
        val client = CoreSignalingClient(
            base = URL("https://127.0.0.1:8443"),
            pin = "pin",
            token = "token",
            clientVersion = "0.1.0",
            idioma = juguete,
            quotaText = { "provider_quota" },
        ) { _, _, _, _, _ -> CoreHttpResult(500, "") }
        assertEquals("⟦error⟧", client.submitTool("s1", "c1", "luz", "{}").result)
        assertEquals("⟦error⟧", client.submitTool("s1", "", "luz", "{}").result)
    }
}
