package app.tsukumo.live.webrtc

import app.tsukumo.live.anillo.PcmRingBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Casos del alimentador en modo anillo, el unico que usa la app. */
class HandoverFeederRingModeTest {
    private val frame = 320
    private var clock = 1_000_000_000L

    @Test
    fun `ring then live keeps every byte and measures the handover`() {
        val captured = pcm(100, 1)
        val live = pcm(100, 101)
        var recording = false
        var initPending = true
        var speakerMuted = true
        val phases = mutableListOf<HandoverFeeder.Phase>()
        val feeder = feeder(
            ringOf(captured),
            liveDurationMs = 1_000,
            speakerUnmuteDelayMs = 300,
            detectorReadChunkBytes = 8 * frame,
            setAudioRecordEnabled = { recording = it },
            setSpeakerMute = { speakerMuted = it },
            onPhaseChanged = { phases += it },
        )
        val buf = buffer()
        val out = ByteArrayOutputStream()
        var liveSent = 0
        repeat(200) { iter ->
            var bytesRead = 0
            var captureNs = 0L
            if (recording) {
                if (initPending) {
                    clock += 45_000_000L
                    initPending = false
                }
                clock += HandoverFeeder.FRAME_NS
                put(buf, live.copyOfRange(liveSent * frame, (liveSent + 1) * frame))
                bytesRead = frame
                captureNs = clock
                liveSent++
            }
            if (iter < 130) assertTrue("iter=$iter", speakerMuted)
            feeder.onBuffer(buf, 2, 1, 16_000, bytesRead, captureNs)
            out.write(read(buf))
        }

        assertFalse(speakerMuted)
        assertEquals(
            listOf(
                HandoverFeeder.Phase.DRAINING_RING,
                HandoverFeeder.Phase.HANDOVER_PENDING,
                HandoverFeeder.Phase.LIVE,
                HandoverFeeder.Phase.COMPLETED,
            ),
            phases,
        )
        assertArrayEquals(captured + live, out.toByteArray())
        val stats = feeder.snapshotStats()
        assertEquals(100, stats.ringFramesSent)
        assertEquals(0, stats.unexpectedLiveReadsDuringDrain)
        assertEquals(0, stats.handoverZeroReadFrames)
        assertEquals(55.0, stats.handoverDurationMs, 0.01)
        assertEquals(8 * frame, stats.detectorReadChunkBytes)
        assertEquals(100, stats.liveFramesSent)
        assertEquals(16_000, stats.liveSamplesSent)
        assertEquals(100 * frame, stats.liveBytesSent)
        assertEquals(8_000, stats.livePrefixSamples)
        assertEquals(sha256(captured), stats.ringSha256)
        assertEquals(sha256(live), stats.liveSha256)
        assertEquals(sha256(live.copyOfRange(0, 50 * frame)), stats.livePrefixSha256)
        assertEquals(sha256(captured + live), stats.combinedSha256)
        assertEquals(31, stats.speakerUnmutedAtLiveFrame)
        assertEquals(300.0, stats.speakerUnmuteDelayActualMs, 0.01)
    }

    @Test
    fun `zero reads before the recorder answers are silence and stay out of live`() {
        val captured = pcm(2, 1)
        val live = pcm(10, 3)
        var enabledCalls = 0
        val feeder = feeder(
            ringOf(captured),
            liveDurationMs = 100,
            speakerUnmuteDelayMs = 30,
            setAudioRecordEnabled = { if (it) enabledCalls++ },
        )
        val buf = buffer()
        repeat(2) { feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L) }
        repeat(2) {
            dirty(buf)
            feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
            assertEquals(HandoverFeeder.FrameKind.HANDOVER_SILENCE, feeder.lastFrameKind)
            assertArrayEquals(ByteArray(frame), read(buf))
        }
        assertEquals(HandoverFeeder.Phase.HANDOVER_PENDING, feeder.phase)
        repeat(10) { i ->
            clock += HandoverFeeder.FRAME_NS
            put(buf, live.copyOfRange(i * frame, (i + 1) * frame))
            feeder.onBuffer(buf, 2, 1, 16_000, frame, clock)
        }

