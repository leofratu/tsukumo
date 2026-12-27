package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class HandoverFeederHandoverTest {
    private val sampleRate = 16_000
    private val frame = 320
    private var clock = 1_000_000_000L

    private class FakeSource(
        var buffered: Int,
        var pollResult: Boolean = true,
        var pollUpToResult: Boolean = true,
    ) : HandoverFeeder.RingFrameSource {
        override val capacityBytes: Int = 1_000_000
        val dropped = mutableListOf<Int>()

        override fun bufferedBytes(): Int = buffered
        override fun overrunBytes(): Long = 0L

        override fun dropOldest(bytes: Int): Int {
            val n = bytes.coerceAtLeast(0) and 1.inv()
            dropped += bytes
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
            if (!pollUpToResult) return 0
            val max = minOf(maxBytes, dest.size, buffered) and 1.inv()
            if (max <= 0) return 0
            dest.fill(0, 0, max)
            buffered -= max
            return max
        }
    }

    private fun feeder(
        source: FakeSource,
        maxRingDelayMs: Int = 200,
        maxOverlapQueueMs: Int = 200,
        liveDurationMs: Int? = 10_000,
        speakerUnmuteDelayMs: Int = 0,
        onStopDetector: () -> Unit = {},
        onFinished: (HandoverStats) -> Unit = {},
    ) = HandoverFeeder(
        sampleRate = sampleRate,
        liveDurationMs = liveDurationMs,
        speakerUnmuteDelayMs = speakerUnmuteDelayMs,
        ring = source,
        maxRingDelayMs = maxRingDelayMs,
        maxOverlapQueueMs = maxOverlapQueueMs,
        ringPacing = false,
        setAudioRecordEnabled = {},
        setSpeakerMute = {},
        nanoClock = { clock },
        sleeper = { clock += it },
        onStopDetector = onStopDetector,
        onFinished = onFinished,
    )

    private fun buffer(capacity: Int = frame) = ByteBuffer.allocateDirect(capacity)

    private fun call(instance: Any, name: String, vararg args: Any?): Any? {
        val method = instance.javaClass.declaredMethods.first {
            it.name == name && it.parameterCount == args.size
        }
        method.isAccessible = true
        return method.invoke(instance, *args)
    }

    @Test
    fun `a format mismatch with a tiny or large buffer writes the right silence`() {
        val feeder = feeder(FakeSource(0))
        call(feeder, "writeSilence", buffer(0))
        call(feeder, "writeSilence", buffer(frame))
        val large = buffer(100)
        call(feeder, "writeSilence", large)
        assertEquals(100, large.capacity())

        feeder.onBuffer(buffer(), 2, 1, 8_000, 0, 0L)
        assertEquals(HandoverFeeder.Phase.FAILED, feeder.phase)
        assertTrue(feeder.failureReason!!.contains("rate=8000"))
    }

    @Test
    fun `a small excess below one frame does not drop anything`() {
        val source = FakeSource(740)
        val feeder = feeder(source, maxRingDelayMs = 20)
        feeder.onBuffer(buffer(), 2, 1, sampleRate, 0, 0L)
        assertEquals(0, feeder.snapshotStats().ringBytesDropped)
        assertTrue(source.dropped.isEmpty())
    }

    @Test
    fun `an even residual tail with no odd byte is copied whole`() {
        val source = FakeSource(frame)
        val feeder = feeder(source, onStopDetector = { source.buffered += frame + 2 })
        feeder.onBuffer(buffer(), 2, 1, sampleRate, 0, 0L)
        assertEquals(0, feeder.snapshotStats().residualBytesDropped)
        feeder.onBuffer(buffer(), 2, 1, sampleRate, 0, 0L)
        feeder.onBuffer(buffer(), 2, 1, sampleRate, 0, 0L)
        assertEquals(frame + 2, feeder.snapshotStats().residualBytesSent)
    }

    @Test
    fun `a full residual queue drops the oldest residual frames`() {
        val source = FakeSource(frame)
        val feeder = feeder(
            source,
            maxOverlapQueueMs = 20,
            onStopDetector = { source.buffered += 5 * frame },
        )
        feeder.onBuffer(buffer(), 2, 1, sampleRate, 0, 0L)
        assertEquals(3, feeder.snapshotStats().residualBytesDropped / frame)
    }

    @Test
    fun `live frames that overrun the overlap queue drop live bytes`() {
        val feeder = feeder(FakeSource(0), maxOverlapQueueMs = 30, liveDurationMs = null)
        repeat(4) { call(feeder, "enqueueLiveBehindResidual", buffer()) }
        val stats = feeder.snapshotStats()
        assertEquals(frame, stats.liveBytesDropped)
        call(feeder, "emitQueuedFrame", buffer(), 1, 1_234L)
        assertFalse(feeder.snapshotStats().ringDrainCapped)
        feeder.finish()
    }

    @Test
    fun `finish after a live frame stamps the end and later frames stay completed`() {
        val source = FakeSource(frame)
        val feeder = feeder(source, liveDurationMs = null)
        feeder.onBuffer(buffer(), 2, 1, sampleRate, 0, 0L)
        feeder.onBuffer(buffer(), 2, 1, sampleRate, frame, 0L)
        assertTrue(feeder.snapshotStats().liveFramesSent > 0)
        feeder.finish()
        assertEquals(HandoverFeeder.Phase.COMPLETED, feeder.phase)
        feeder.onBuffer(buffer(), 2, 1, sampleRate, 0, 0L)
        assertEquals(HandoverFeeder.FrameKind.OTHER, feeder.lastFrameKind)
    }

    @Test
    fun `more than fifty live frames stop feeding the prefix digest`() {
        val source = FakeSource(frame)
        val feeder = feeder(source, liveDurationMs = null)
        feeder.onBuffer(buffer(), 2, 1, sampleRate, 0, 0L)
        repeat(55) { feeder.onBuffer(buffer(), 2, 1, sampleRate, frame, 0L) }
        val stats = feeder.snapshotStats()
        assertEquals(55, stats.liveFramesSent)
        assertEquals(50 * 160, stats.livePrefixSamples)
        feeder.finish()
    }

    @Test
    fun `note live without a first read stamps the clock and never completes`() {
        val feeder = feeder(FakeSource(0))
        call(feeder, "noteLiveFrameEmitted", ByteArray(frame))
        call(feeder, "noteLiveFrameEmitted", ByteArray(frame))
        assertEquals(2, feeder.snapshotStats().liveFramesSent)
        assertFalse(feeder.snapshotStats().ringDrainCapped)
        feeder.finish()
    }

    @Test
    fun `a nonzero speaker delay unmutes on the third live frame and records the delay`() {
        val source = FakeSource(frame)
        val feeder = feeder(
            source,
            liveDurationMs = 100,
            speakerUnmuteDelayMs = 20,
        )
        feeder.onBuffer(buffer(), 2, 1, sampleRate, 0, 0L)
        repeat(3) { feeder.onBuffer(buffer(), 2, 1, sampleRate, frame, 0L) }
        val stats = feeder.snapshotStats()
        assertEquals(3, stats.speakerUnmutedAtLiveFrame)
        assertTrue(stats.speakerUnmuteDelayActualMs >= 0.0)
        feeder.finish()
    }
}
