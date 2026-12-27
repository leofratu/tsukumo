package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class HandoverFeederBranchesTest {
    private val frame = 320
    private val rate = 16_000

    private class FakeSource(
        var buffered: Int,
        private val reference: ByteArray = ByteArray(320 * 20) { 0x7f },
    ) : HandoverFeeder.RingFrameSource {
        override val capacityBytes: Int = 2_000_000
        override val referencePcm: ByteArray get() = reference
        override fun bufferedBytes(): Int = buffered
        override fun overrunBytes(): Long = 0L
        override fun dropOldest(bytes: Int): Int {
            val n = bytes.coerceAtLeast(0) and 1.inv()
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

    private fun buffer() = ByteBuffer.allocateDirect(frame)

    @Test
    fun `stats with zero sample rate report zero in-flight read bound`() {
        val feeder = HandoverFeeder(
            ring = FakeSource(0),
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
            nanoClock = { 1_000L },
            sleeper = {},
        )
        val stats = feeder.finish().copy(sampleRate = 0)
        assertEquals(0.0, stats.detectorInFlightReadMaxMs, 0.0)
        assertEquals(0.0, stats.liveDurationMs, 0.0)
    }

    @Test
    fun `a stop detector failure once lets the next buffer enter live`() {
        val source = FakeSource(frame)
        var stopCalls = 0
        lateinit var feeder: HandoverFeeder
        feeder = HandoverFeeder(
            ring = source,
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
            nanoClock = { 1_000_000_000L },
            sleeper = {},
            onStopDetector = {
                stopCalls += 1
                if (stopCalls == 1) {
                    source.buffered += frame
                    throw IllegalStateException("stop detector failed")
                }
            },
        )
        val buf = buffer()
        assertThrows(IllegalStateException::class.java) {
            feeder.onBuffer(buf, 2, 1, rate, 0, 0L)
        }
        assertEquals(1, stopCalls)
        feeder.onBuffer(buf, 2, 1, rate, frame, 0L)
        assertEquals(
            "el audio del anillo tras el fallo no debe retomar el vaciado",
            HandoverFeeder.Phase.LIVE,
            feeder.phase,
        )
        assertEquals(HandoverFeeder.FrameKind.LIVE, feeder.lastFrameKind)
        val stats = feeder.snapshotStats()
        assertEquals(1, stats.liveFramesSent)
        assertEquals(
            "el audio del anillo tras el fallo no debe salir como trama de anillo",
            1,
            stats.ringFramesSent,
        )
    }

    @Test
    fun `a stop detector that fails the feeder leaves it failed and disables live capture`() {
        val source = FakeSource(0)
        val failures = mutableListOf<String>()
        var audioEnableCalls = 0
        lateinit var feeder: HandoverFeeder
        feeder = HandoverFeeder(
            ring = source,
            setAudioRecordEnabled = { audioEnableCalls += 1 },
            setSpeakerMute = {},
            nanoClock = { 1_000_000_000L },
            sleeper = {},
            onFailed = { failures += it },
            onStopDetector = { feeder.fail("external") },
        )
        val buf = buffer()
        feeder.onBuffer(buf, 2, 1, rate, 0, 0L)
        assertEquals(HandoverFeeder.Phase.FAILED, feeder.phase)
        assertEquals(HandoverFeeder.FrameKind.OTHER, feeder.lastFrameKind)
        assertEquals(0, audioEnableCalls)
        assertEquals(listOf("external"), failures)
    }

    @Test
    fun `a stop detector that finishes the feeder keeps it completed and disables live capture`() {
        val source = FakeSource(0)
        var audioEnableCalls = 0
        var finished = 0
        lateinit var feeder: HandoverFeeder
        feeder = HandoverFeeder(
            ring = source,
            setAudioRecordEnabled = { audioEnableCalls += 1 },
            setSpeakerMute = {},
            nanoClock = { 1_000_000_000L },
            sleeper = {},
            onFinished = { finished += 1 },
            onStopDetector = { feeder.finish() },
        )
        feeder.onBuffer(buffer(), 2, 1, rate, 0, 0L)
        assertEquals(HandoverFeeder.Phase.COMPLETED, feeder.phase)
        assertEquals(HandoverFeeder.FrameKind.OTHER, feeder.lastFrameKind)
        assertEquals(0, audioEnableCalls)
        assertEquals(1, finished)
    }

    @Test
    fun `a sleeper that fails the feeder boxes handover out`() {
        var now = 1_000_000_000L
        var stopCalls = 0
        val failures = mutableListOf<String>()
        lateinit var feeder: HandoverFeeder
        feeder = HandoverFeeder(
            ring = FakeSource(2 * frame),
            ringPacing = true,
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
            nanoClock = { now },
            sleeper = {
                now += it
                feeder.fail("sleeper fail")
            },
            onFailed = { failures += it },
            onStopDetector = { stopCalls += 1 },
        )
        val buf = buffer()
        feeder.onBuffer(buf, 2, 1, rate, 0, 0L)
        assertEquals(HandoverFeeder.Phase.DRAINING_RING, feeder.phase)
        feeder.onBuffer(buf, 2, 1, rate, 0, 0L)
        assertEquals(HandoverFeeder.Phase.FAILED, feeder.phase)
        assertEquals(0, stopCalls)
        assertTrue(failures.contains("sleeper fail"))
    }

    @Test
    fun `a sleeper that finishes the feeder boxes handover out`() {
        var now = 1_000_000_000L
        var stopCalls = 0
        var finished = 0
        lateinit var feeder: HandoverFeeder
        feeder = HandoverFeeder(
            ring = FakeSource(2 * frame),
            ringPacing = true,
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
            nanoClock = { now },
            sleeper = {
                now += it
                feeder.finish()
            },
            onFinished = { finished += 1 },
            onStopDetector = { stopCalls += 1 },
        )
        val buf = buffer()
        feeder.onBuffer(buf, 2, 1, rate, 0, 0L)
        feeder.onBuffer(buf, 2, 1, rate, 0, 0L)
        assertEquals(HandoverFeeder.Phase.COMPLETED, feeder.phase)
        assertEquals(0, stopCalls)
        assertEquals(1, finished)
    }

    @Test
    fun `paced cap with exactly the lookahead queued drains without remaining ring`() {
        var now = 1_000_000_000L
        val source = FakeSource(HandoverFeeder.RING_LOOKAHEAD_QUEUE_FRAMES * frame)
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
        feeder.onBuffer(buffer(), 2, 1, rate, 0, 0L)
        val stats = feeder.snapshotStats()
        assertTrue(stats.ringDrainCapped)
        assertEquals(HandoverFeeder.RING_LOOKAHEAD_QUEUE_FRAMES * frame, stats.ringBytesDroppedEnd)
        assertEquals(0, stats.ringBytesDroppedStart)
        assertEquals(0, source.bufferedBytes())
    }

    @Test
    fun `on phase changed failing on live skips completion`() {
        val failures = mutableListOf<String>()
        var finished = 0
        lateinit var feeder: HandoverFeeder
        feeder = HandoverFeeder(
            ring = FakeSource(frame),
            liveDurationMs = 10,
            speakerUnmuteDelayMs = 0,
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
            nanoClock = { 1_000_000_000L },
            sleeper = {},
            onPhaseChanged = { if (it == HandoverFeeder.Phase.LIVE) feeder.fail("from live") },
            onFailed = { failures += it },
            onFinished = { finished += 1 },
        )
        val buf = buffer()
        feeder.onBuffer(buf, 2, 1, rate, 0, 0L)
        feeder.onBuffer(buf, 2, 1, rate, frame, 0L)
        assertEquals(HandoverFeeder.Phase.FAILED, feeder.phase)
        assertEquals(1, feeder.snapshotStats().liveFramesSent)
        assertEquals(0, finished)
        assertTrue(failures.contains("from live"))
    }

    @Test
    fun `on phase changed finishing on live skips the live completion`() {
        var finished = 0
        var completedEvents = 0
        lateinit var feeder: HandoverFeeder
        feeder = HandoverFeeder(
            ring = FakeSource(frame),
            liveDurationMs = 10,
            speakerUnmuteDelayMs = 0,
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
            nanoClock = { 1_000_000_000L },
            sleeper = {},
            onPhaseChanged = {
                when (it) {
                    HandoverFeeder.Phase.LIVE -> feeder.finish()
                    HandoverFeeder.Phase.COMPLETED -> completedEvents += 1
                    else -> {}
                }
            },
            onFinished = { finished += 1 },
        )
        val buf = buffer()
        feeder.onBuffer(buf, 2, 1, rate, 0, 0L)
        feeder.onBuffer(buf, 2, 1, rate, frame, 0L)
        assertEquals(HandoverFeeder.Phase.COMPLETED, feeder.phase)
        assertEquals(1, feeder.snapshotStats().liveFramesSent)
        assertEquals(1, finished)
        assertEquals(1, completedEvents)
    }

    @Test
    fun `on phase changed finishing on completed avoids a duplicate callback`() {
        var finished = 0
        lateinit var feeder: HandoverFeeder
        feeder = HandoverFeeder(
            ring = FakeSource(frame),
            liveDurationMs = 10,
            speakerUnmuteDelayMs = 0,
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
            nanoClock = { 1_000_000_000L },
            sleeper = {},
            onPhaseChanged = { if (it == HandoverFeeder.Phase.COMPLETED) feeder.finish() },
            onFinished = { finished += 1 },
        )
        val buf = buffer()
        feeder.onBuffer(buf, 2, 1, rate, 0, 0L)
        feeder.onBuffer(buf, 2, 1, rate, frame, 0L)
        assertEquals(HandoverFeeder.Phase.COMPLETED, feeder.phase)
        assertEquals(1, finished)
    }

    @Test
    fun `a zero clock start does not report a speaker unmute delay`() {
        var now = 0L
        var zeroCallsRemaining = -1
        val clock = {
            if (zeroCallsRemaining == 0) now = 1_000_000_000L
            if (zeroCallsRemaining > 0) zeroCallsRemaining -= 1
            now
        }
        val feeder = HandoverFeeder(
            ring = FakeSource(frame),
            liveDurationMs = 10_000,
            speakerUnmuteDelayMs = 0,
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
            nanoClock = clock,
            sleeper = {},
        )
        val buf = buffer()
        feeder.onBuffer(buf, 2, 1, rate, 0, 0L)
        zeroCallsRemaining = 3
        feeder.onBuffer(buf, 2, 1, rate, frame, 0L)
        val stats = feeder.snapshotStats()
        assertEquals(1, stats.speakerUnmutedAtLiveFrame)
        assertEquals(-1.0, stats.speakerUnmuteDelayActualMs, 0.0)
        assertFalse(stats.ringDrainCapped)
    }
}
