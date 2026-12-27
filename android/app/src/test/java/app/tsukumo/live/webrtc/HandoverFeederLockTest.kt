package app.tsukumo.live.webrtc

import app.tsukumo.live.anillo.PcmRingBuffer
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class HandoverFeederLockTest {
    @Test
    fun theUnmuteDoesNotWaitOnTheSignalingThreadWithStateLock() {
        val frame = 320
        val signaling = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "test-signaling-feeder").apply { isDaemon = true }
        }
        val signalingReady = CountDownLatch(1)
        val signalingDone = CountDownLatch(1)
        val callbackEntered = CountDownLatch(1)
        val feederDone = CountDownLatch(1)
        var clockNs = 0L
        var live = false
        val ring = PcmRingBuffer(frame * 20)
        ring.append(ByteArray(frame), 0, frame)
        val feeder = HandoverFeeder(
            sampleRate = 16_000,
            liveDurationMs = 500,
            speakerUnmuteDelayMs = 300,
            ring = PcmRingFrameSource.fromOldest(ring),
            maxRingDelayMs = 200,
            setAudioRecordEnabled = { },
            setSpeakerMute = { },
            setRemotePlayoutEnabled = { enabled ->
                // La pista espera al hilo de señalización: exactamente lo que
                // hace MediaStreamTrack.setEnabled.
                if (enabled) {
                    callbackEntered.countDown()
                    runCatching { signalingDone.await(3, TimeUnit.SECONDS) }
                }
            },
            nanoClock = { clockNs },
            sleeper = { clockNs += it },
        )
        try {
            signaling.submit {
                signalingReady.countDown()
                callbackEntered.await(3, TimeUnit.SECONDS)
                // Ruta del hilo de señalización que toca el estado del feeder.
                feeder.noteInteractionConnected()
                feeder.snapshotStats()
                signalingDone.countDown()
            }
            assertTrue(signalingReady.await(2, TimeUnit.SECONDS))
            val feederThread = Thread {
                try {
                    val buf = ByteBuffer.allocateDirect(frame)
                    var guard = 0
                    while (feeder.phase != HandoverFeeder.Phase.COMPLETED && guard < 300) {
                        clockNs += HandoverFeeder.FRAME_NS
                        buf.clear()
                        buf.put(ByteArray(frame) { 0x01 })
                        buf.rewind()
                        val liveBytes = if (feeder.phase == HandoverFeeder.Phase.DRAINING_RING) 0 else frame
                        feeder.onBuffer(buf, 2, 1, 16_000, liveBytes, clockNs)
                        live = true
                        guard++
                    }
                } finally {
                    feederDone.countDown()
                }
            }
            feederThread.start()
            assertTrue(
                "el desilenciado no puede quedar esperando al hilo de señalización",
                feederDone.await(2, TimeUnit.SECONDS),
            )
            feederThread.join(2_000)
            assertTrue(live)
        } finally {
            signaling.shutdownNow()
        }
    }
}
