package app.tsukumo.live.webrtc

import androidx.test.platform.app.InstrumentationRegistry
import app.tsukumo.live.anillo.PcmRingBuffer
import app.tsukumo.live.webrtc.dialect.LiveEvent
import app.tsukumo.live.webrtc.dialect.Phase
import app.tsukumo.live.webrtc.dialect.Speaker
import app.tsukumo.live.webrtc.idioma.IDIOMA_VOZ_ES
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.webrtc.DataChannel
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Renovación, despedida y canal del servidor con otra etiqueta, con el par
 * WebRTC simulado en loopback y un Core falso local. Sin red real, sin Google
 * y sin Home Assistant.
 *
 * El silencio de la sesión no se puede acortar desde aquí: [ConversationIdlePolicy]
 * se instancia con su reloj real y [ConversationIdlePolicy.DEFAULT_IDLE_MS] fijo
 * en [LiveWebRtcSession], así que no se espera el minuto real; solo se corre la
 * política con un reloj inyectado.
 */
class ConversationSessionDeviceTest {
    /** Envios que Gemini no pudo entregar: la prueba debe fallar por esto. */
    private val sendFailures = CopyOnWriteArrayList<String>()

    @Test(timeout = 30_000)
    fun renewalKeepsTheSessionAlivePastTheOriginalDeadline() {
        val core = FakeCorePeer(
            maxSeconds = 2,
            renewable = true,
            renewOutcome = { RenewOutcome.Extended(6) },
        )
        val running = start(core)
        try {
            assertTrue(
                "Core no recibio la renovacion: ${running.result()}",
                awaitInt(core.renewCalls, 1, 5_000),
            )
            // Renueva a la mitad del tramo de 2 s (~1 s): 1.4 s despues ya paso
            // el vencimiento original, pero el renovado sigue vigente hasta 6 s.
            Thread.sleep(1_400)
            assertTrue(
                "la sesion no siguio viva tras el plazo original: ${running.result()}",
                running.done.count == 1L,
            )
            assertFalse(running.states.contains(LiveSessionStateMachine.State.FAILED))
            running.session.close("fin del test")
            assertTrue(running.done.await(5, TimeUnit.SECONDS))
            val result = running.result()
            assertNotNull(result)
            assertTrue(result!!.error, result.ok)
            assertFalse(running.states.contains(LiveSessionStateMachine.State.FAILED))
            assertTrue(result.report.getBoolean("renewable"))
            assertEquals(1, result.report.optInt("renewal_count", 0))
            assertEquals(6, result.report.optInt("max_seconds", 0))
        } finally {
            core.close()
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun refusedRenewalEndsOnceWithoutFailure() {
        val core = FakeCorePeer(
            maxSeconds = 2,
            renewable = true,
            renewOutcome = { RenewOutcome.Budget },
        )
        val running = start(core)
        try {
            assertTrue(
                "Core no recibio la renovacion: ${running.result()}",
                awaitInt(core.renewCalls, 1, 5_000),
            )
            assertTrue(
                "la sesion no cerro al vencer sin renovacion: ${running.result()}",
                running.done.await(8, TimeUnit.SECONDS),
            )
            val result = running.result()
            assertNotNull(result)
            assertTrue(result!!.error, result.ok)
            assertFalse(running.states.contains(LiveSessionStateMachine.State.FAILED))
            assertEquals("budget", result.report.optString("close_reason"))
            assertTrue(
                "Core no recibio el cierre unico: ${core.closeCalls.get()}",
                awaitInt(core.closeCalls, 1, 3_000),
            )
            Thread.sleep(1_200)
            assertEquals("el cierre de Core se repitio", 1, core.closeCalls.get())
            assertEquals("la renovacion se reintento tras el 402", 1, core.renewCalls.get())
        } finally {
            core.close()
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun goodbyeCallRepliesOnTheServerChannelAndCloses() {
        val core = FakeCorePeer(
            maxSeconds = 30,
            connectPeer = true,
            serverChannelLabel = "events",
            onServerChannelOpen = { channel ->
                sendJson(channel, goodbyeCall("bye_1"))
            },
        )
        val running = start(core)
        try {
            assertTrue(
                "no llego el function_result por el canal del servidor: ${running.result()} ${core.serverMessages}",
                core.awaitText(core.serverMessages, "\"event_type\":\"function_result\"", 20_000),
            )
            val reply = core.serverMessages.first { it.contains("\"event_type\":\"function_result\"") }
            assertTrue(reply, reply.contains("\"is_error\":false"))
            assertTrue(reply, reply.contains("\"name\":\"terminar_conversacion\""))
            assertTrue(reply, reply.contains("Hasta luego."))
            assertTrue(
                "la despedida no cerro dentro del tope: ${running.result()}",
                running.done.await(12, TimeUnit.SECONDS),
            )
            val result = running.result()
            assertNotNull(result)
            assertTrue(result!!.error, result.ok)
            assertFalse(running.states.contains(LiveSessionStateMachine.State.FAILED))
            assertEquals("goodbye", result.report.optString("close_reason"))
            assertTrue(result.report.optInt("function_result_sent", 0) >= 1)
            assertTrue(
                "Core no recibio el cierre: ${core.closeCalls.get()}",
                awaitInt(core.closeCalls, 1, 3_000),
            )
        } finally {
            core.close()
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun otherLabelServerChannelIsIgnoredAndTheSessionSurvives() {
        val core = FakeCorePeer(
            maxSeconds = 30,
            connectPeer = true,
            serverChannelLabel = "otro",
        )
        val running = start(core)
        try {
            assertTrue(
                "la sesion no conecto: ${running.states} ${running.result()}",
                core.clientChannelOpen.await(15, TimeUnit.SECONDS),
            )
            assertTrue(
                "el canal con otra etiqueta no se libero en el callback: ${core.ignoredState()}",
                core.ignoredChannelClosed.await(8, TimeUnit.SECONDS),
            )
            assertEquals(DataChannel.State.CLOSED, core.ignoredState())
            Thread.sleep(800)
            assertFalse(running.states.contains(LiveSessionStateMachine.State.FAILED))
            assertTrue(
                "la sesion se tumbo al ignorar el canal: ${running.result()}",
                running.done.count == 1L,
            )
            running.session.close("fin del test")
            assertTrue(running.done.await(5, TimeUnit.SECONDS))
            val result = running.result()
            assertNotNull(result)
            assertTrue(result!!.error, result.ok)
            assertFalse(running.states.contains(LiveSessionStateMachine.State.FAILED))
        } finally {
            core.close()
            running.stop()
        }
    }

    @Test(timeout = 45_000)
    fun keywordSessionEndsNotAddressedInSilenceAndReleasesTheMicrophone() {
        val released = java.util.concurrent.atomic.AtomicBoolean(false)
        val core = FakeCorePeer(
            maxSeconds = 30,
            connectPeer = true,
            serverChannelLabel = "events",
            // Gemini manda sus eventos por el canal que abre el servidor, no
            // por el del cliente. Sin `interaction.connected` el vaciado del
            // anillo no arranca; con el, la prueba corre con plazos cortos.
            onServerChannelOpen = { channel ->
                sendJson(channel, """{"event_type":"interaction.connected"}""")
            },
        )
        val running = start(
            core,
            baseConfig(
                sessionOrigin = SessionOrigin.WAKE_WORD,
                trialMs = 700,
                trialHardCapMs = 1_200,
                onLocalResourcesReleased = { released.set(true) },
            ),
        )
        try {
            val closed = running.done.await(20, TimeUnit.SECONDS)
            assertTrue(
                "no se pudo enviar por el canal del servidor: $sendFailures",
                sendFailures.isEmpty(),
            )
            assertTrue(
                "la sesion no cerro sola por no dirigidos: ${running.result()} ${core.closeCalls.get()}",
                closed,
            )
            val result = running.result()
            assertNotNull(result)
            assertTrue("el cierre mudo no debe ser error: ${result!!.error}", result.ok)
            assertFalse(running.states.contains(LiveSessionStateMachine.State.FAILED))
            assertEquals("not_addressed", result.report.optString("close_reason"))
            assertTrue("no llego interaction.connected", result.report.has("interaction_connected_ms"))
            assertTrue("el microfono no se libero", released.get())
            assertTrue("Core no recibio el cierre", awaitInt(core.closeCalls, 1, 3_000))
        } finally {
            core.close()
            running.stop()
        }
    }

    @Test(timeout = 45_000)
    fun notAddressedToolIsLocalAndTheTrialStillClosesInSilence() {
        val core = FakeCorePeer(
            maxSeconds = 30,
            connectPeer = true,
            serverChannelLabel = "events",
            onServerChannelOpen = { channel ->
                sendJson(channel, """{"event_type":"interaction.connected"}""")
                Thread {
                    Thread.sleep(300)
                    sendJson(
                        channel,
                        """{"event_type":"function_call","call_id":"n1","name":"no_es_para_mi","arguments":{}}""",
                    )
                }.start()
            },
        )
        val running = start(
            core,
            baseConfig(
                sessionOrigin = SessionOrigin.WAKE_WORD,
                trialMs = 900,
                trialHardCapMs = 1_500,
            ),
        )
        try {
            val closed = running.done.await(20, TimeUnit.SECONDS)
            assertTrue(
                "no se pudo enviar por el canal del servidor: $sendFailures",
                sendFailures.isEmpty(),
            )
            assertTrue(
                "la prueba no cerro tras la llamada de audio ajeno: ${running.result()}",
                closed,
            )
            val result = running.result()
            assertNotNull(result)
            assertTrue(result!!.error, result.ok)
            assertEquals("not_addressed", result.report.optString("close_reason"))
            assertEquals(1, result.report.optInt("not_addressed_tool_received", 0))
            assertEquals("se contesto la llamada local", 0, result.report.optInt("function_result_sent", 0))
            assertEquals("la llamada local fue a /tool", 0, core.toolCalls.get())
            assertTrue(
                "la app contesto no_es_para_mi: ${core.clientMessages}",
                core.clientMessages.none { it.contains("function_result") },
            )
        } finally {
            core.close()
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun idlePolicyClosesOnTheInjectedClock() {
        var now = 0L
        val policy = ConversationIdlePolicy(
            clockMs = { now },
            idleMs = 1_000,
            audioStreamCapMs = 5_000,
            toolCapMs = 5_000,
        )
        policy.onConnected()
        now = 900
        assertNull("el silencio cerro antes de la ventana", policy.idleCloseReason())
        policy.onEvent(LiveEvent.Transcript(Speaker.USER, Phase.OTHER, id = null, text = null))
        now = 1_500
        assertNull("la actividad del usuario no reinicio el silencio", policy.idleCloseReason())
        policy.onToolCall("call_1")
        now = 2_400
        assertNull("una herramienta pendiente no retuvo la sesion", policy.idleCloseReason())
        policy.onToolResult("call_1")
        now = 3_600
        assertEquals(
            ConversationCloseReason.IDLE,
            policy.idleCloseReason(),
        )
    }

    @Test(timeout = 30_000)
    fun trialPolicyClosesNotAddressedOnTheInjectedClock() {
        var now = 0L
        val policy = ConversationTrialPolicy(clockMs = { now })
        policy.onDrained()
        policy.onConnected()
        now = ConversationTrialPolicy.DEFAULT_TRIAL_MS - 1
        assertNull("la prueba cerro antes de los 15 s", policy.closeReason())
        now = ConversationTrialPolicy.DEFAULT_TRIAL_MS
        assertEquals(ConversationCloseReason.NOT_ADDRESSED, policy.closeReason())

        val answered = ConversationTrialPolicy(clockMs = { now })
        answered.onDrained()
        answered.onConnected()
        answered.onEvent(LiveEvent.AudioStart(streamId = null))
        now += ConversationTrialPolicy.DEFAULT_HARD_CAP_MS
        assertTrue("output.audio.start no dio la prueba por pasada", answered.passed())
        assertNull(answered.closeReason())
    }

    private fun goodbyeCall(callId: String): String =
        """{"event_type":"function_call","call_id":"$callId","name":"terminar_conversacion","arguments":{}}"""

    private fun sendJson(channel: DataChannel, payload: String) {
        val sent = runCatching {
            channel.send(
                DataChannel.Buffer(
                    ByteBuffer.wrap(payload.toByteArray(StandardCharsets.UTF_8)),
                    true,
                ),
            )
        }.getOrDefault(false)
        if (!sent) sendFailures.add(payload)
    }

    private fun awaitInt(value: java.util.concurrent.atomic.AtomicInteger, target: Int, timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (value.get() >= target) return true
            Thread.sleep(20)
        }
        return value.get() >= target
    }

    private fun baseConfig(
        onDataChannel: ((DataChannel) -> Unit)? = null,
        onLocalResourcesReleased: (() -> Unit)? = null,
        sessionOrigin: SessionOrigin = SessionOrigin.SCREEN,
        trialMs: Long = 15_000,
        trialHardCapMs: Long = 25_000,
    ) = LiveWebRtcSession.Config(
        includeVideoTransceiver = false,
        liveDurationMs = null,
        playResponseAudio = false,
        liveProvider = "gemini",
        maxRingDelayMs = 100,
        iceGatherTimeoutMs = 2_000,
        connectTimeoutMs = 8_000,
        sessionOrigin = sessionOrigin,
        trialMs = trialMs,
        trialHardCapMs = trialHardCapMs,
        onDataChannel = onDataChannel,
        onLocalResourcesReleased = onLocalResourcesReleased,
        idioma = IDIOMA_VOZ_ES,
    )

    private fun start(
        signaling: SdpSignalingClient,
        config: LiveWebRtcSession.Config = baseConfig(),
    ): Running {
        val states = CopyOnWriteArrayList<LiveSessionStateMachine.State>()
        val machine = LiveSessionStateMachine { states.add(it.to) }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val session = LiveWebRtcSession(
            context = context,
            config = config,
            frameSource = PcmRingFrameSource.fromOldest(PcmRingBuffer(3_200)),
            signalingClient = signaling,
            stateMachine = machine,
            onStopDetector = {},
            onStatus = {},
        )
        val done = CountDownLatch(1)
        val result = AtomicReference<LiveWebRtcSession.SessionResult>()
        val thread = Thread({
            try {
                result.set(session.run())
            } finally {
                done.countDown()
            }
        }, "conversation-test")
        assertTrue(machine.tryBeginTrigger("test"))
        thread.start()
        return Running(session, states, thread, done, result)
    }

    private class Running(
        val session: LiveWebRtcSession,
        val states: CopyOnWriteArrayList<LiveSessionStateMachine.State>,
        private val thread: Thread,
        val done: CountDownLatch,
        private val result: AtomicReference<LiveWebRtcSession.SessionResult>,
    ) {
        fun result(): LiveWebRtcSession.SessionResult? = result.get()

        fun stop() {
            session.close("fin del test")
            thread.join(10_000)
        }
    }
}
