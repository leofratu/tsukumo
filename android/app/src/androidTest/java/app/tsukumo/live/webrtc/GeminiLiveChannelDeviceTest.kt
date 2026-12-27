package app.tsukumo.live.webrtc

import androidx.test.platform.app.InstrumentationRegistry
import app.tsukumo.live.anillo.PcmRingBuffer
import app.tsukumo.live.webrtc.idioma.IDIOMA_VOZ_ES
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Assume.assumeTrue
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Canal real `events` contra Core en 127.0.0.1 (adb reverse) y un answer
 * loopback. No escribe el enrolamiento de la tablet.
 *
 * Argumentos: core_url, core_pin, core_token.
 */
class GeminiLiveChannelDeviceTest {
    @Test(timeout = 90_000)
    fun eventsChannelRelaysTheToolAndCutsLocally() {
        val args = InstrumentationRegistry.getArguments()
        // Solo corre contra un Core real si se pasan sus argumentos; en la
        // tablet compartida se salta para no usar red ni servicios reales.
        assumeTrue(
            "requiere core_url, core_pin y core_token de un Core real",
            !args.getString("core_url").isNullOrBlank() &&
                !args.getString("core_pin").isNullOrBlank() &&
                !args.getString("core_token").isNullOrBlank(),
        )
        val core = CoreSignalingClient(
            base = java.net.URL(requireArg(args.getString("core_url"), "core_url")),
            pin = requireArg(args.getString("core_pin"), "core_pin"),
            token = requireArg(args.getString("core_token"), "core_token"),
            clientVersion = "device-test",
            idioma = IDIOMA_VOZ_ES,
            quotaText = { "provider_quota" },
        )
        relayTool(core)
        cutAtOneSecondWhileCoreCloseBlocks(core)
    }

    private fun relayTool(core: CoreSignalingClient) {
        val offeredLabel = AtomicReference<String>()
        val peerLabel = AtomicReference<String>()
        val fromClientChannel = CopyOnWriteArrayList<String>()
        val fromServerChannel = CopyOnWriteArrayList<String>()
        val releaseClose = CountDownLatch(1)
        val closeEntered = CountDownLatch(1)
        val closeFinished = CountDownLatch(1)
        val held = AtomicReference<HeldPeer?>()
        val signaling = object : SdpSignalingClient {
            override val usesCoreCap: Boolean = true

            override fun exchangeOffer(offerSdp: String, metadata: OfferMetadata): OfferExchangeResult {
                val created = core.exchangeOffer(offerSdp, metadata)
                assertEquals("gemini", created.provider)
                val peer = holdAnswer(offerSdp, peerLabel, fromClientChannel, fromServerChannel)
                held.set(peer)
                return OfferExchangeResult(
                    created.sessionId,
                    peer.answerSdp,
                    created.maxSeconds,
                    created.provider,
                )
            }

            override fun closeLiveSession(sessionId: String) {
                closeEntered.countDown()
                assertTrue(releaseClose.await(8, TimeUnit.SECONDS))
                core.closeLiveSession(sessionId)
                closeFinished.countDown()
            }

            override fun submitTool(
                sessionId: String,
                callId: String,
                name: String,
                argumentsJson: String,
                userSpoke: Boolean?,
            ) = core.submitTool(sessionId, callId, name, argumentsJson)
        }
        val released = AtomicBoolean(false)
        val running = start(
            signaling,
            baseConfig(
                onDataChannel = { offeredLabel.set(it.label()) },
                onLocalResourcesReleased = { released.set(true) },
            ),
        )
        try {
            assertTrue(
                "no llego el resultado por el canal del servidor: ${running.result()} $fromServerChannel",
                awaitText(fromServerChannel, "\"event_type\":\"function_result\"", 25_000),
            )
            val result = fromServerChannel.first { it.contains("\"event_type\":\"function_result\"") }
            assertTrue(result, result.contains("\"is_error\":false"))
            assertTrue(result, result.contains("Listo, apagué la luz del living."))
            assertTrue(
                "un envio salio por el canal del cliente: $fromClientChannel",
                fromClientChannel.isEmpty(),
            )
            assertEquals("events", offeredLabel.get())
            assertEquals("events", peerLabel.get())
            running.session.close("test")
            assertTrue(
                "el cierre local espero a Core: ${running.result()}",
                running.done.await(5, TimeUnit.SECONDS),
            )
            assertTrue(released.get())
            assertTrue(awaitText(fromServerChannel, "\"event_type\":\"interaction.cancel\"", 3_000))
            assertTrue(closeEntered.await(2, TimeUnit.SECONDS))
            val ended = running.result()
            assertNotNull(ended)
            assertTrue(ended!!.error, ended.ok)
        } finally {
            releaseClose.countDown()
            closeFinished.await(8, TimeUnit.SECONDS)
            held.get()?.close()
            running.stop()
        }
    }

