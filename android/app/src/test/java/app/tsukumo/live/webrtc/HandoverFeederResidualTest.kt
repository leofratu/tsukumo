package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class HandoverFeederResidualTest {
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
        override fun overrunBytes(): Long = 7L
        override fun writerDroppedBytes(): Long = 5L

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
        liveDurationMs: Int? = 10_000,
        detectorReadChunkBytes: Int = 0,
        onStopDetector: () -> Unit = {},
        onFinished: (HandoverStats) -> Unit = {},
        onFailed: (String) -> Unit = {},
    ) = HandoverFeeder(
        sampleRate = sampleRate,
        liveDurationMs = liveDurationMs,
        speakerUnmuteDelayMs = 0,
        ring = source,
        maxRingDelayMs = maxRingDelayMs,
        ringPacing = false,
        setAudioRecordEnabled = {},
        setSpeakerMute = {},
        nanoClock = { clock },
        sleeper = { clock += it },
        detectorReadChunkBytes = detectorReadChunkBytes,
        onStopDetector = onStopDetector,
        onFinished = onFinished,
        onFailed = onFailed,
        texto = textoEs,
    )

    private fun buffer() = ByteBuffer.allocateDirect(frame)

    @Test
    fun `an unpaced ring drop trims the oldest frames to the delay cap`() {
        val source = FakeSource(buffered = 5 * frame)
        val feeder = feeder(source, maxRingDelayMs = 20)
        val buffer = buffer()

        feeder.onBuffer(buffer, 2, 1, sampleRate, 0, 0L)
        assertEquals(HandoverFeeder.FrameKind.RING, feeder.lastFrameKind)
        assertEquals(960, feeder.snapshotStats().ringBytesDroppedStart)
        assertEquals(960, feeder.snapshotStats().ringBytesDropped)

        feeder.onBuffer(buffer, 2, 1, sampleRate, 0, 0L)
        assertEquals(HandoverFeeder.Phase.HANDOVER_PENDING, feeder.phase)
    }

    @Test
    fun `residual bytes are taken after the detector stops and odd tails are dropped`() {
        val source = FakeSource(buffered = frame)
        val feeder = feeder(source, onStopDetector = { source.buffered += frame + 3 })
        val buffer = buffer()

        feeder.onBuffer(buffer, 2, 1, sampleRate, 0, 0L)
        assertEquals(HandoverFeeder.Phase.HANDOVER_PENDING, feeder.phase)
        assertEquals(frame + 3, feeder.snapshotStats().ringResidualBytes)
        assertEquals(frame + 3, feeder.snapshotStats().ringBytesAddedDuringStop)
        assertEquals(1, feeder.snapshotStats().residualBytesDropped)

        feeder.onBuffer(buffer, 2, 1, sampleRate, 0, 0L)
        feeder.onBuffer(buffer, 2, 1, sampleRate, 0, 0L)
        assertEquals(frame + 2, feeder.snapshotStats().residualBytesSent)
        assertFalse(feeder.snapshotStats().ringDrainCapped)
    }

    @Test
    fun `an odd residual tail too small for a sample is dropped whole`() {
        val source = FakeSource(buffered = frame)
        val feeder = feeder(source, onStopDetector = { source.buffered += 1 })
        val buffer = buffer()

        feeder.onBuffer(buffer, 2, 1, sampleRate, 0, 0L)
        assertEquals(1, feeder.snapshotStats().residualBytesDropped)
        assertEquals(0, feeder.snapshotStats().residualBytesSent)
        assertEquals(HandoverFeeder.Phase.HANDOVER_PENDING, feeder.phase)
    }

    @Test
    fun `a residual poll that says empty fails the feeder and writes silence`() {
        val source = FakeSource(buffered = 0, pollResult = false)
        val failures = mutableListOf<String>()
        val feeder = feeder(
            source,
            onStopDetector = { source.buffered += frame },
            onFailed = { failures += it },
        )
        val buffer = buffer()

        feeder.onBuffer(buffer, 2, 1, sampleRate, 0, 0L)
        assertEquals(HandoverFeeder.Phase.FAILED, feeder.phase)
        assertEquals(HandoverFeeder.FrameKind.OTHER, feeder.lastFrameKind)
        assertEquals(1, failures.size)
        assertTrue(failures.single().contains("residual"))
    }

    @Test
    fun `a partial residual copy that yields no sample drops the tail`() {
        val source = FakeSource(buffered = frame, pollUpToResult = false)
        val feeder = feeder(source, onStopDetector = { source.buffered += frame + 3 })
        val buffer = buffer()

        feeder.onBuffer(buffer, 2, 1, sampleRate, 0, 0L)
        assertEquals(3, feeder.snapshotStats().residualBytesDropped)
        assertEquals(0, feeder.snapshotStats().residualBytesSent)
    }

    @Test
    fun `after enough empty live frames the handover fails`() {
        val source = FakeSource(buffered = frame)
        val failures = mutableListOf<String>()
        val feeder = feeder(source, onFailed = { failures += it })
        val buffer = buffer()

        feeder.onBuffer(buffer, 2, 1, sampleRate, 0, 0L)
        repeat(HandoverFeeder.MAX_HANDOVER_ZERO_FRAMES) {
            feeder.onBuffer(buffer, 2, 1, sampleRate, 0, 0L)
        }
        assertEquals(HandoverFeeder.Phase.FAILED, feeder.phase)
        assertEquals(HandoverFeeder.MAX_HANDOVER_ZERO_FRAMES, feeder.snapshotStats().handoverZeroReadFrames)
        assertTrue(failures.single().contains("AudioRecord no entrego muestras"))
    }

    @Test
    fun `ring drain hands over and then completes on live audio`() {
        val source = FakeSource(buffered = frame)
        val finished = mutableListOf<HandoverStats>()
        val feeder = feeder(
            source,
            liveDurationMs = 10,
            onFinished = { finished += it },
        )
        val buffer = buffer()

        feeder.onBuffer(buffer, 2, 1, sampleRate, 0, 0L)
        assertEquals(HandoverFeeder.FrameKind.RING, feeder.lastFrameKind)
        feeder.onBuffer(buffer, 2, 1, sampleRate, 0, 0L)
        assertEquals(HandoverFeeder.Phase.HANDOVER_PENDING, feeder.phase)
        feeder.onBuffer(buffer, 2, 1, sampleRate, frame, 0L)
        assertEquals(HandoverFeeder.Phase.COMPLETED, feeder.phase)
        assertEquals(1, finished.size)
        assertEquals(1, feeder.snapshotStats().liveFramesSent)
    }

    @Test
    fun `live bytes during the ring drain are counted and the stats expose every field`() {
        val source = FakeSource(buffered = 0)
        var finished = 0
        val feeder = feeder(
            source,
            liveDurationMs = 10,
            detectorReadChunkBytes = 320,
            onFinished = { finished++ },
        )
        val buffer = buffer()
        feeder.onBuffer(buffer, 2, 1, sampleRate, frame, 1234L)
        feeder.onBuffer(buffer, 2, 1, sampleRate, frame, 1234L)
        val stats = feeder.snapshotStats()
        assertEquals(stats, feeder.snapshotStats())
        assertEquals(16_000, stats.sampleRate)
        assertEquals(0, stats.drainFramesSent)
        assertEquals(0, stats.drainSamplesSent)
        assertEquals(0, stats.drainBytesSent)
        assertEquals(0, stats.warmupFramesSent)
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            stats.drainSha256,
        )
        assertEquals(0.0, stats.drainDurationMs, 1.0)
        assertEquals(0.0, stats.maxDrainPacingJitterMs, 1.0)
        assertEquals(1, stats.unexpectedLiveReadsDuringDrain)
        assertEquals(0, stats.handoverZeroReadFrames)
        assertTrue(stats.handoverDurationMs >= 0.0)
        assertTrue(stats.detectorStopDurationMs >= 0.0)
        assertEquals(320, stats.detectorReadChunkBytes)
        assertEquals(1, stats.liveFramesSent)
        assertEquals(160, stats.liveSamplesSent)
        assertEquals(frame, stats.liveBytesSent)
        assertTrue(stats.liveSha256.isNotEmpty())
        assertTrue(stats.livePrefixSha256.isNotEmpty())
        assertEquals(160, stats.livePrefixSamples)
        assertTrue(stats.liveDurationMs >= 0.0)
        assertTrue(stats.livePeakRms >= 0.0)
        assertEquals(1, stats.speakerUnmutedAtLiveFrame)
        assertTrue(stats.speakerUnmuteDelayActualMs >= -1.0)
        assertTrue(stats.combinedSha256.isNotEmpty())
        assertEquals("RING", stats.drainMode)
        assertEquals(0, stats.ringFramesSent)
        assertEquals(0, stats.ringBytesSent)
        assertTrue(stats.ringSha256.isNotEmpty())
        assertEquals(0, stats.ringBytesDropped)
        assertEquals(0, stats.ringBytesDroppedStart)
        assertEquals(0, stats.ringBytesDroppedEnd)
        assertEquals(5L, stats.ringWriterDroppedBytes)
        assertEquals(7L, stats.ringOverrunBytes)
        assertEquals(0, stats.ringResidualBytes)
        assertEquals(0, stats.ringBytesAddedDuringStop)
        assertEquals(0, stats.residualBytesSent)
        assertEquals(0, stats.residualBytesDropped)
        assertEquals(0, stats.liveBytesQueued)
        assertEquals(0, stats.liveBytesDropped)
        assertEquals(0, stats.ringSilenceSkippedBytes)
        assertEquals(0.0, stats.ringSilenceSkippedMs, 0.001)
        assertEquals(0.0, stats.ringDrainSpeed, 0.001)
        assertFalse(stats.ringDrainCapped)
        assertTrue(stats.ringVoiceReferenceDb.isNaN())
        assertTrue(stats.ringNoiseFloorDb.isNaN())
        assertEquals(null, stats.failureReason)
        assertEquals(1, finished)
    }
}
