package app.tsukumo.live.webrtc

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * La oferta de [LiveWebRtcSession] salió de la tablet con
 * `offer_ice_candidates=0`: el gathering pasó a COMPLETE y los
 * candidatos host llegaron después. Esta prueba usa la misma
 * configuración ([LiveWebRtcSession.stationRtcConfiguration]) y el
 * mismo armado de oferta ([LocalSdpAssembler.awaitGatheredOffer]).
 */
class IceHostCandidateDeviceTest {
    private var factory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context)
                .setEnableInternalTracer(false)
                .createInitializationOptions(),
        )
    }

    @After
    fun tearDown() {
        runCatching { peerConnection?.close() }
        runCatching { peerConnection?.dispose() }
        peerConnection = null
        runCatching { factory?.dispose() }
        factory = null
    }

    @Test
    fun offerWithProductionRtcConfigIncludesHostCandidate() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val seen = CopyOnWriteArrayList<IceCandidate>()
        val gate = IceGatherGate()
        val pc = createProductionPeerConnection(context, seen, gate)
        peerConnection = pc

        val gatherComplete = gate.beginAttempt(seen)
        val offer = createOfferBlocking(pc, MediaConstraints())
        setLocalDescriptionBlocking(pc, offer)
        val sdp = LocalSdpAssembler.awaitGatheredOffer(
            peerConnection = pc,
            offer = offer,
            gatheringComplete = gatherComplete,
            timeoutMs = 3_000,
            candidates = { seen.toList() },
        )
        val inspection = SdpOfferValidator.inspect(sdp)
        assertTrue(
            "La oferta no cumple ${inspection.requirementGaps(true)}. " +
                "state=${pc.iceGatheringState()} callbacks=${seen.size} " +
                "sdpCandidates=${candidateLines(sdp)} callbackCandidates=${seen.toList()} " +
                "linkAddresses=${linkAddresses(context)}",
            inspection.meetsRequirements(true),
        )
        assertTrue(sdp.contains("a=end-of-candidates"))
        assertFalse(
            sdp.lineSequence().any { line ->
                val trimmed = line.trim()
                trimmed.startsWith("a=ice-options:") && trimmed.contains("trickle")
            },
        )
        assertTrue(candidatesInFirstSection(sdp).isNotEmpty())
    }

    private fun createProductionPeerConnection(
        context: Context,
        seen: CopyOnWriteArrayList<IceCandidate>,
        gate: IceGatherGate,
    ): PeerConnection {
        val factoryBuilder = PeerConnectionFactory.builder()
        factoryBuilder.setVideoEncoderFactory(
            DefaultVideoEncoderFactory(
                /* eglContext = */ null,
                /* enableIntelVp8Encoder = */ true,
                /* enableH264HighProfile = */ true,
            ),
        )
        val created = factoryBuilder.createPeerConnectionFactory()
        factory = created
        val pc = created.createPeerConnection(
            LiveWebRtcSession.stationRtcConfiguration(),
            object : PeerConnection.Observer {
                override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit
                override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) = Unit
                override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) = Unit
                override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
                override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                    gate.onGatheringState(state)
                }

                override fun onIceCandidate(candidate: IceCandidate?) {
                    if (candidate != null) gate.onCandidate(candidate, seen)
                }

                override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
                override fun onAddStream(stream: MediaStream?) = Unit
                override fun onRemoveStream(stream: MediaStream?) = Unit
                override fun onDataChannel(dc: DataChannel?) = Unit
                override fun onRenegotiationNeeded() = Unit
                override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) = Unit
            },
        ) ?: error("No se pudo crear PeerConnection")
        pc.createDataChannel("oai-events", DataChannel.Init())
        pc.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV),
        )
        pc.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY),
        )
        return pc
    }

    private fun createOfferBlocking(pc: PeerConnection, constraints: MediaConstraints): SessionDescription {
        val latch = CountDownLatch(1)
        val sdpRef = AtomicReference<SessionDescription?>()
        val errRef = AtomicReference<String?>()
        pc.createOffer(
            object : SdpObserver {
                override fun onCreateSuccess(sdp: SessionDescription) {
                    sdpRef.set(sdp)
                    latch.countDown()
                }

                override fun onSetSuccess() = Unit
                override fun onCreateFailure(error: String?) {
                    errRef.set(error ?: "createOffer fallo")
                    latch.countDown()
                }

                override fun onSetFailure(error: String?) = Unit
            },
            constraints,
        )
        check(latch.await(10, TimeUnit.SECONDS)) { "Timeout en createOffer" }
        errRef.get()?.let { error("createOffer: $it") }
        return requireNotNull(sdpRef.get())
    }

    private fun setLocalDescriptionBlocking(pc: PeerConnection, sdp: SessionDescription) {
        val latch = CountDownLatch(1)
        val errRef = AtomicReference<String?>()
        pc.setLocalDescription(
            object : SdpObserver {
                override fun onCreateSuccess(sdp: SessionDescription?) = Unit
                override fun onSetSuccess() {
                    latch.countDown()
                }

                override fun onCreateFailure(error: String?) = Unit
                override fun onSetFailure(error: String?) {
                    errRef.set(error ?: "setLocalDescription fallo")
                    latch.countDown()
                }
            },
            sdp,
        )
        check(latch.await(10, TimeUnit.SECONDS)) { "Timeout en setLocalDescription" }
        errRef.get()?.let { error("setLocalDescription: $it") }
    }

    private fun candidateLines(sdp: String): List<String> =
        sdp.lineSequence().map { it.trim() }.filter { it.startsWith("a=candidate:") }.toList()

    private fun candidatesInFirstSection(sdp: String): List<String> {
        val lines = sdp.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val starts = lines.indices.filter { lines[it].startsWith("m=") }
        if (starts.isEmpty()) return emptyList()
        val from = starts[0]
        val to = if (starts.size > 1) starts[1] else lines.size
        return lines.subList(from, to).filter { it.startsWith("a=candidate:") }
    }

    private fun linkAddresses(context: Context): String {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val active = cm.activeNetwork
        val caps = active?.let { cm.getNetworkCapabilities(it) }
        val props = active?.let { cm.getLinkProperties(it) }
        val addresses = props?.linkAddresses?.joinToString(",") { it.address.hostAddress ?: "?" }
            ?: "ninguna"
        val transports = buildList {
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) add("wifi")
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) add("celular")
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) add("ethernet")
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) add("vpn")
        }
        return "red=${transports.ifEmpty { listOf("desconocida") }} addrs=$addresses"
    }
}
