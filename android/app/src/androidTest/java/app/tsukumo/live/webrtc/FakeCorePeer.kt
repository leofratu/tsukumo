package app.tsukumo.live.webrtc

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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Core falso local para pruebas de dispositivo: no habla con la red, ni con
 * Google, ni con Home Assistant.
 *
 * Devuelve un answer real de libwebrtc (loopback). Con [connectPeer] el peer de
 * respuesta se queda vivo y crea el canal que Gemini abre en el servidor; sin
 * él, el peer se cierra antes de volver y la sesión nunca conecta ICE.
 */
internal class FakeCorePeer(
    private val provider: String = "gemini",
    private val maxSeconds: Int = 60,
    private val renewable: Boolean = false,
    private val renewOutcome: () -> RenewOutcome = { RenewOutcome.Unsupported },
    private val connectPeer: Boolean = false,
    /** Label del canal que abre el servidor; null si no abre ninguno. */
    private val serverChannelLabel: String? = null,
    private val onServerChannelOpen: (DataChannel) -> Unit = {},
    /** Canal del cliente ya abierto, para mandarle eventos como Gemini. */
    private val onClientChannelOpen: (DataChannel) -> Unit = {},
    override val usesCoreCap: Boolean = true,
    private val sessionId: String = "live_fake",
    private val answerAudioSendOnly: Boolean = false,
    private val onComplete: (org.json.JSONObject?) -> org.json.JSONObject? = { null },
) : SdpSignalingClient {

    val renewCalls = AtomicInteger()
    val closeCalls = AtomicInteger()
    val toolCalls = AtomicInteger()

    /** Mensajes que la app manda por su canal de cliente. */
    val clientMessages = CopyOnWriteArrayList<String>()

    /** Mensajes que la app manda por el canal del servidor. */
    val serverMessages = CopyOnWriteArrayList<String>()

    val clientChannelOpen = CountDownLatch(1)
    val ignoredChannelClosed = CountDownLatch(1)
    private val ignoredState = AtomicReference<DataChannel.State?>()
    private val held = AtomicReference<HeldPeer?>()
    /** Canales que llegan por onDataChannel, para liberarlos al cerrar. */
    private val receivedChannels = CopyOnWriteArrayList<DataChannel>()

    override fun exchangeOffer(offerSdp: String, metadata: OfferMetadata): OfferExchangeResult {
        val peer = buildPeer(offerSdp)
        return OfferExchangeResult(
            sessionId = sessionId,
            answerSdp = peer.answerSdp,
            maxSeconds = maxSeconds,
            provider = provider,
            renewable = renewable,
        )
    }

    override fun closeLiveSession(sessionId: String) {
        closeCalls.incrementAndGet()
    }

    override fun renewSession(sessionId: String): RenewOutcome {
        renewCalls.incrementAndGet()
        return renewOutcome()
    }

    override fun submitTool(
        sessionId: String,
        callId: String,
        name: String,
        argumentsJson: String,
        userSpoke: Boolean?,
    ): LiveToolOutcome {
        toolCalls.incrementAndGet()
        return LiveToolOutcome(isError = false, result = "ok local", httpStatus = 200)
    }

    fun ignoredState(): DataChannel.State? = ignoredState.get()

    override fun completeSession(sessionId: String, feederStats: org.json.JSONObject?): org.json.JSONObject? {
        return onComplete(feederStats)
    }

    fun sendOnServerChannel(payload: String): Boolean = sendOnServerChannelBytes(payload.toByteArray(StandardCharsets.UTF_8))

    fun sendOnServerChannelBytes(payload: ByteArray): Boolean {
        val channel = held.get()?.serverChannel ?: return false
        return runCatching {
            channel.send(DataChannel.Buffer(ByteBuffer.wrap(payload), true))
        }.getOrDefault(false)
    }

    fun sendOnClientChannel(channel: DataChannel, payload: String): Boolean {
        return runCatching {
            channel.send(DataChannel.Buffer(ByteBuffer.wrap(payload.toByteArray(StandardCharsets.UTF_8)), true))
        }.getOrDefault(false)
    }

    fun closeServerChannel() {
        held.get()?.serverChannel?.let { runCatching { it.close() } }
    }

    fun openServerChannel(label: String): DataChannel? {
        val peer = held.get() ?: return null
        return runCatching { peer.createDataChannel(label) }.getOrNull()
    }

    fun awaitText(lines: List<String>, needle: String, timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (lines.any { it.contains(needle) }) return true
            Thread.sleep(20)
        }
        return lines.any { it.contains(needle) }
    }

    fun close() {
        releaseReceivedChannels()
        held.getAndSet(null)?.close()
    }

    /** Suelta primero los canales entrantes: sus dueños son sus observers. */
    private fun releaseReceivedChannels() {
        for (channel in receivedChannels) {
            runCatching { channel.unregisterObserver() }
            runCatching { channel.dispose() }
        }
        receivedChannels.clear()
    }

    private fun buildPeer(offerSdp: String): HeldPeer {
        val factoryBuilder = PeerConnectionFactory.builder()
        var fakeAdm: org.webrtc.audio.JavaAudioDeviceModule? = null
        if (answerAudioSendOnly) {
            val app = androidx.test.platform.app.InstrumentationRegistry
                .getInstrumentation().targetContext.applicationContext
            val module = org.webrtc.audio.JavaAudioDeviceModule.builder(app)
                .setInputSampleRate(16_000)
                .setOutputSampleRate(16_000)
                .setAudioSource(android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .createAudioDeviceModule()
            module.setAudioRecordEnabled(false)
            module.setSpeakerMute(true)
            fakeAdm = module
            factoryBuilder.setAudioDeviceModule(module)
        }
        val factory = factoryBuilder.createPeerConnectionFactory()
        val candidates = CopyOnWriteArrayList<IceCandidate>()
        val gathered = CountDownLatch(1)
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
                    receivedChannels.add(dc)
                    dc.registerObserver(object : DataChannel.Observer {
                        override fun onBufferedAmountChange(previousAmount: Long) = Unit
                        override fun onStateChange() {
                            if (runCatching { dc.state() }.getOrNull() == DataChannel.State.OPEN) {
                                clientChannelOpen.countDown()
                                onClientChannelOpen(dc)
                            }
                        }
                        override fun onMessage(buffer: DataChannel.Buffer) {
                            clientMessages.add(readBuffer(buffer))
                        }
                    })
                }
                override fun onRenegotiationNeeded() = Unit
                override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) = Unit
            },
        ) ?: error("sin peer de respuesta")
        return try {
            setRemote(pc, SessionDescription(SessionDescription.Type.OFFER, offerSdp))
            var fakeSource: org.webrtc.AudioSource? = null
            var fakeTrack: org.webrtc.AudioTrack? = null
            if (answerAudioSendOnly) {
                fakeSource = factory.createAudioSource(MediaConstraints())
                fakeTrack = factory.createAudioTrack("fake-remote-audio", fakeSource)
                val existing = pc.transceivers.firstOrNull {
                    it.mediaType == org.webrtc.MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO
                }
                val transceiver = existing ?: pc.addTransceiver(
                    org.webrtc.MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                    org.webrtc.RtpTransceiver.RtpTransceiverInit(
                        org.webrtc.RtpTransceiver.RtpTransceiverDirection.SEND_ONLY,
                    ),
                )
                transceiver.sender.setTrack(fakeTrack, false)
                transceiver.setDirection(org.webrtc.RtpTransceiver.RtpTransceiverDirection.SEND_ONLY)
            }
            val releaseFakeAudio: () -> Unit = {
                runCatching { fakeTrack?.setEnabled(false) }
                runCatching { fakeTrack?.dispose() }
                runCatching { fakeSource?.dispose() }
                runCatching { fakeAdm?.release() }
                Unit
            }
            val serverChannel = if (connectPeer && serverChannelLabel != null) {
                val channel = pc.createDataChannel(serverChannelLabel, DataChannel.Init())
                val ignored = !isServerEventsChannel(provider, serverChannelLabel)
                channel.registerObserver(object : DataChannel.Observer {
                    override fun onBufferedAmountChange(previousAmount: Long) = Unit
                    override fun onStateChange() {
                        val state = runCatching { channel.state() }.getOrNull() ?: return
                        if (ignored) {
                            ignoredState.set(state)
                            if (state == DataChannel.State.CLOSED) ignoredChannelClosed.countDown()
                        } else if (state == DataChannel.State.OPEN) {
                            onServerChannelOpen(channel)
                        }
                    }
                    override fun onMessage(buffer: DataChannel.Buffer) {
                        serverMessages.add(readBuffer(buffer))
                    }
                })
                channel
            } else {
                null
            }
            val answer = createAnswer(pc)
            setLocal(pc, answer)
            if (connectPeer) {
                gathered.await(3, TimeUnit.SECONDS)
                val quiet = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200)
                while (System.nanoTime() < quiet) {
                    if (candidates.isNotEmpty()) break
                    Thread.sleep(20)
                }
                val sdp = withCandidates(pc.localDescription?.description ?: answer.description, candidates)
                HeldPeer(factory, pc, serverChannel, sdp, releaseFakeAudio).also { held.set(it) }
            } else {
                releaseFakeAudio()
                runCatching { pc.close() }
                runCatching { pc.dispose() }
                runCatching { factory.dispose() }
                HeldPeer(factory, pc, null, answer.description)
            }
        } catch (error: Throwable) {
            runCatching { pc.close() }
            runCatching { pc.dispose() }
            factory.dispose()
            runCatching { fakeAdm?.release() }
            throw error
        }
    }

    private fun readBuffer(buffer: DataChannel.Buffer): String {
        val bytes = ByteArray(buffer.data.remaining())
        buffer.data.get(bytes)
        return String(bytes, StandardCharsets.UTF_8)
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
        failure.get()?.let { message -> error(message) }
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
        failure.get()?.let { message -> error(message) }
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
        failure.get()?.let { message -> error(message) }
        return requireNotNull(sdp.get())
    }

    private class HeldPeer(
        private val factory: PeerConnectionFactory,
        private val pc: PeerConnection,
        val serverChannel: DataChannel?,
        val answerSdp: String,
        private val releaseFakeAudio: () -> Unit = {},
    ) {
        fun createDataChannel(label: String): DataChannel =
            pc.createDataChannel(label, DataChannel.Init())

        fun close() {
            // El observer se va antes de dispose: liberar en ese orden.
            runCatching { serverChannel?.unregisterObserver() }
            runCatching { serverChannel?.dispose() }
            releaseFakeAudio()
            runCatching { pc.close() }
            runCatching { pc.dispose() }
            runCatching { factory.dispose() }
        }
    }
}
