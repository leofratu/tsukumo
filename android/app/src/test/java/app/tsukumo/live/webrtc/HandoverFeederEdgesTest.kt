package app.tsukumo.live.webrtc

import app.tsukumo.live.anillo.PcmRingBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.ByteBuffer

class HandoverFeederEdgesTest {
    private val frame = 320

    @Test
    fun `default options completed and finish are safe`() {
        var clock = 0L
        val phases = mutableListOf<HandoverFeeder.Phase>()
        var finished = 0
        val feeder = HandoverFeeder(
            ring = PcmRingFrameSource.fromOldest(
                PcmRingBuffer(HandoverFeeder.DEFAULT_MAX_RING_DELAY_MS / 10 * frame),
            ),
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
            nanoClock = { clock },
            onPhaseChanged = { phases += it },
            onFinished = { finished++ },
        )
        assertEquals(HandoverFeeder.Phase.DRAINING_RING, feeder.phase)
        assertEquals(frame, feeder.frameBytes)
        assertEquals(1000, feeder.targetLiveFrames)
        assertEquals(HandoverFeeder.DEFAULT_MAX_RING_DELAY_MS / 10 * frame, feeder.maxRingDelayBytes)

        val buf = ByteBuffer.allocateDirect(frame)
        feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
        assertEquals(HandoverFeeder.Phase.HANDOVER_PENDING, feeder.phase)
        assertEquals(HandoverFeeder.FrameKind.HANDOVER_SILENCE, feeder.lastFrameKind)

        val stats = feeder.finish()
        assertEquals(HandoverFeeder.Phase.COMPLETED, feeder.phase)
        assertEquals(1, finished)
        assertEquals(stats, feeder.finish())
        assertEquals(1, finished)
        clock += HandoverFeeder.FRAME_NS
        feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
        assertEquals(HandoverFeeder.FrameKind.OTHER, feeder.lastFrameKind)
        assertEquals(HandoverFeeder.Phase.COMPLETED, feeder.phase)
        assertTrue(phases.contains(HandoverFeeder.Phase.COMPLETED))
    }

    @Test
    fun `constructor validates every numeric option and ring requirement`() {
        expectIae { feeder(sampleRate = 0) }
        expectIae { feeder(sampleRate = 150) }
        expectIae { feeder(speakerUnmuteDelayMs = -10) }
        expectIae { feeder(speakerUnmuteDelayMs = 15) }
        expectIae { feeder(liveDurationMs = 0) }
        expectIae { feeder(liveDurationMs = 15) }
        expectIae { feeder(liveDurationMs = 100, speakerUnmuteDelayMs = 300) }
        expectIae { feeder(maxRingDelayMs = 0) }
        expectIae { feeder(maxRingDelayMs = 15) }
        expectIae { feeder(detectorReadChunkBytes = -1) }
        expectIae { feeder(maxOverlapQueueMs = 0) }
        expectIae { feeder(maxOverlapQueueMs = 15) }
        expectIae { feeder(interactionWaitTimeoutMs = -1) }
        expectIae { feeder(interactionWaitTimeoutMs = 15) }
        expectIae { feeder(ringGainDb = -0.1) }
        expectIae { feeder(ringDrainSpeed = 0.0) }
        expectIae { feeder(ringDrainSpeed = -1.0) }
        expectIae { feeder(ringDrainCapMs = 0) }
        expectIae { feeder(ringDrainCapMs = 15) }
        expectIae {
            feeder(
                ring = PcmRingFrameSource.fromOldest(PcmRingBuffer(frame)),
                maxRingDelayMs = 200,
            )
        }
    }

    @Test
    fun `format mismatch records failure only once and writes silence`() {
        var failures = 0
        var failureMessage: String? = null
        val feeder = HandoverFeeder(
            ring = ring(),
            maxRingDelayMs = 200,
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
            sleeper = {},
            onFailed = {
                failures++
                failureMessage = it
            },
        )
        val buf = ByteBuffer.allocateDirect(frame)
        feeder.onBuffer(buf, 2, 2, 16_000, 0, 0L)
        feeder.onBuffer(buf, 2, 2, 16_000, 0, 0L)
        assertEquals(1, failures)
        assertTrue(failureMessage!!.contains("channels=2"))
        assertEquals(HandoverFeeder.Phase.FAILED, feeder.phase)
        assertEquals(HandoverFeeder.FrameKind.OTHER, feeder.lastFrameKind)
        feeder.fail("second")
        assertEquals(1, failures)

        // Format mismatch with live bytes and a positive timestamp follows that timestamp.
        val ts = feeder.onBuffer(buf, 2, 2, 16_000, frame, 1234L)
        assertEquals(HandoverFeeder.FrameKind.OTHER, feeder.lastFrameKind)
        assertTrue(ts >= 0L)
        assertEquals(HandoverFeeder.Phase.FAILED, feeder.phase)
    }