        val stats = feeder.snapshotStats()
        assertEquals(1, enabledCalls)
        assertEquals(2, stats.handoverZeroReadFrames)
        assertEquals(10, stats.liveFramesSent)
        assertEquals(sha256(live), stats.liveSha256)
        assertEquals(sha256(captured + live), stats.combinedSha256)
    }

    @Test
    fun `a format mismatch notifies once and writes silence`() {
        val failures = mutableListOf<String>()
        val feeder = feeder(ringOf(pcm(1, 1)), onFailed = { failures += it })
        val buf = buffer()
        dirty(buf)
        feeder.onBuffer(buf, 2, 2, 16_000, 0, 0L)
        assertArrayEquals(ByteArray(frame), read(buf))
        assertEquals(HandoverFeeder.Phase.FAILED, feeder.phase)
        assertEquals(HandoverFeeder.FrameKind.OTHER, feeder.lastFrameKind)

        for (size in listOf(4, 100, 640)) {
            val wrong = ByteBuffer.allocateDirect(size)
            dirty(wrong)
            feeder.onBuffer(wrong, 2, 1, 8_000, 0, 0L)
            assertArrayEquals(ByteArray(size), read(wrong))
        }
        feeder.fail("second")
        assertEquals(1, failures.size)
        assertTrue(failures.single().contains("no coincide"))
        assertTrue(failures.single().contains("channels=2"))
        assertEquals(1_234L, feeder.onBuffer(buf, 2, 2, 16_000, frame, 1_234L))
        assertEquals(HandoverFeeder.Phase.FAILED, feeder.phase)
    }

    @Test
    fun `a wrong rate or capacity is a format problem`() {
        val rate = feeder(ringOf(pcm(1, 1)))
        rate.onBuffer(buffer(), 2, 1, 8_000, 0, 0L)
        assertEquals(HandoverFeeder.Phase.FAILED, rate.phase)
        assertTrue(rate.failureReason!!.contains("rate=8000"))

        val capacity = feeder(ringOf(pcm(1, 1)))
        capacity.onBuffer(ByteBuffer.allocateDirect(100), 2, 1, 16_000, 0, 0L)
        assertEquals(HandoverFeeder.Phase.FAILED, capacity.phase)
        assertTrue(capacity.failureReason!!.contains("capacity=100"))
    }

    @Test
    fun `handover pacing resets its deadline after a long stall`() {
        val sleeps = mutableListOf<Long>()
        var stallNext = false
        val feeder = feeder(
            ringOf(pcm(1, 1)),
            nanoClock = {
                if (stallNext) {
                    stallNext = false
                    clock += 200_000_000L
                }
                clock
            },
            sleeper = {
                sleeps += it
                clock += it
            },
        )
        val buf = buffer()
        repeat(3) { feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L) }
        val sleepsBeforeStall = sleeps.size
        stallNext = true
        repeat(2) { feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L) }
        // La llamada atrasada no duerme; la siguiente vuelve a esperar una trama.
        assertEquals(sleepsBeforeStall + 1, sleeps.size)
        assertEquals(HandoverFeeder.FRAME_NS, sleeps.last())
    }

    @Test
    fun `an unmute delay of zero happens on the first live frame`() {
        var muted = true
        val feeder = feeder(ringOf(pcm(1, 1)), liveDurationMs = 40, setSpeakerMute = { muted = it })
        val buf = buffer()
        feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
        assertTrue(muted)
        clock += HandoverFeeder.FRAME_NS
        feeder.onBuffer(buf, 2, 1, 16_000, frame, clock)
        assertFalse(muted)
        val stats = feeder.snapshotStats()
        assertEquals(1, stats.speakerUnmutedAtLiveFrame)
        assertEquals(0.0, stats.speakerUnmuteDelayActualMs, 0.01)
    }

    @Test
    fun `a zero clock start does not report a speaker unmute delay`() {
        clock = 0L
        var zeroCallsRemaining = -1
        val feeder = feeder(
            ringOf(pcm(1, 1)),
            nanoClock = {
                if (zeroCallsRemaining == 0) clock = 1_000_000_000L
                if (zeroCallsRemaining > 0) zeroCallsRemaining -= 1
                clock
            },
        )
        val buf = buffer()
        feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
        zeroCallsRemaining = 3
        feeder.onBuffer(buf, 2, 1, 16_000, frame, 0L)
        val stats = feeder.snapshotStats()
        assertEquals(1, stats.speakerUnmutedAtLiveFrame)
        assertEquals(-1.0, stats.speakerUnmuteDelayActualMs, 0.0)
        assertFalse(stats.ringDrainCapped)
    }

    @Test
    fun `the constructor validates every numeric option`() {
        val invalid: List<() -> HandoverFeeder> = listOf(
            { feeder(ringOf(pcm(1, 1)), sampleRate = 0) },
            { feeder(ringOf(pcm(1, 1)), sampleRate = 150) },
            { feeder(ringOf(pcm(1, 1)), speakerUnmuteDelayMs = -10) },
            { feeder(ringOf(pcm(1, 1)), speakerUnmuteDelayMs = 15) },
            { feeder(ringOf(pcm(1, 1)), liveDurationMs = 0) },
            { feeder(ringOf(pcm(1, 1)), liveDurationMs = 15) },
            { feeder(ringOf(pcm(1, 1)), liveDurationMs = 100, speakerUnmuteDelayMs = 100) },
            { feeder(ringOf(pcm(1, 1)), liveDurationMs = 100, speakerUnmuteDelayMs = 300) },
            { feeder(ringOf(pcm(1, 1)), maxRingDelayMs = 0) },
            { feeder(ringOf(pcm(1, 1)), maxRingDelayMs = 15) },
            { feeder(ringOf(pcm(1, 1)), detectorReadChunkBytes = -1) },
            { feeder(ringOf(pcm(1, 1)), maxOverlapQueueMs = 0) },
            { feeder(ringOf(pcm(1, 1)), maxOverlapQueueMs = 15) },
            { feeder(ringOf(pcm(1, 1)), interactionWaitTimeoutMs = -1) },
            { feeder(ringOf(pcm(1, 1)), interactionWaitTimeoutMs = 15) },
            { feeder(ringOf(pcm(1, 1)), ringGainDb = -0.1) },
            { feeder(ringOf(pcm(1, 1)), ringDrainSpeed = 0.0) },
            { feeder(ringOf(pcm(1, 1)), ringDrainSpeed = -1.0) },
            { feeder(ringOf(pcm(1, 1)), ringDrainCapMs = 0) },
            { feeder(ringOf(pcm(1, 1)), ringDrainCapMs = 15) },
        )
        for (build in invalid) {
            assertThrows(IllegalArgumentException::class.java) { build() }
        }
    }

    @Test
    fun `failing from the live phase callback skips completion`() {
        val failures = mutableListOf<String>()
        var finished = 0
        lateinit var feeder: HandoverFeeder
        feeder = feeder(
            ringOf(pcm(1, 1)),
            liveDurationMs = 10,
            onPhaseChanged = { if (it == HandoverFeeder.Phase.LIVE) feeder.fail("from live") },
            onFailed = { failures += it },
            onFinished = { finished++ },
        )
        drainThenOneLiveFrame(feeder)
        assertEquals(HandoverFeeder.Phase.FAILED, feeder.phase)
        assertEquals(1, feeder.snapshotStats().liveFramesSent)
        assertEquals(0, finished)
        assertTrue(failures.contains("from live"))
    }

    @Test
    fun `finishing from the live phase callback skips the live completion`() {
        var finished = 0
        var completedEvents = 0
        lateinit var feeder: HandoverFeeder
        feeder = feeder(
            ringOf(pcm(1, 1)),
            liveDurationMs = 10,
            onPhaseChanged = {
                if (it == HandoverFeeder.Phase.LIVE) feeder.finish()
                if (it == HandoverFeeder.Phase.COMPLETED) completedEvents++
            },
            onFinished = { finished++ },
        )
        drainThenOneLiveFrame(feeder)
        assertEquals(HandoverFeeder.Phase.COMPLETED, feeder.phase)
        assertEquals(1, feeder.snapshotStats().liveFramesSent)
        assertEquals(1, finished)
        assertEquals(1, completedEvents)
    }

    @Test
    fun `finishing from the completed phase callback does not notify twice`() {
        var finished = 0
        lateinit var feeder: HandoverFeeder
        feeder = feeder(
            ringOf(pcm(1, 1)),
            liveDurationMs = 10,
            onPhaseChanged = { if (it == HandoverFeeder.Phase.COMPLETED) feeder.finish() },
            onFinished = { finished++ },
        )
        drainThenOneLiveFrame(feeder)
        assertEquals(HandoverFeeder.Phase.COMPLETED, feeder.phase)
        assertEquals(1, finished)
    }

    @Test
    fun `finish is idempotent and a completed feeder paces silence`() {
        var sleeps = 0
        var finished = 0
        val feeder = feeder(
            ringOf(pcm(1, 1)),
            liveDurationMs = HandoverFeeder.DEFAULT_LIVE_DURATION_MS,
            sleeper = {
                sleeps++
                clock += it
            },
            onFinished = { finished++ },
        )
        assertEquals(frame, feeder.frameBytes)
        assertEquals(1_000, feeder.targetLiveFrames)
        val buf = buffer()
        repeat(2) { feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L) }

        val stats = feeder.finish()
        assertEquals(stats, feeder.finish())
        assertEquals(1, finished)
        feeder.fail("late")
        assertEquals(null, feeder.failureReason)
        repeat(3) {
            dirty(buf)
            feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
            assertArrayEquals(ByteArray(frame), read(buf))
        }
        assertTrue(sleeps >= 2)
        assertEquals(HandoverFeeder.FrameKind.OTHER, feeder.lastFrameKind)
        assertEquals(HandoverFeeder.Phase.COMPLETED, feeder.phase)
    }

    @Test
    fun `finishing a failed feeder keeps the failure and does not notify completion`() {
        var finished = 0
        val feeder = feeder(ringOf(pcm(1, 1)), onFinished = { finished++ })
        feeder.fail("boom")
        val stats = feeder.finish()
        assertEquals(HandoverFeeder.Phase.FAILED, feeder.phase)
        assertEquals("boom", stats.failureReason)
        assertEquals(0, finished)
    }

    @Test
    fun `full scale samples leave the ring unchanged with the default gain`() {
        val captured = ByteArray(frame * 3) { i ->
            when (i % 4) {
                0 -> 0xFF.toByte()
                1 -> 0x7F.toByte()
                2 -> 0x00
                else -> 0x80.toByte()
            }
        }
        val feeder = feeder(ringOf(captured))
        val buf = buffer()
        val out = ByteArrayOutputStream()
        repeat(3) {
            feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
            out.write(read(buf))
        }
        assertArrayEquals(captured, out.toByteArray())
    }

    @Test
    fun `audio appended during an unpaced drain is sent before the handover`() {
        val first = pcm(3, 1)
        val later = pcm(2, 4)
        val ring = ringOf(first)
        val feeder = feeder(ring)
        val buf = buffer()
        val out = ByteArrayOutputStream()
        var guard = 0
        while (feeder.phase == HandoverFeeder.Phase.DRAINING_RING && guard < 20) {
            feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
            out.write(read(buf))
            if (guard == 0) ring.pcm.append(later, 0, later.size)
            guard++
        }
        assertEquals(HandoverFeeder.Phase.HANDOVER_PENDING, feeder.phase)
        assertEquals(5, guard)
        assertArrayEquals(first + later, out.toByteArray())
    }

    @Test
    fun `the unmute does not wait on the signaling thread with the state lock`() {
        val signaling = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "test-signaling-feeder").apply { isDaemon = true }
        }
        val signalingReady = CountDownLatch(1)
        val signalingDone = CountDownLatch(1)
        val callbackEntered = CountDownLatch(1)
        val feederDone = CountDownLatch(1)
        val feeder = feeder(
            ringOf(pcm(1, 1)),
            liveDurationMs = 500,
            speakerUnmuteDelayMs = 300,
            setRemotePlayoutEnabled = { enabled ->
                // La pista espera al hilo de senalizacion, como MediaStreamTrack.setEnabled.
                if (enabled) {
                    callbackEntered.countDown()
                    runCatching { signalingDone.await(3, TimeUnit.SECONDS) }
                }
            },
        )
        try {
            signaling.submit {
                signalingReady.countDown()
                callbackEntered.await(3, TimeUnit.SECONDS)
                feeder.noteInteractionConnected()
                feeder.snapshotStats()
                signalingDone.countDown()
            }
            assertTrue(signalingReady.await(2, TimeUnit.SECONDS))
            val feederThread = Thread {
                val buf = buffer()
                var guard = 0
                while (feeder.phase != HandoverFeeder.Phase.COMPLETED && guard < 300) {
                    clock += HandoverFeeder.FRAME_NS
                    val liveBytes = if (feeder.phase == HandoverFeeder.Phase.DRAINING_RING) 0 else frame
                    feeder.onBuffer(buf, 2, 1, 16_000, liveBytes, clock)
                    guard++
                }
                feederDone.countDown()
            }
            feederThread.start()
            assertTrue(
                "el desilenciado no puede quedar esperando al hilo de senalizacion",
                feederDone.await(2, TimeUnit.SECONDS),
            )
            feederThread.join(2_000)
            assertEquals(HandoverFeeder.Phase.COMPLETED, feeder.phase)
        } finally {
            signaling.shutdownNow()
        }
    }

    private class Ring(
        val pcm: PcmRingBuffer,
        source: HandoverFeeder.RingFrameSource,
    ) : HandoverFeeder.RingFrameSource by source

    private fun ringOf(audio: ByteArray): Ring {
        val ring = PcmRingBuffer(frame * 200)
        ring.append(audio, 0, audio.size)
        return Ring(ring, PcmRingFrameSource.fromOldest(ring))
    }

    private fun feeder(
        ring: HandoverFeeder.RingFrameSource,
        sampleRate: Int = 16_000,
        liveDurationMs: Int? = 10_000,
        speakerUnmuteDelayMs: Int = 0,
        maxRingDelayMs: Int = 2_000,
        detectorReadChunkBytes: Int = 0,
        maxOverlapQueueMs: Int = 200,
        interactionWaitTimeoutMs: Int = 30_000,
        ringGainDb: Double = 0.0,
        ringDrainSpeed: Double = 1.5,
        ringDrainCapMs: Int = 21_000,
        setAudioRecordEnabled: (Boolean) -> Unit = {},
        setSpeakerMute: (Boolean) -> Unit = {},
        setRemotePlayoutEnabled: (Boolean) -> Unit = {},
        nanoClock: () -> Long = { clock },
        sleeper: (Long) -> Unit = { clock += it },
        onPhaseChanged: (HandoverFeeder.Phase) -> Unit = {},
        onFailed: (String) -> Unit = {},
        onFinished: (HandoverStats) -> Unit = {},
    ) = HandoverFeeder(
        sampleRate = sampleRate,
        liveDurationMs = liveDurationMs,
        speakerUnmuteDelayMs = speakerUnmuteDelayMs,
        ring = ring,
        maxRingDelayMs = maxRingDelayMs,
        detectorReadChunkBytes = detectorReadChunkBytes,
        maxOverlapQueueMs = maxOverlapQueueMs,
        interactionWaitTimeoutMs = interactionWaitTimeoutMs,
        ringGainDb = ringGainDb,
        ringDrainSpeed = ringDrainSpeed,
        ringDrainCapMs = ringDrainCapMs,
        setAudioRecordEnabled = setAudioRecordEnabled,
        setSpeakerMute = setSpeakerMute,
        setRemotePlayoutEnabled = setRemotePlayoutEnabled,
        nanoClock = nanoClock,
        sleeper = sleeper,
        onPhaseChanged = onPhaseChanged,
        onFailed = onFailed,
        onFinished = onFinished,
    )

    private fun drainThenOneLiveFrame(feeder: HandoverFeeder) {
        val buf = buffer()
        feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
        feeder.onBuffer(buf, 2, 1, 16_000, frame, 0L)
    }

    private fun buffer() = ByteBuffer.allocateDirect(frame)

    private fun pcm(frames: Int, seed: Int) = ByteArray(frames * frame) { i -> (seed + i / frame + i % 7).toByte() }

    private fun dirty(buf: ByteBuffer) = put(buf, ByteArray(buf.capacity()) { 0x5A })

    private fun put(buf: ByteBuffer, bytes: ByteArray) {
        buf.clear()
        buf.put(bytes)
        buf.rewind()
    }

    private fun read(buf: ByteBuffer): ByteArray {
        val out = ByteArray(buf.capacity())
        val dup = buf.duplicate()
        dup.clear()
        dup.get(out)
        return out
    }

    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