    private fun cutAtOneSecondWhileCoreCloseBlocks(core: CoreSignalingClient) {
        val releaseClose = CountDownLatch(1)
        val closeEntered = CountDownLatch(1)
        val signaling = object : SdpSignalingClient {
            override val usesCoreCap: Boolean = true

            override fun exchangeOffer(offerSdp: String, metadata: OfferMetadata): OfferExchangeResult {
                val created = core.exchangeOffer(offerSdp, metadata)
                assertEquals("gemini", created.provider)
                return OfferExchangeResult(created.sessionId, answerTo(offerSdp), 1, "gemini")
            }

            override fun closeLiveSession(sessionId: String) {
                closeEntered.countDown()
                assertTrue(releaseClose.await(8, TimeUnit.SECONDS))
                core.closeLiveSession(sessionId)
            }
        }
        val running = start(signaling, baseConfig())
        try {
            val started = System.nanoTime()
            assertTrue(
                "max_seconds no corto: ${running.result()}",
                running.done.await(12, TimeUnit.SECONDS),
            )
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            val result = running.result()
            assertNotNull(result)
            assertTrue("$result a los ${elapsedMs}ms", result!!.ok)
            assertFalse(running.states.contains(LiveSessionStateMachine.State.FAILED))
            assertTrue(elapsedMs < 12_000)
            assertEquals(1L, releaseClose.count)
            assertTrue(closeEntered.await(3, TimeUnit.SECONDS))
        } finally {
            releaseClose.countDown()
            running.stop()
        }
    }

