package app.tsukumo.live.webrtc

import android.content.Context
import android.media.AudioManager
import androidx.test.platform.app.InstrumentationRegistry
import app.tsukumo.live.anillo.PcmRingBuffer
import app.tsukumo.live.webrtc.idioma.IDIOMA_VOZ_ES
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.webrtc.IceCandidate
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * La sesión real en la tablet, sin arrancar la escucha ni pedir la voz.
 * El answer se arma en otro PeerConnection que se cierra antes de volver,
 * así ICE no conecta y el micrófono sigue apagado.
 */
class LiveWebRtcSessionLifecycleTest {
    @Test(timeout = 30_000)
    fun closeDuringConnectingReleasesLocallyBeforeCore() {
        val releaseCore = CountDownLatch(1)
        val coreEntered = CountDownLatch(1)
        val released = AtomicBoolean(false)
        val signaling = coreClient(
            maxSeconds = 60,
            onClose = {
                assertTrue("POST /close antes del cierre local", released.get())
                coreEntered.countDown()
                assertTrue(releaseCore.await(5, TimeUnit.SECONDS))
            },
        )
        val running = start(signaling, baseConfig(onLocalResourcesReleased = { released.set(true) }))
        try {
            assertTrue(
                "no llego a CONNECTING: ${running.states} ${running.result()}",
                running.awaitState(LiveSessionStateMachine.State.CONNECTING, 12_000),
            )
            val mode = audioMode()
            running.session.close("test")
            assertTrue(
                "close() no desbloqueo CONNECTING: ${running.result()}",
                running.done.await(3, TimeUnit.SECONDS),
            )
            val result = running.result()
            assertNotNull(result)
            assertTrue(result!!.error, result.ok)
            assertFalse(running.states.contains(LiveSessionStateMachine.State.FAILED))
            assertEquals(mode, audioMode())
            assertTrue(coreEntered.await(2, TimeUnit.SECONDS))
            assertSessionWakeLockReleased(running.session)
        } finally {
            releaseCore.countDown()
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun maxSecondsEndsTheSessionWithoutWaitingForIce() {
        val coreClosed = CountDownLatch(1)
        val signaling = coreClient(maxSeconds = 1, onClose = { coreClosed.countDown() })
        val running = start(signaling, baseConfig())
        try {
            val started = System.nanoTime()
            assertTrue(
                "max_seconds no corto la espera: ${running.result()}",
                running.done.await(6, TimeUnit.SECONDS),
            )
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            val result = running.result()
            assertNotNull(result)
            assertTrue("$result a los ${elapsedMs}ms", result!!.ok)
            assertFalse(running.states.contains(LiveSessionStateMachine.State.FAILED))
            assertTrue(elapsedMs < 6_000)
            assertTrue(coreClosed.await(3, TimeUnit.SECONDS))
        } finally {
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun dataChannelClosedWithoutIceFailureIsNotAnError() {
        val coreClosed = CountDownLatch(1)
        val signaling = coreClient(maxSeconds = 30, onClose = { coreClosed.countDown() })
        val channel = AtomicReference<org.webrtc.DataChannel>()
        val running = start(signaling, baseConfig(onDataChannel = { channel.set(it) }))
        try {
            assertTrue(
                "no llego a CONNECTING: ${running.states} ${running.result()}",
                running.awaitState(LiveSessionStateMachine.State.CONNECTING, 12_000),
            )
            channel.get().close()
            assertTrue(
                "el canal CLOSED dejo la sesion colgada: ${running.result()}",
                running.done.await(8, TimeUnit.SECONDS),
            )
            val result = running.result()
            assertNotNull(result)
            assertTrue(result!!.error, result.ok)
            assertFalse(running.states.contains(LiveSessionStateMachine.State.FAILED))
            assertTrue(coreClosed.await(3, TimeUnit.SECONDS))
        } finally {
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun pendingCloseAbortsWhenTheSessionIdArrives() {
        val allowAnswer = CountDownLatch(1)
        val exchangeEntered = CountDownLatch(1)
        val coreClosed = CountDownLatch(1)
        val signaling = object : SdpSignalingClient {
            override val usesCoreCap: Boolean = true
            override fun exchangeOffer(offerSdp: String, metadata: OfferMetadata): OfferExchangeResult {
                exchangeEntered.countDown()
                assertTrue(allowAnswer.await(8, TimeUnit.SECONDS))
                return OfferExchangeResult("live_pend", answerTo(offerSdp), 30, "gemini")
            }

            override fun closeLiveSession(sessionId: String) {
                coreClosed.countDown()
            }
        }
        val running = start(signaling, baseConfig())
        try {
            assertTrue(
                "el intercambio no arranco: ${running.states} ${running.result()}",
                exchangeEntered.await(12, TimeUnit.SECONDS),
            )
            running.session.notePendingClose("live_pend")
            allowAnswer.countDown()
            assertTrue(
                "el pendiente no aborto el armado: ${running.result()}",
                running.done.await(3, TimeUnit.SECONDS),
            )
            val result = running.result()
            assertNotNull(result)
            assertTrue(result!!.error, result.ok)
            assertFalse(running.states.contains(LiveSessionStateMachine.State.FAILED))
            assertTrue(coreClosed.await(3, TimeUnit.SECONDS))
        } finally {
            allowAnswer.countDown()
            running.stop()
        }
    }

    private fun coreClient(maxSeconds: Int, onClose: () -> Unit) = object : SdpSignalingClient {
        override val usesCoreCap: Boolean = true
        override fun exchangeOffer(offerSdp: String, metadata: OfferMetadata): OfferExchangeResult {
            return OfferExchangeResult("live_$maxSeconds", answerTo(offerSdp), maxSeconds, "gemini")
        }

        override fun closeLiveSession(sessionId: String) = onClose()
    }

    private fun baseConfig(
        onDataChannel: ((org.webrtc.DataChannel) -> Unit)? = null,
        onLocalResourcesReleased: (() -> Unit)? = null,
    ) = LiveWebRtcSession.Config(
        includeVideoTransceiver = false,
        liveDurationMs = null,
        playResponseAudio = false,
        maxRingDelayMs = 100,
        iceGatherTimeoutMs = 2_000,
        connectTimeoutMs = 8_000,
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
        }, "session-test")
        assertTrue(machine.tryBeginTrigger("test"))
        thread.start()
        return Running(session, machine, states, thread, done, result)
    }

    private fun audioMode(): Int {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return manager.mode
    }

    private fun answerTo(offerSdp: String): String {
        val factory = PeerConnectionFactory.builder().createPeerConnectionFactory()
        try {
            val pc = factory.createPeerConnection(rtcConfig(), emptyObserver())
                ?: error("sin peer de respuesta")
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

    private fun assertSessionWakeLockReleased(session: LiveWebRtcSession) {
        val field = LiveWebRtcSession::class.java.getDeclaredField("sessionWakeLock").apply {
            isAccessible = true
        }
        val lock = field.get(session) as android.os.PowerManager.WakeLock?
        assertTrue("el cierre dejo el wakelock de sesion tomado", lock == null || !lock.isHeld)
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
        }, org.webrtc.MediaConstraints())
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
        override fun onDataChannel(channel: org.webrtc.DataChannel?) = Unit
        override fun onRenegotiationNeeded() = Unit
        override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) = Unit
    }

    private class Running(
        val session: LiveWebRtcSession,
        val machine: LiveSessionStateMachine,
        val states: CopyOnWriteArrayList<LiveSessionStateMachine.State>,
        private val thread: Thread,
        val done: CountDownLatch,
        private val result: AtomicReference<LiveWebRtcSession.SessionResult>,
    ) {
        fun result(): LiveWebRtcSession.SessionResult? = result.get()

        fun awaitState(state: LiveSessionStateMachine.State, timeoutMs: Long): Boolean {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (System.nanoTime() < deadline) {
                if (machine.state == state || states.contains(state)) return true
                if (done.count == 0L) return machine.state == state || states.contains(state)
                Thread.sleep(20)
            }
            return machine.state == state || states.contains(state)
        }

        fun stop() {
            session.close("fin del test")
            thread.join(10_000)
        }
    }
}
