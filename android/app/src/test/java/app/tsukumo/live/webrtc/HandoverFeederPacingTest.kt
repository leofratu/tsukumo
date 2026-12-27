package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class HandoverFeederPacingTest {
    private val sampleRate = 16_000
    private val frame = 320
    private var clock = 1_000_000_000L

    private class FakeSource(
        var buffered: Int,
        var pollResult: Boolean = true,
    ) : HandoverFeeder.RingFrameSource {
        override val capacityBytes: Int = 1_000_000

        override fun bufferedBytes(): Int = buffered
        override fun overrunBytes(): Long = 0L

        override fun dropOldest(bytes: Int): Int {
            val n = bytes.coerceAtLeast(0) and 1.inv()
            buffered -= n
            return n
        }

        override fun poll(dest: ByteArray): Boolean {
            if (!pollResult || buffered < dest.size) return false
            dest.fill(0)
            buffered -= dest.size
            return true
        }

        override fun pollUpTo(dest: ByteArray, maxBytes: Int): Int {
            val max = minOf(maxBytes, dest.size, buffered) and 1.inv()
            if (max <= 0) return 0
            dest.fill(0, 0, max)
            buffered -= max
            return max
        }
    }

    private fun feeder(
        source: FakeSource,
        ringPacing: Boolean = false,
        liveDurationMs: Int? = 10_000,
        onStopDetector: () -> Unit = {},
    ) = HandoverFeeder(
        sampleRate = sampleRate,
        liveDurationMs = liveDurationMs,
        speakerUnmuteDelayMs = 0,
        ring = source,
        ringPacing = ringPacing,
        setAudioRecordEnabled = {},
        setSpeakerMute = {},
        nanoClock = { clock },
        sleeper = { clock += it },
        onStopDetector = onStopDetector,
    )

    private fun buffer(capacity: Int = frame) = ByteBuffer.allocateDirect(capacity)

    @Test
    fun `a wrong buffer capacity is also a format problem`() {
        val feeder = feeder(FakeSource(0))
        feeder.onBuffer(buffer(100), 2, 1, sampleRate, 0, 0L)
        assertEquals(HandoverFeeder.Phase.FAILED, feeder.phase)
        assertTrue(feeder.failureReason!!.contains("capacity=100"))
    }

    @Test
    fun `a paced drain with no frames still hands over`() {
        val feeder = feeder(FakeSource(0), ringPacing = true)
        feeder.onBuffer(buffer(), 2, 1, sampleRate, 0, 0L)
        assertEquals(HandoverFeeder.Phase.HANDOVER_PENDING, feeder.phase)
    }

    @Test
    fun `a paced drain with a short lookahead observes the last levels`() {
        val feeder = feeder(FakeSource(frame), ringPacing = true)
        feeder.onBuffer(buffer(), 2, 1, sampleRate, 0, 0L)
        assertEquals(HandoverFeeder.FrameKind.RING, feeder.lastFrameKind)
        assertEquals(1, feeder.snapshotStats().ringFramesSent)
    }

    @Test
    fun `fail after completed is ignored`() {
        val feeder = feeder(FakeSource(0))
        feeder.finish()
        feeder.fail("late")
        assertEquals(null, feeder.failureReason)
        assertEquals(HandoverFeeder.Phase.COMPLETED, feeder.phase)
    }

    @Test
    fun `a live frame with a zero capture timestamp stamps the clock`() {
        val feeder = feeder(FakeSource(frame))
        feeder.onBuffer(buffer(), 2, 1, sampleRate, 0, 0L)
        feeder.onBuffer(buffer(), 2, 1, sampleRate, frame, 0L)
        assertTrue(feeder.snapshotStats().liveFramesSent >= 1)
        assertFalse(feeder.snapshotStats().ringDrainCapped)
    }

    @Test
    fun `finish after a live frame records the live duration and keeps completed`() {
        val source = FakeSource(frame)
        val feeder = feeder(source, liveDurationMs = null)
        feeder.onBuffer(ByteBuffer.allocateDirect(frame), 2, 1, sampleRate, 0, 0L)
        feeder.onBuffer(ByteBuffer.allocateDirect(frame), 2, 1, sampleRate, frame, 0L)
        val stats = feeder.finish()
        assertEquals(HandoverFeeder.Phase.COMPLETED, feeder.phase)
        assertTrue(stats.liveDurationMs >= 0.0)
        assertTrue(stats.liveFramesSent >= 1)
    }

    @Test
    fun `ring drain counts live reads and an open ended live target`() {
        val source = FakeSource(frame)
        val feeder = feeder(source, liveDurationMs = null)
        val buffer = ByteBuffer.allocateDirect(frame)
        feeder.onBuffer(buffer, 2, 1, sampleRate, frame, 0L)
        repeat(55) { feeder.onBuffer(buffer, 2, 1, sampleRate, frame, 0L) }
        assertTrue(feeder.snapshotStats().unexpectedLiveReadsDuringDrain >= 1)
        assertTrue(feeder.snapshotStats().liveFramesSent >= 55)
        feeder.finish()
    }

    @Test
    fun `finish during the ring drain drops pending frames and completes`() {
        val feeder = feeder(FakeSource(frame))
        assertEquals(HandoverFeeder.Phase.DRAINING_RING, feeder.phase)
        feeder.finish()
        assertEquals(HandoverFeeder.Phase.COMPLETED, feeder.phase)
        assertEquals(0, feeder.snapshotStats().ringResidualBytes)
    }

    @Test
    fun `paced drain tolerates an empty reference window from the source`() {
        val feeder = feeder(FakeSource(frame), ringPacing = true)
        feeder.onBuffer(ByteBuffer.allocateDirect(frame), 2, 1, sampleRate, 0, 0L)
        assertTrue(feeder.snapshotStats().ringFramesSent >= 1)
        feeder.finish()
    }

    private fun sourceWithNoise(noise: ByteArray): HandoverFeeder.RingFrameSource {
        val base = FakeSource(frame)
        return object : HandoverFeeder.RingFrameSource {
            override val capacityBytes: Int get() = base.capacityBytes
            override val referencePcm: ByteArray get() = ByteArray(frame) { 1 }
            override val noiseFloorPcm: ByteArray get() = noise
            override fun bufferedBytes(): Int = base.bufferedBytes()
            override fun overrunBytes(): Long = base.overrunBytes()
            override fun dropOldest(bytes: Int): Int = base.dropOldest(bytes)
            override fun poll(dest: ByteArray): Boolean = base.poll(dest)
            override fun pollUpTo(dest: ByteArray, maxBytes: Int): Int = base.pollUpTo(dest, maxBytes)
        }
    }

    private fun pacedFeeder(source: HandoverFeeder.RingFrameSource, interactionWait: Boolean = false) =
        HandoverFeeder(
            sampleRate = sampleRate,
            liveDurationMs = 10_000,
            speakerUnmuteDelayMs = 0,
            ring = source,
            ringPacing = true,
            awaitInteractionConnected = interactionWait,
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
            nanoClock = { clock },
            sleeper = { clock += it },
        )

    @Test
    fun `paced drains accept both empty and measured noise floors`() {
        for (noise in listOf(ByteArray(0), ByteArray(frame) { 3 })) {
            val feeder = pacedFeeder(sourceWithNoise(noise))
            feeder.onBuffer(ByteBuffer.allocateDirect(frame), 2, 1, sampleRate, 0, 0L)
            feeder.finish()
            assertTrue(feeder.snapshotStats().ringFramesSent >= 1)
        }
    }

    @Test
    fun `a closed interaction gate with live bytes counts them while waiting`() {
        val feeder = pacedFeeder(sourceWithNoise(ByteArray(0)), interactionWait = true)
        feeder.onBuffer(ByteBuffer.allocateDirect(frame), 2, 1, sampleRate, frame, 0L)
        assertTrue(feeder.snapshotStats().unexpectedLiveReadsDuringDrain >= 1)
        feeder.finish()
    }
}