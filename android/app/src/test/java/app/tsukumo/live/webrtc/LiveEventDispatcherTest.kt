package app.tsukumo.live.webrtc

import app.tsukumo.live.webrtc.dialect.LiveCodec
import app.tsukumo.live.webrtc.dialect.LiveDialects
import app.tsukumo.live.webrtc.dialect.LiveEvent
import app.tsukumo.live.webrtc.dialect.LiveMessage
import app.tsukumo.live.webrtc.dialect.LiveRecord
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.Mockito
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Orden, repeticiones y fallos del despacho que la tabla de efectos no distingue. */
class LiveEventDispatcherTest {

    /** Cada prueba entrega en [next] el mensaje ya decodificado. */
    private class Codec : LiveCodec {
        var next = LiveMessage(wireType = "", events = emptyList())

        override fun decode(text: String) = next

        override fun toolResult(call: LiveToolCall, outcome: LiveToolOutcome) = listOf(outcome.result)

        override fun sentResult(payload: String): SentFunctionResult? = null

        override fun cancel(): String? = null
    }

    private val codec = Codec()
    private val scheduler = Mockito.mock(ScheduledExecutorService::class.java)
    private val connectedAtNs = AtomicLong(0L)
    private var nowMs = 0L
    private val idle = ConversationIdlePolicy(clockMs = { nowMs }, idleMs = IDLE_MS)

    private fun dispatcher(
        transcript: () -> SessionTranscript? = { null },
        toolRelay: ToolRelay? = null,
        send: () -> Unit = {},
    ) = LiveEventDispatcher(
        codec = codec,
        profile = LiveDialects.profile(usesCoreCap = true, provider = "gemini"),
        scheduler = scheduler,
        feeder = Mockito.mock(HandoverFeeder::class.java),
        trialPolicy = null,
        idlePolicy = idle,
        trialWiring = null,
        toolRelay = toolRelay,
        eventStats = SessionEventStats(),
        report = SessionReport(),
        transcript = transcript,
        closed = AtomicBoolean(false),
        sessionDone = CountDownLatch(1),
        serverEnded = AtomicBoolean(false),
        closeFailure = AtomicReference(null),
        interactionConnectedAtNs = connectedAtNs,
        sendDataChannelText = { _, _ -> send() },
        closeWith = { _, _ -> },
    )

    private fun toolCall(callId: String, name: String) =
        LiveEvent.ToolCall(LiveToolCall(callId, name, "{}", argumentsOk = true))

    @Test
    fun readySeAtiendeAntesDeEscribirLaTranscripcion() {
        val connectedWhenWriting = mutableListOf<Boolean>()
        codec.next = LiveMessage("", listOf(LiveEvent.Ready), LiveRecord(null, null))

        dispatcher(transcript = { connectedWhenWriting.add(connectedAtNs.get() != 0L); null })
            .onMessage("")

        assertEquals(listOf(true), connectedWhenWriting)
    }

    @Test
    fun dosDespedidasDejanUnSoloSondeo() {
        val dispatcher = dispatcher()
        codec.next = LiveMessage("", listOf(toolCall("c1", GOODBYE_TOOL)))
        dispatcher.onMessage("")
        codec.next = LiveMessage("", listOf(toolCall("c2", GOODBYE_TOOL)))
        dispatcher.onMessage("")

        val polls = Mockito.mockingDetails(scheduler).invocations.count { it.method.name == "schedule" }
        assertEquals(1, polls)
    }

    @Test
    fun siElEnvioLanzaLaHerramientaNoQuedaPendiente() {
        val relay = ToolRelay({ it.run() }, codec) { _, _, _, _ ->
            LiveToolOutcome(isError = false, result = "listo", httpStatus = null)
        }
        codec.next = LiveMessage("", listOf(toolCall("c1", "luz")))
        var sends = 0

        dispatcher(toolRelay = relay, send = { sends++; throw IllegalStateException("canal roto") })
            .onMessage("")

        assertEquals(1, sends)
        assertEquals(ConversationCloseReason.IDLE, idle.idleCloseReason(IDLE_MS))
    }

    @Test
    fun laTranscripcionSeLeeEnCadaUsoYNoAlConstruir() {
        val writer = Mockito.mock(SessionTranscript::class.java)
        var current: SessionTranscript? = null
        val dispatcher = dispatcher(transcript = { current })
        codec.next = LiveMessage(
            wireType = "",
            events = listOf(toolCall("c1", "luz")),
            record = LiveRecord("origen", "s1"),
        )

        current = writer
        dispatcher.onMessage("crudo")
        current = null
        dispatcher.onMessage("crudo")

        Mockito.verify(writer).event("", "origen", "s1", "crudo")
        Mockito.verify(writer).functionCall("luz", "{}")
        Mockito.verifyNoMoreInteractions(writer)
    }

    private companion object {
        const val IDLE_MS = 1_000L
    }
}