    @Test
    fun `zero timeout gate opens immediately and live bytes are counted`() {
        val ring = PcmRingBuffer(frame * 20)
        fourFrames(ring)
        val phases = mutableListOf<HandoverFeeder.Phase>()
        val feeder = HandoverFeeder(
            sampleRate = 16_000,
            liveDurationMs = 500,
            speakerUnmuteDelayMs = 300,
            ring = PcmRingFrameSource.fromOldest(ring),
            maxRingDelayMs = 200,
            awaitInteractionConnected = true,
            interactionWaitTimeoutMs = 0,
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
            sleeper = {},
            onPhaseChanged = { phases += it },
        )
        val buf = ByteBuffer.allocateDirect(frame)
        feeder.onBuffer(buf, 2, 1, 16_000, frame, 0L)
        assertEquals(HandoverFeeder.GATE_TIMEOUT, feeder.drainGateReason)
        assertEquals(HandoverFeeder.FrameKind.RING, feeder.lastFrameKind)
        assertEquals(1, feeder.snapshotStats().ringFramesSent)
        assertEquals(1, feeder.snapshotStats().unexpectedLiveReadsDuringDrain)
        assertTrue(phases.contains(HandoverFeeder.Phase.DRAINING_RING))

        feeder.notePeerConnected()
        feeder.noteInteractionConnected()
        assertEquals(HandoverFeeder.GATE_TIMEOUT, feeder.drainGateReason)
    }

    @Test
    fun `completed feeder paces without audio record and failed ignores finish notification`() {
        var sleeps = 0
        var clock = 100L
        val feeder = HandoverFeeder(
            ring = ring(),
            maxRingDelayMs = 200,
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
            nanoClock = { clock },
            sleeper = {
                sleeps++
                clock += it
            },
        )
        val buf = ByteBuffer.allocateDirect(frame)
        feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
        feeder.finish()
        assertEquals(HandoverFeeder.Phase.COMPLETED, feeder.phase)
        repeat(3) { feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L) }
        assertTrue(sleeps >= 2)
        assertEquals(HandoverFeeder.FrameKind.OTHER, feeder.lastFrameKind)
        assertFalse(feeder.snapshotStats().failureReason != null)

        val failed = HandoverFeeder(
            ring = ring(),
            maxRingDelayMs = 200,
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
            sleeper = {},
        )
        failed.fail("boom")
        val stats = failed.finish()
        assertEquals(HandoverFeeder.Phase.FAILED, failed.phase)
        assertEquals("boom", stats.failureReason)
    }

    private fun feeder(
        sampleRate: Int = 16_000,
        liveDurationMs: Int? = 10_000,
        speakerUnmuteDelayMs: Int = 300,
        ring: HandoverFeeder.RingFrameSource = ring(),
        maxRingDelayMs: Int = 200,
        detectorReadChunkBytes: Int = 0,
        maxOverlapQueueMs: Int = 200,
        interactionWaitTimeoutMs: Int = 30_000,
        ringGainDb: Double = 0.0,
        ringDrainSpeed: Double = 1.5,
        ringDrainCapMs: Int = 21_000,
    ): HandoverFeeder = HandoverFeeder(
        sampleRate = sampleRate,
        liveDurationMs = liveDurationMs,
        speakerUnmuteDelayMs = speakerUnmuteDelayMs,
        setAudioRecordEnabled = {},
        setSpeakerMute = {},
        sleeper = {},
        ring = ring,
        maxRingDelayMs = maxRingDelayMs,
        detectorReadChunkBytes = detectorReadChunkBytes,
        maxOverlapQueueMs = maxOverlapQueueMs,
        interactionWaitTimeoutMs = interactionWaitTimeoutMs,
        ringGainDb = ringGainDb,
        ringDrainSpeed = ringDrainSpeed,
        ringDrainCapMs = ringDrainCapMs,
    )

    private fun ring(): HandoverFeeder.RingFrameSource =
        PcmRingFrameSource.fromOldest(PcmRingBuffer(frame * 20))

    private fun fourFrames(ring: PcmRingBuffer) {
        val data = ByteArray(frame * 4) { 0x20 }
        ring.append(data, 0, data.size)
    }

    private fun expectIae(block: () -> Unit) {
        try {
            block()
            fail("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
    }
}
