package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer

class HandoverFeederRequestedTest {
    private val sampleRate = 16_000
    private val frame = 320
    private var clock = 1_000_000_000L

    private class Source(
        var buffered: Int,
        private val dropAllOnPollUpTo: Boolean = false,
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
            if (buffered < dest.size) return false
            dest.fill(0)
            buffered -= dest.size
            return true
        }

        override fun pollUpTo(dest: ByteArray, maxBytes: Int): Int {
            if (dropAllOnPollUpTo) {
                buffered = 0
                return 0
            }
            val max = minOf(maxBytes, dest.size, buffered) and 1.inv()
            if (max <= 0) return 0
            dest.fill(0, 0, max)
            buffered -= max
            return max
        }
    }

    private fun feeder(
        source: Source,
        liveDurationMs: Int? = 10_000,
        speakerUnmuteDelayMs: Int = 0,
        onStopDetector: () -> Unit = {},
    ) = HandoverFeeder(
        sampleRate = sampleRate,
        liveDurationMs = liveDurationMs,
        speakerUnmuteDelayMs = speakerUnmuteDelayMs,
        ring = source,
        ringPacing = false,
        setAudioRecordEnabled = {},
        setSpeakerMute = {},
        nanoClock = { clock },
        sleeper = { clock += it },
        onStopDetector = onStopDetector,
    )

    private fun buffer() = ByteBuffer.allocateDirect(frame)

    @Test
    fun `a queued frame emitted with live bytes uses both capture timestamp arms`() {
        val source = Source(buffered = frame)
        val feeder = feeder(source, onStopDetector = { source.buffered += 2 * frame })
        feeder.onBuffer(buffer(), 2, 1, sampleRate, 0, 0L)
        feeder.onBuffer(buffer(), 2, 1, sampleRate, frame, 1_234L)
        feeder.onBuffer(buffer(), 2, 1, sampleRate, frame, 0L)
        feeder.onBuffer(buffer(), 2, 1, sampleRate, 0, 0L)
        assertEquals(2 * frame, feeder.snapshotStats().residualBytesSent)
    }

    @Test
    fun `a zero-copy partial residual with no tail drops nothing`() {
        val source = Source(buffered = frame, dropAllOnPollUpTo = true)
        val feeder = feeder(source, onStopDetector = { source.buffered = 3 })
        feeder.onBuffer(buffer(), 2, 1, sampleRate, 0, 0L)
        assertEquals(0, feeder.snapshotStats().residualBytesDropped)
        assertEquals(HandoverFeeder.Phase.HANDOVER_PENDING, feeder.phase)
    }

    @Test
    fun `a live frame while the speaker is still muted keeps the actual delay unknown`() {
        val source = Source(buffered = frame)
        val feeder = feeder(source, liveDurationMs = 1_000, speakerUnmuteDelayMs = 300)
        feeder.onBuffer(buffer(), 2, 1, sampleRate, 0, 0L)
        feeder.onBuffer(buffer(), 2, 1, sampleRate, frame, 0L)
        val stats = feeder.snapshotStats()
        assertEquals(-1, stats.speakerUnmutedAtLiveFrame)
        assertEquals(-1.0, stats.speakerUnmuteDelayActualMs, 0.0)
        feeder.finish()
    }

    @Test
    fun `finishing after only the drain reports no live duration`() {
        val source = Source(buffered = frame)
        val feeder = feeder(source, liveDurationMs = null)
        feeder.onBuffer(buffer(), 2, 1, sampleRate, 0, 0L)
        val stats = feeder.finish()
        assertEquals(0.0, stats.liveDurationMs, 0.0)
        assertEquals(0, stats.liveFramesSent)
    }
}
