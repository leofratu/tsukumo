package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class HandoverFeederCoverageTest {
    private val frame = 320

    private class FakeSource(
        var buffered: Int,
        var dropReturnsZero: Boolean = false,
        private val reference: ByteArray = ByteArray(320 * 20) { 0x7f },
    ) : HandoverFeeder.RingFrameSource {
        override val capacityBytes: Int = 2_000_000
        var droppedTotal = 0
        override val referencePcm: ByteArray get() = reference
        override fun bufferedBytes(): Int = buffered
        override fun overrunBytes(): Long = 0L
        override fun dropOldest(bytes: Int): Int {
            if (dropReturnsZero) return 0
            val n = bytes.coerceAtLeast(0) and 1.inv()
            droppedTotal += n
            buffered -= minOf(n, buffered)
            return n
        }
        override fun poll(dest: ByteArray): Boolean {
            if (buffered < dest.size) return false
            dest.fill(0x7f)
            buffered -= dest.size
            return true
        }
        override fun pollUpTo(dest: ByteArray, maxBytes: Int): Int {
            val n = minOf(maxBytes, dest.size, buffered) and 1.inv()
            if (n <= 0) return 0
            dest.fill(0x7f, 0, n)
            buffered -= n
            return n
        }
    }

    @Test
    fun `default drain mode is ring and handles an empty ring`() {
        val source = FakeSource(0)
        val feeder = HandoverFeeder(
            ring = source,
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
            nanoClock = { 1_000L },
            sleeper = {},
        )
        assertEquals(HandoverFeeder.Phase.DRAINING_RING, feeder.phase)
        val buf = ByteBuffer.allocateDirect(frame)
        feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
        assertEquals(HandoverFeeder.Phase.HANDOVER_PENDING, feeder.phase)
    }

    @Test
    fun `format failure in ring drain fails and notifies once`() {
        val source = FakeSource(frame * 30)
        val failures = mutableListOf<String>()
        val feeder = HandoverFeeder(
            ring = source,
            ringPacing = true,
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
            nanoClock = { 1_000L },
            sleeper = {},
            onFailed = { failures += it },
        )
        val wrong = ByteBuffer.allocateDirect(frame)
        // Formato malo en DRAINING_RING: falla y avisa una vez.
        feeder.onBuffer(wrong, 2, 2, 16_000, 0, 0L)
        assertEquals(HandoverFeeder.Phase.FAILED, feeder.phase)
        assertEquals(1, failures.size)
        assertTrue(feeder.failureReason!!.contains("channels=2"))
    }

    @Test
    fun `unpaced ring trim continues when the source refuses to drop frames`() {
        val source = FakeSource(buffered = 640 + 2 * frame, dropReturnsZero = true)
        val feeder = HandoverFeeder(
            ring = source,
            maxRingDelayMs = 20,
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
            nanoClock = { 1_000L },
            sleeper = {},
        )
        val buf = ByteBuffer.allocateDirect(frame)
        feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
        assertEquals(HandoverFeeder.Phase.DRAINING_RING, feeder.phase)
        assertEquals(HandoverFeeder.FrameKind.RING, feeder.lastFrameKind)
        val stats = feeder.snapshotStats()
        assertEquals(1, stats.ringFramesSent)
        assertEquals(0, stats.ringBytesDropped)
        assertEquals(0, stats.ringBytesDroppedStart)
    }

    @Test
    fun `paced ring with little lookahead observes the stream and emits the frame`() {
        val source = FakeSource(frame)
        val feeder = HandoverFeeder(
            ring = source,
            ringPacing = true,
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
            nanoClock = { 1_000_000_000L },
            sleeper = {},
        )
        val buf = ByteBuffer.allocateDirect(frame)
        feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
        assertEquals(HandoverFeeder.FrameKind.RING, feeder.lastFrameKind)
        assertEquals(1, feeder.snapshotStats().ringFramesSent)
    }

    @Test
    fun `paced ring with a zero clock start does not apply the cap`() {
        var calls = 0
        val source = FakeSource(
            buffered = HandoverFeeder.RING_LOOKAHEAD_QUEUE_FRAMES * frame,
            reference = ByteArray(frame * 20) { 0x7f },
        )
        val feeder = HandoverFeeder(
            ring = source,
            ringPacing = true,
            ringDrainCapMs = 10,
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
            nanoClock = {
                calls++
                if (calls <= 2) 0L else 1_000_000L
            },
            sleeper = {},
        )
        val buf = ByteBuffer.allocateDirect(frame)
        feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
        // El reloj arranca en 0: drainStartedAtNs no es positivo y el tope no aplica.
        assertEquals(HandoverFeeder.FrameKind.RING, feeder.lastFrameKind)
        val stats = feeder.snapshotStats()
        assertEquals(0, stats.ringBytesDroppedStart)
        assertFalse(stats.ringDrainCapped)
    }

    @Test
    fun `paced cap drops the pending queue and a zero drop tail`() {
        var now = 1_000_000_000L
        val source = FakeSource(
            buffered = 40 * frame,
            dropReturnsZero = true,
            reference = ByteArray(frame * 20) { 0x7f },
        )
        val feeder = HandoverFeeder(
            ring = source,
            ringPacing = true,
            ringDrainCapMs = 10,
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
            nanoClock = {
                val value = now
                now += 1_000_000_000L
                value
            },
            sleeper = {},
        )
        val buf = ByteBuffer.allocateDirect(frame)
        feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
        val stats = feeder.snapshotStats()
        assertTrue(stats.ringDrainCapped)
        assertEquals(0, stats.ringBytesDroppedStart)
        val expectedEnd = HandoverFeeder.RING_LOOKAHEAD_QUEUE_FRAMES * frame
        assertEquals(expectedEnd, stats.ringBytesDroppedEnd)
        assertEquals(expectedEnd, stats.ringBytesDropped)
    }

    @Test
    fun `live snapshot before finish reports zero live duration and finish sets end`() {
        var now = 1_000_000_000L
        val source = FakeSource(0)
        val feeder = HandoverFeeder(
            ring = source,
            liveDurationMs = null,
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
            nanoClock = { now },
            sleeper = {},
        )
        val buf = ByteBuffer.allocateDirect(frame).apply { put(ByteArray(frame) { 1 }); rewind() }
        feeder.onBuffer(buf, 2, 1, 16_000, frame, 0L)
        assertEquals(HandoverFeeder.Phase.LIVE, feeder.phase)
        assertEquals(0.0, feeder.snapshotStats().liveDurationMs, 0.0)
        now += 500_000_000L
        val stats = feeder.finish()
        assertEquals(HandoverFeeder.Phase.COMPLETED, feeder.phase)
        assertNotNull(stats)
        assertEquals(500.0, stats.liveDurationMs, 0.0)
    }

    @Test
    fun `synthetic ring pacing leaves reference empty and still emits`() {
        val source = FakeSource(frame, reference = ByteArray(0))
        val feeder = HandoverFeeder(
            ring = source,
            ringPacing = true,
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
            nanoClock = { 1_000L },
            sleeper = {},
        )
        val buf = ByteBuffer.allocateDirect(frame)
        feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
        assertEquals(HandoverFeeder.FrameKind.RING, feeder.lastFrameKind)
    }
}
