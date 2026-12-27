package app.tsukumo.live.webrtc

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class DataChannelGuardExtraDeviceTest {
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

    @Test(timeout = 30_000)
    fun `send before the channel is open reports failure and duplicate attach is refused`() {
        val pc = newPeer()
        val first = pc.createDataChannel("events", DataChannel.Init())
        val second = pc.createDataChannel("events", DataChannel.Init())
        val guard = DataChannelGuard()
        assertTrue(guard.attach(first))
        assertFalse("un segundo canal del mismo rol no se acepta", guard.attach(second))
        val result = AtomicReference<Boolean?>(null)
        val done = CountDownLatch(1)
        guard.send("""{"event_type":"interaction.cancel"}""") { sent ->
            result.set(sent)
            done.countDown()
        }
        assertTrue("el envio no termino", done.await(5, TimeUnit.SECONDS))
        assertFalse("un canal aun no abierto no puede entregar", result.get() == true)
        guard.retire {}
        runCatching { second.dispose() }
    }

    @Test(timeout = 30_000)
    fun `attach after retire is refused`() {
        val pc = newPeer()
        val channel = pc.createDataChannel("events", DataChannel.Init())
        val guard = DataChannelGuard()
        val shutdown = AtomicBoolean(false)
        guard.retire { shutdown.set(true) }
        assertTrue(shutdown.get())
        assertFalse(guard.attach(channel))
        runCatching { channel.dispose() }
    }

    @Test(timeout = 30_000)
    fun `interrupted retire keeps the flag and still runs shutdown`() {
        val guard = DataChannelGuard()
        val shutdown = AtomicBoolean(false)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val interruptedRef = AtomicBoolean(false)
        val retireDone = CountDownLatch(1)
        try {
            guard.send("""{"event_type":"interaction.cancel"}""") {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            assertTrue("el envio no llego al emisor", entered.await(5, TimeUnit.SECONDS))
            val worker = Thread({
                try {
                    Thread.currentThread().interrupt()
                    guard.retire { shutdown.set(true) }
                    interruptedRef.set(Thread.interrupted())
                } finally {
                    retireDone.countDown()
                }
            }, "guard-retire-test")
            worker.start()
            assertTrue("retire no termino", retireDone.await(5, TimeUnit.SECONDS))
            assertTrue(shutdown.get())
            assertTrue("falta conservar la marca de interrupcion", interruptedRef.get())
        } finally {
            release.countDown()
        }
    }

    @Test(timeout = 30_000)
    fun `guard tracks channel state reported by its observer`() {
        val pc = newPeer()
        val channel = pc.createDataChannel("events", DataChannel.Init())
        val guard = DataChannelGuard()
        assertTrue(guard.attach(channel))
        assertFalse("un canal aun no abierto no debe figurar abierto", guard.otherChannelOpen(DataChannelGuard.Role.SERVER))
        guard.noteOpen(DataChannelGuard.Role.CLIENT, true)
        assertTrue("el estado OPEN informado no se registro", guard.otherChannelOpen(DataChannelGuard.Role.SERVER))
        guard.noteOpen(DataChannelGuard.Role.CLIENT, false)
        assertFalse("el estado no OPEN no se registro", guard.otherChannelOpen(DataChannelGuard.Role.SERVER))
        guard.retire {}
        runCatching { channel.dispose() }
    }

    private fun newPeer(): PeerConnection {
        val pc = factory!!.createPeerConnection(
            PeerConnection.RTCConfiguration(emptyList()).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            },
            object : PeerConnection.Observer {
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
            },
        ) ?: error("sin peer")
        peer = pc
        return pc
    }
}
