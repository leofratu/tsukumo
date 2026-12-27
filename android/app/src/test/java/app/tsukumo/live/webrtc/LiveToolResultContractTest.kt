package app.tsukumo.live.webrtc

import app.tsukumo.live.webrtc.dialect.LiveCodec
import app.tsukumo.live.webrtc.dialect.LiveDialects
import app.tsukumo.live.webrtc.dialect.LiveEvent
import app.tsukumo.live.webrtc.dialect.LiveMessage
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.Mockito
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** La sesión hace una cosa por cada mensaje que devuelve `LiveCodec.toolResult`. */
class LiveToolResultContractTest {

    private class Codec(private val results: List<String>) : LiveCodec {
        override fun decode(text: String) = LiveMessage(
            wireType = "",
            events = listOf(LiveEvent.ToolCall(LiveToolCall("c1", "luz", "{}", argumentsOk = true))),
        )

        override fun toolResult(call: LiveToolCall, outcome: LiveToolOutcome) = results

        override fun sentResult(payload: String): SentFunctionResult? = null

        override fun cancel(): String? = null
    }

    private val call = LiveToolCall("c1", "luz", "{}", argumentsOk = true)

    private fun relayed(results: List<String>): List<String> {
        val sent = mutableListOf<String>()
        ToolRelay({ it.run() }, Codec(results)) { _, _, _, _ ->
            LiveToolOutcome(isError = false, result = "listo", httpStatus = null)
        }.handle(call) { sent += it }
        return sent
    }

    @Test
    fun elRelayEnviaUnaVezPorMensajeYEnOrden() {
        assertEquals(emptyList<String>(), relayed(emptyList()))
        assertEquals(listOf("uno", "dos"), relayed(listOf("uno", "dos")))
    }

    private var nowMs = 0L
    private val idle = ConversationIdlePolicy(clockMs = { nowMs }, idleMs = IDLE_MS)

    /** Entrega una llamada a `luz`; [onSend] corre dentro de cada envío. */
    private fun dispatch(results: List<String>, onSend: () -> Unit = {}) {
        val codec = Codec(results)
        val relay = ToolRelay({ it.run() }, codec) { _, _, _, _ ->
            LiveToolOutcome(isError = false, result = "listo", httpStatus = null)
        }
        LiveEventDispatcher(
            codec = codec,
            profile = LiveDialects.profile(usesCoreCap = true, provider = "gemini"),
            scheduler = Mockito.mock(ScheduledExecutorService::class.java),
            feeder = Mockito.mock(HandoverFeeder::class.java),
            trialPolicy = null,
            idlePolicy = idle,
            trialWiring = null,
            toolRelay = relay,
            eventStats = SessionEventStats(),
            report = SessionReport(),
            transcript = { null },
            closed = AtomicBoolean(false),
            sessionDone = CountDownLatch(1),
            serverEnded = AtomicBoolean(false),
            closeFailure = AtomicReference(null),
            interactionConnectedAtNs = AtomicLong(0L),
            sendDataChannelText = { _, _ -> onSend() },
            closeWith = { _, _ -> },
        ).onMessage("")
    }

    @Test
    fun sinMensajesLaHerramientaQuedaPendienteHastaSuTope() {
        dispatch(emptyList())

        assertEquals(null, idle.idleCloseReason(ConversationIdlePolicy.DEFAULT_TOOL_CAP_MS - 1))
        assertEquals(
            ConversationCloseReason.IDLE,
            idle.idleCloseReason(ConversationIdlePolicy.DEFAULT_TOOL_CAP_MS),
        )
    }

    @Test
    fun conVariosMensajesLaHerramientaTerminaTrasElPrimero() {
        val atEachSend = mutableListOf<ConversationCloseReason?>()

        dispatch(listOf("uno", "dos")) { atEachSend += idle.idleCloseReason(nowMs + IDLE_MS) }

        assertEquals(listOf(null, ConversationCloseReason.IDLE), atEachSend)
    }

    private companion object {
        const val IDLE_MS = 1_000L
    }
}