    private fun holdAnswer(
        offerSdp: String,
        label: AtomicReference<String>,
        fromClientChannel: CopyOnWriteArrayList<String>,
        fromServerChannel: CopyOnWriteArrayList<String>,
    ): HeldPeer {
        val factory = PeerConnectionFactory.builder().createPeerConnectionFactory()
        val candidates = CopyOnWriteArrayList<IceCandidate>()
        val gathered = CountDownLatch(1)
        val callSent = AtomicBoolean(false)
        val pc = factory.createPeerConnection(
            rtcConfig(),
            object : PeerConnection.Observer {
                override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit
                override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) = Unit
                override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
                override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                    if (state == PeerConnection.IceGatheringState.COMPLETE) gathered.countDown()
                }
                override fun onIceCandidate(candidate: IceCandidate?) {
                    if (candidate != null) candidates.add(candidate)
                }
                override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
                override fun onAddStream(stream: MediaStream?) = Unit
                override fun onRemoveStream(stream: MediaStream?) = Unit
                override fun onDataChannel(dc: DataChannel?) {
                    if (dc == null) return
                    label.set(dc.label())
                    dc.registerObserver(object : DataChannel.Observer {
                        override fun onBufferedAmountChange(previousAmount: Long) = Unit
                        override fun onStateChange() = Unit
                        override fun onMessage(buffer: DataChannel.Buffer) {
                            fromClientChannel.add(readBuffer(buffer))
                        }
                    })
                }
                override fun onRenegotiationNeeded() = Unit
                override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) = Unit
            },
        ) ?: error("sin peer de respuesta")
        return try {
            setRemote(pc, SessionDescription(SessionDescription.Type.OFFER, offerSdp))
            // Fiel a lo medido: el servidor abre su propio canal `events` y
            // manda sus eventos binarios por ahí, no por el del cliente.
            val serverChannel = pc.createDataChannel("events", DataChannel.Init())
            serverChannel.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(previousAmount: Long) = Unit
                override fun onStateChange() {
                    if (runCatching { serverChannel.state() }.getOrNull() == DataChannel.State.OPEN) {
                        sendFunctionCall(serverChannel, callSent)
                    }
                }
                override fun onMessage(buffer: DataChannel.Buffer) {
                    fromServerChannel.add(readBuffer(buffer))
                }
            })
            val answer = createAnswer(pc)
            setLocal(pc, answer)
            gathered.await(3, TimeUnit.SECONDS)
            val quiet = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200)
            while (System.nanoTime() < quiet) {
                if (candidates.isNotEmpty()) break
                Thread.sleep(20)
            }
            val sdp = withCandidates(pc.localDescription?.description ?: answer.description, candidates)
            HeldPeer(factory, pc, sdp)
        } catch (error: Throwable) {
            runCatching { pc.close() }
            runCatching { pc.dispose() }
            factory.dispose()
            throw error
        }
    }

    private fun sendFunctionCall(channel: DataChannel, sent: AtomicBoolean) {
        if (!sent.compareAndSet(false, true)) return
        val payload = """{"event_type":"function_call","call_id":"call_1","name":"luz","arguments":{"area":"living","estado":"off"}}"""
        val bytes = payload.toByteArray(StandardCharsets.UTF_8)
        // Medido: Gemini manda sus eventos como JSON binario.
        channel.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), true))
    }

    private fun readBuffer(buffer: DataChannel.Buffer): String {
        val bytes = ByteArray(buffer.data.remaining())
        buffer.data.get(bytes)
        return String(bytes, StandardCharsets.UTF_8)
    }

    private fun awaitText(lines: List<String>, needle: String, timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (lines.any { it.contains(needle) }) return true
            Thread.sleep(20)
        }
        return lines.any { it.contains(needle) }
    }

    private fun withCandidates(sdp: String, candidates: List<IceCandidate>): String {
        val newline = if (sdp.contains("\r\n")) "\r\n" else "\n"
        val lines = sdp.split(Regex("\\r?\\n")).filter { it.isNotEmpty() }.toMutableList()
        for (candidate in candidates) {
            val body = candidate.sdp.trim().removePrefix("a=").trim()
            if (body.isEmpty()) continue
            val line = if (body.startsWith("candidate:")) "a=$body" else "a=candidate:$body"
            if (lines.none { it.trim() == line }) lines.add(line)
        }
        if (lines.none { it.trim() == "a=end-of-candidates" }) lines.add("a=end-of-candidates")
        return lines.joinToString(newline) + newline
    }

    private fun baseConfig(
        onDataChannel: ((DataChannel) -> Unit)? = null,
        onLocalResourcesReleased: (() -> Unit)? = null,
    ) = LiveWebRtcSession.Config(
        includeVideoTransceiver = false,
        liveDurationMs = null,
        playResponseAudio = false,
        liveProvider = "gemini",
        maxRingDelayMs = 100,
        iceGatherTimeoutMs = 3_000,
        connectTimeoutMs = 15_000,
        sessionOrigin = SessionOrigin.SCREEN,
        onDataChannel = onDataChannel,
        onLocalResourcesReleased = onLocalResourcesReleased,
        idioma = IDIOMA_VOZ_ES,
    )

    private fun start(signaling: SdpSignalingClient, config: LiveWebRtcSession.Config): Running {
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
        }, "gemini-device")
        assertTrue(machine.tryBeginTrigger("test"))
        thread.start()
        return Running(session, states, thread, done, result)
    }

    private fun answerTo(offerSdp: String): String {
        val factory = PeerConnectionFactory.builder().createPeerConnectionFactory()
        try {
            val pc = factory.createPeerConnection(rtcConfig(), emptyObserver()) ?: error("sin peer")
            try {
                setRemote(pc, SessionDescription(SessionDescription.Type.OFFER, offerSdp))
                return createAnswer(pc).description
            } finally {
                runCatching { pc.close() }
                runCatching { pc.dispose() }
            }
        } finally {
            factory.dispose()
        }
    }

    private fun rtcConfig() = PeerConnection.RTCConfiguration(emptyList()).apply {
        sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
    }

    private fun setRemote(pc: PeerConnection, sdp: SessionDescription) {
        val latch = CountDownLatch(1)
        val failure = AtomicReference<String?>()
        pc.setRemoteDescription(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) = Unit
            override fun onSetSuccess() = latch.countDown()
            override fun onCreateFailure(message: String?) = Unit
            override fun onSetFailure(message: String?) {
                failure.set(message ?: "setRemote")
                latch.countDown()
            }
        }, sdp)
        check(latch.await(5, TimeUnit.SECONDS)) { "timeout setRemote" }
        failure.get()?.let { message -> kotlin.error(message) }
    }

    private fun setLocal(pc: PeerConnection, sdp: SessionDescription) {
        val latch = CountDownLatch(1)
        val failure = AtomicReference<String?>()
        pc.setLocalDescription(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) = Unit
            override fun onSetSuccess() = latch.countDown()
            override fun onCreateFailure(message: String?) = Unit
            override fun onSetFailure(message: String?) {
                failure.set(message ?: "setLocal")
                latch.countDown()
            }
        }, sdp)
        check(latch.await(5, TimeUnit.SECONDS)) { "timeout setLocal" }
        failure.get()?.let { message -> kotlin.error(message) }
    }

    private fun createAnswer(pc: PeerConnection): SessionDescription {
        val latch = CountDownLatch(1)
        val sdp = AtomicReference<SessionDescription?>()
        val failure = AtomicReference<String?>()
        pc.createAnswer(object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription) {
                sdp.set(description)
                latch.countDown()
            }
            override fun onSetSuccess() = Unit
            override fun onCreateFailure(message: String?) {
                failure.set(message ?: "createAnswer")
                latch.countDown()
            }
            override fun onSetFailure(message: String?) = Unit
        }, MediaConstraints())
        check(latch.await(5, TimeUnit.SECONDS)) { "timeout createAnswer" }
        failure.get()?.let { message -> kotlin.error(message) }
        return requireNotNull(sdp.get())
    }

    private fun emptyObserver() = object : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) = Unit
        override fun onIceCandidate(candidate: IceCandidate?) = Unit
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
        override fun onAddStream(stream: MediaStream?) = Unit
        override fun onRemoveStream(stream: MediaStream?) = Unit
        override fun onDataChannel(channel: DataChannel?) = Unit
        override fun onRenegotiationNeeded() = Unit
        override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) = Unit
    }

    private fun requireArg(value: String?, name: String): String {
        if (value.isNullOrBlank()) error("falta $name")
        return value
    }

    private class HeldPeer(
        private val factory: PeerConnectionFactory,
        private val pc: PeerConnection,
        val answerSdp: String,
    ) {
        fun close() {
            runCatching { pc.close() }
            runCatching { pc.dispose() }
            runCatching { factory.dispose() }
        }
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
