package app.tsukumo.live.webrtc

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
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
import java.util.concurrent.atomic.AtomicReference

/**
 * `DataChannel.state()` después de `dispose()` lanza en el SDK real.
 * [DataChannelGuard.retire] quita el observador y para el ejecutor antes,
 * y un `send` posterior no vuelve a tocar el canal.
 */
class DataChannelRetireDeviceTest {
    private var factory: PeerConnectionFactory? = null
    private var peer: PeerConnection? = null

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context)
                .setEnableInternalTracer(false)
                .createInitializationOptions(),
        )
        factory = PeerConnectionFactory.builder().createPeerConnectionFactory()
    }

    @After
    fun tearDown() {
        runCatching { peer?.close() }
        runCatching { peer?.dispose() }
        peer = null
        runCatching { factory?.dispose() }
        factory = null
    }

    @Test
    fun sendAfterRetireDoesNotTouchTheDisposedChannel() {
        val pc = factory!!.createPeerConnection(
            PeerConnection.RTCConfiguration(emptyList()).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            },
            emptyObserver(),
        ) ?: error("sin peer")
        peer = pc
        val channel = pc.createDataChannel("events", DataChannel.Init())
        channel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) = Unit
            override fun onStateChange() = Unit
            override fun onMessage(buffer: DataChannel.Buffer) = Unit
        })
        val guard = DataChannelGuard()
        guard.attach(channel)
        var stopped = false
        guard.retire { stopped = true }
        assertTrue(stopped)
        guard.send("""{"event_type":"interaction.cancel"}""")
        val state = runCatching { channel.state() }
        assertTrue(state.exceptionOrNull()?.javaClass?.name, state.isFailure)
    }

    @Test
    fun retireReleasesTheClientAndTheServerChannels() {
        val pc = factory!!.createPeerConnection(
            PeerConnection.RTCConfiguration(emptyList()).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            },
            emptyObserver(),
        ) ?: error("sin peer")
        peer = pc
        val client = pc.createDataChannel("events", DataChannel.Init())
        val server = pc.createDataChannel("events", DataChannel.Init())
        val guard = DataChannelGuard()
        guard.attach(client)
        guard.attach(DataChannelGuard.Role.SERVER, server)
        var stopped = false
        guard.retire { stopped = true }
        assertTrue(stopped)
        val clientState = runCatching { client.state() }
        val serverState = runCatching { server.state() }
        assertTrue("canal del cliente: $clientState", clientState.isFailure)
        assertTrue("canal del servidor: $serverState", serverState.isFailure)
        guard.send("""{"event_type":"interaction.cancel"}""")
    }

    @Test(timeout = 60_000)
    fun concurrentSendsWhileTheRemoteClosesTheChannel() {
        val shared = factory!!
        repeat(5) { round ->
            val a = createNode(shared)
            val b = createNode(shared)
            val localChannel = a.pc.createDataChannel("events", DataChannel.Init())
            val localOpen = CountDownLatch(1)
            val localClosed = CountDownLatch(1)
            localChannel.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(previousAmount: Long) = Unit
                override fun onStateChange() {
                    val st = runCatching { localChannel.state() }.getOrNull()
                    if (st == DataChannel.State.OPEN) localOpen.countDown()
                    if (st == DataChannel.State.CLOSED) localClosed.countDown()
                }
                override fun onMessage(buffer: DataChannel.Buffer) = Unit
            })
            try {
                connect(a, b)
                assertTrue("ronda $round: el canal local no abrio", localOpen.await(8, TimeUnit.SECONDS))
                assertTrue("ronda $round: el canal remoto no llego", b.channelArrived.await(5, TimeUnit.SECONDS))
                assertTrue("ronda $round: el canal remoto no abrio", b.channelOpen.await(5, TimeUnit.SECONDS))
                val remote = b.remoteChannel.get() ?: error("sin canal remoto")
                val guard = DataChannelGuard()
                guard.attach(localChannel)
                val workers = 4
                val start = CountDownLatch(1)
                val done = CountDownLatch(workers)
                val failure = AtomicReference<Throwable?>(null)
                repeat(workers) { index ->
                    Thread({
                        try {
                            start.await(5, TimeUnit.SECONDS)
                            repeat(500) { n ->
                                guard.send("""{"event_type":"function_result","call_id":"r${round}_${index}_$n"}""")
                            }
                        } catch (t: Throwable) {
                            failure.compareAndSet(null, t)
                        } finally {
                            done.countDown()
                        }
                    }, "send-$round-$index").start()
                }
                start.countDown()
                remote.close()
                assertTrue("ronda $round: el canal local no cerro", localClosed.await(8, TimeUnit.SECONDS))
                assertTrue("ronda $round: envios colgados", done.await(8, TimeUnit.SECONDS))
                assertNull(failure.get())
                guard.retire {}
                assertTrue("ronda $round: el remoto no cerro", b.channelClosed.await(5, TimeUnit.SECONDS))
            } finally {
                runCatching { a.pc.close() }
                runCatching { a.pc.dispose() }
                runCatching { b.pc.close() }
                runCatching { b.pc.dispose() }
            }
        }
    }

    @Test(timeout = 30_000)
    fun sendsCompleteWhileTheOpenStateIsBeingNoted() {
        val shared = factory!!
        val a = createNode(shared)
        val b = createNode(shared)
        val localChannel = a.pc.createDataChannel("events", DataChannel.Init())
        val localOpen = CountDownLatch(1)
        // El aviso llega desde `onStateChange`, que WebRTC entrega en el hilo
        // de senalizacion real, no desde un hilo Java de la prueba. Este
        // escenario solo cambia de estado una vez por canal, asi que comprueba
        // que los envios terminan con el aviso en curso y que el callback no
        // se bloquea; no satura [DataChannelGuard.noteOpen] como haria un
        // hilo propio.
        val guard = DataChannelGuard()
        localChannel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) = Unit
            override fun onStateChange() {
                val state = runCatching { localChannel.state() }.getOrNull()
                guard.noteOpen(DataChannelGuard.Role.CLIENT, state == DataChannel.State.OPEN)
                if (state == DataChannel.State.OPEN) localOpen.countDown()
            }
            override fun onMessage(buffer: DataChannel.Buffer) = Unit
        })
        try {
            connect(a, b)
            assertTrue(localOpen.await(8, TimeUnit.SECONDS))
            assertTrue(b.channelArrived.await(5, TimeUnit.SECONDS))
            guard.attach(localChannel)
            val sends = 200
            val done = CountDownLatch(sends)
            repeat(sends) { n ->
                guard.send("""{"event_type":"function_result","call_id":"n$n"}""") { done.countDown() }
            }
            assertTrue("los envios se colgaron con state() en juego", done.await(15, TimeUnit.SECONDS))
            guard.retire {}
        } finally {
            runCatching { a.pc.close() }
            runCatching { a.pc.dispose() }
            runCatching { b.pc.close() }
            runCatching { b.pc.dispose() }
        }
    }

    @Test(timeout = 30_000)
    fun localCloseDeliversTheCancelToTheRemoteChannel() {
        val shared = factory!!
        val a = createNode(shared)
        val b = createNode(shared)
        val localChannel = a.pc.createDataChannel("events", DataChannel.Init())
        val localOpen = CountDownLatch(1)
        localChannel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) = Unit
            override fun onStateChange() {
                if (runCatching { localChannel.state() }.getOrNull() == DataChannel.State.OPEN) {
                    localOpen.countDown()
                }
            }
            override fun onMessage(buffer: DataChannel.Buffer) = Unit
        })
        try {
            connect(a, b)
            assertTrue(localOpen.await(8, TimeUnit.SECONDS))
            assertTrue(b.channelArrived.await(5, TimeUnit.SECONDS))
            val guard = DataChannelGuard()
            guard.attach(localChannel)
            guard.send(interactionCancelEvent())
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < deadline &&
                b.messages.none { it.contains("\"event_type\":\"interaction.cancel\"") }
            ) {
                Thread.sleep(20)
            }
            assertTrue(
                "el cancel no llego al otro extremo: ${b.messages}",
                b.messages.any { it.contains("\"event_type\":\"interaction.cancel\"") },
            )
            guard.retire {}
        } finally {
            runCatching { a.pc.close() }
            runCatching { a.pc.dispose() }
            runCatching { b.pc.close() }
            runCatching { b.pc.dispose() }
        }
    }

    private class PeerNode(
        val pc: PeerConnection,
        val candidates: CopyOnWriteArrayList<IceCandidate>,
        val gathered: CountDownLatch,
        val remoteChannel: AtomicReference<DataChannel?>,
        val channelArrived: CountDownLatch,
        val channelOpen: CountDownLatch,
        val channelClosed: CountDownLatch,
        val messages: CopyOnWriteArrayList<String>,
    )

    private fun createNode(factory: PeerConnectionFactory): PeerNode {
        val candidates = CopyOnWriteArrayList<IceCandidate>()
        val gathered = CountDownLatch(1)
        val remoteChannel = AtomicReference<DataChannel?>(null)
        val channelArrived = CountDownLatch(1)
        val channelOpen = CountDownLatch(1)
        val channelClosed = CountDownLatch(1)
        val messages = CopyOnWriteArrayList<String>()
        val pc = factory.createPeerConnection(
            PeerConnection.RTCConfiguration(emptyList()).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            },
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
                override fun onDataChannel(channel: DataChannel?) {
                    if (channel == null) return
                    remoteChannel.set(channel)
                    channelArrived.countDown()
                    channel.registerObserver(object : DataChannel.Observer {
                        override fun onBufferedAmountChange(previousAmount: Long) = Unit
                        override fun onStateChange() {
                            val st = runCatching { channel.state() }.getOrNull()
                            if (st == DataChannel.State.OPEN) channelOpen.countDown()
                            if (st == DataChannel.State.CLOSED) channelClosed.countDown()
                        }
                        override fun onMessage(buffer: DataChannel.Buffer) {
                            messages.add(readBuffer(buffer))
                        }
                    })
                }
                override fun onRenegotiationNeeded() = Unit
                override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) = Unit
            },
        ) ?: error("sin peer")
        return PeerNode(
            pc,
            candidates,
            gathered,
            remoteChannel,
            channelArrived,
            channelOpen,
            channelClosed,
            messages,
        )
    }

    private fun connect(offerer: PeerNode, answerer: PeerNode) {
        val offer = createOffer(offerer.pc)
        setLocal(offerer.pc, offer)
        expectGathered(offerer)
        val offerSdp = withCandidates(offerer.pc.localDescription?.description ?: offer.description, offerer.candidates)
        setRemote(answerer.pc, SessionDescription(SessionDescription.Type.OFFER, offerSdp))
        val answer = createAnswer(answerer.pc)
        setLocal(answerer.pc, answer)
        expectGathered(answerer)
        val answerSdp = withCandidates(answerer.pc.localDescription?.description ?: answer.description, answerer.candidates)
        setRemote(offerer.pc, SessionDescription(SessionDescription.Type.ANSWER, answerSdp))
    }

    private fun expectGathered(node: PeerNode) {
        check(node.gathered.await(5, TimeUnit.SECONDS)) { "ICE no completo" }
        val quiet = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(150)
        while (System.nanoTime() < quiet && node.candidates.isEmpty()) {
            Thread.sleep(20)
        }
    }

    private fun createOffer(pc: PeerConnection): SessionDescription {
        val latch = CountDownLatch(1)
        val sdp = AtomicReference<SessionDescription?>()
        val failure = AtomicReference<String?>()
        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription) {
                sdp.set(description)
                latch.countDown()
            }
            override fun onSetSuccess() = Unit
            override fun onCreateFailure(message: String?) {
                failure.set(message ?: "createOffer")
                latch.countDown()
            }
            override fun onSetFailure(message: String?) = Unit
        }, MediaConstraints())
        check(latch.await(5, TimeUnit.SECONDS)) { "timeout createOffer" }
        failure.get()?.let { error(it) }
        return requireNotNull(sdp.get())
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
        failure.get()?.let { error(it) }
        return requireNotNull(sdp.get())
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
        failure.get()?.let { error(it) }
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
        failure.get()?.let { error(it) }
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
}
