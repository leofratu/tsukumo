package app.tsukumo.live.webrtc

import app.tsukumo.live.anillo.PcmRingBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest

class HandoverFeederRingGateTest {
    private val frame = 320

    @Test
    fun ringDoesNotDrainUntilInteractionConnected() {
        val ring = PcmRingBuffer(PcmRingBuffer.capacityFor(PcmRingBuffer.LIVE_BUFFER_SECONDS))
        val captured = framesOf(5) { 0x10 + it }
        ring.append(captured, 0, captured.size)

        var clockNs = 1_000_000_000L
        var ringFramesDuringWait = 0
        var detectorStopped = false
        val feeder = buildFeeder(
            ring = ring,
            clock = { clockNs },
            sleep = { clockNs += it },
            onStopDetector = { detectorStopped = true },
            awaitInteraction = true,
        )
        feeder.notePeerConnected()

        val buf = ByteBuffer.allocateDirect(frame)
        repeat(50) {
            feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
            if (feeder.lastFrameKind == HandoverFeeder.FrameKind.RING) ringFramesDuringWait++
        }
        assertEquals(0, ringFramesDuringWait)
        assertEquals(HandoverFeeder.Phase.DRAINING_RING, feeder.phase)
        assertEquals(0, feeder.snapshotStats().ringFramesSent)
        assertFalse(detectorStopped)

        feeder.noteInteractionConnected()
        val sent = drainUntilHandover(feeder, buf)
        assertEquals(captured.size, sent.size)
        assertArrayEquals(captured, sent)
        assertEquals(sha256Hex(captured), feeder.snapshotStats().ringSha256)
        assertEquals(HandoverFeeder.GATE_EVENT, feeder.drainGateReason)
        assertTrue(detectorStopped)
    }

    @Test
    fun signalBeforeTheFirstCallbackDrainsImmediately() {
        val ring = PcmRingBuffer(PcmRingBuffer.capacityFor(PcmRingBuffer.LIVE_BUFFER_SECONDS))
        ring.append(framesOf(1) { 0x21 }, 0, frame)
        var clockNs = 2_000_000_000L
        val feeder = buildFeeder(
            ring = ring,
            clock = { clockNs },
            sleep = { clockNs += it },
            awaitInteraction = true,
        )
        feeder.notePeerConnected()
        feeder.noteInteractionConnected()

        val buf = ByteBuffer.allocateDirect(frame)
        val sent = drainUntilHandover(feeder, buf)
        assertEquals(frame, sent.size)
        assertEquals(HandoverFeeder.GATE_EVENT, feeder.drainGateReason)
        assertEquals(1, feeder.snapshotStats().ringFramesSent)
    }

    @Test
    fun thirtySecondDeadlineDrainsWhenTheEventNeverArrives() {
        val ring = PcmRingBuffer(PcmRingBuffer.capacityFor(PcmRingBuffer.LIVE_BUFFER_SECONDS))
        val captured = framesOf(3) { 0x30 + it }
        ring.append(captured, 0, captured.size)
        var clockNs = 3_000_000_000L
        val feeder = buildFeeder(
            ring = ring,
            clock = { clockNs },
            sleep = { clockNs += it },
            awaitInteraction = true,
        )
        feeder.notePeerConnected()
        val buf = ByteBuffer.allocateDirect(frame)

        clockNs += 29_990_000_000L
        feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
        assertEquals(0, feeder.snapshotStats().ringFramesSent)
        assertTrue(feeder.drainGateReason == null)

        clockNs += 10_000_000L
        val sent = drainUntilHandover(feeder, buf)
        assertEquals(sha256Hex(captured), feeder.snapshotStats().ringSha256)
        assertArrayEquals(captured, sent)
        assertEquals(HandoverFeeder.GATE_TIMEOUT, feeder.drainGateReason)
    }

    @Test
    fun eventArrivingAfterTheTimeoutDoesNotDrainAgain() {
        val ring = PcmRingBuffer(PcmRingBuffer.capacityFor(PcmRingBuffer.LIVE_BUFFER_SECONDS))
        val captured = framesOf(2) { 0x40 + it }
        ring.append(captured, 0, captured.size)
        var clockNs = 4_000_000_000L
        val feeder = buildFeeder(
            ring = ring,
            clock = { clockNs },
            sleep = { clockNs += it },
            awaitInteraction = true,
        )
        feeder.notePeerConnected()
        clockNs += 30_100_000_000L
        val buf = ByteBuffer.allocateDirect(frame)
        val first = drainUntilHandover(feeder, buf)
        assertEquals(sha256Hex(captured), feeder.snapshotStats().ringSha256)

        feeder.noteInteractionConnected()
        repeat(5) { feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L) }
        assertEquals(first.size, feeder.snapshotStats().ringBytesSent)
        assertEquals(HandoverFeeder.GATE_TIMEOUT, feeder.drainGateReason)
    }

    @Test
    fun peerConnectedRestartsTheDeadlineEvenAfterAnEarlierCallback() {
        val ring = PcmRingBuffer(PcmRingBuffer.capacityFor(PcmRingBuffer.LIVE_BUFFER_SECONDS))
        val captured = framesOf(2) { 0x60 + it }
        ring.append(captured, 0, captured.size)
        var clockNs = 7_000_000_000L
        val feeder = buildFeeder(
            ring = ring,
            clock = { clockNs },
            sleep = { clockNs += it },
            awaitInteraction = true,
        )
        val buf = ByteBuffer.allocateDirect(frame)
        // Un callback llega antes que las senales de la sesion: abre el plazo.
        feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
        clockNs += 2_000_000_000L
        // CONNECTED se marca despues y reinicia el plazo desde aqui.
        feeder.notePeerConnected()

        clockNs += 29_990_000_000L
        feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
        assertEquals(0, feeder.snapshotStats().ringFramesSent)
        assertTrue(feeder.drainGateReason == null)

        clockNs += 10_000_000L
        val sent = drainUntilHandover(feeder, buf)
        assertEquals(sha256Hex(captured), feeder.snapshotStats().ringSha256)
        assertArrayEquals(captured, sent)
        assertEquals(HandoverFeeder.GATE_TIMEOUT, feeder.drainGateReason)
    }

    @Test
    fun repeatedPeerConnectedCallsDoNotExtendTheDeadline() {
        val ring = PcmRingBuffer(PcmRingBuffer.capacityFor(PcmRingBuffer.LIVE_BUFFER_SECONDS))
        val captured = framesOf(1) { 0x70 }
        ring.append(captured, 0, captured.size)
        var clockNs = 8_000_000_000L
        val feeder = buildFeeder(
            ring = ring,
            clock = { clockNs },
            sleep = { clockNs += it },
            awaitInteraction = true,
        )
        val buf = ByteBuffer.allocateDirect(frame)
        feeder.notePeerConnected()
        clockNs += 29_990_000_000L
        feeder.notePeerConnected()
        clockNs += 20_000_000L

        val sent = drainUntilHandover(feeder, buf)
        assertArrayEquals(captured, sent)
        assertEquals(HandoverFeeder.GATE_TIMEOUT, feeder.drainGateReason)
    }

    @Test
    fun interactionConnectedDoesNotWaitForTheAudioLock() {
        val ring = PcmRingBuffer(PcmRingBuffer.capacityFor(PcmRingBuffer.LIVE_BUFFER_SECONDS))
        ring.append(framesOf(1) { 0x22 }, 0, frame)
        var clockNs = 9_000_000_000L
        val inSleeper = java.util.concurrent.CountDownLatch(1)
        val releaseSleep = java.util.concurrent.CountDownLatch(1)
        val feeder = buildFeeder(
            ring = ring,
            clock = { clockNs },
            sleep = {
                inSleeper.countDown()
                releaseSleep.await(2, java.util.concurrent.TimeUnit.SECONDS)
                clockNs += it
            },
            awaitInteraction = true,
        )
        val buf = ByteBuffer.allocateDirect(frame)
        val audioThread = Thread {
            // El segundo callback duerme con stateLock retenido.
            repeat(2) { feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L) }
        }
        audioThread.start()
        assertTrue(inSleeper.await(2, java.util.concurrent.TimeUnit.SECONDS))

        val signaling = Thread { feeder.noteInteractionConnected() }
        signaling.start()
        signaling.join(1_000)
        val finishedWithoutTheLock = !signaling.isAlive
        releaseSleep.countDown()
        audioThread.join(2_000)
        assertTrue("noteInteractionConnected no debe esperar a stateLock", finishedWithoutTheLock)
    }

    @Test
    fun voiceSessionsApplyTheFixedRingGain() {
        val ring = PcmRingBuffer(PcmRingBuffer.capacityFor(PcmRingBuffer.LIVE_BUFFER_SECONDS))
        val captured = framesOf(3) { 0x08 + it }
        ring.append(captured, 0, captured.size)
        var clockNs = 10_000_000_000L
        val feeder = buildFeeder(
            ring = ring,
            clock = { clockNs },
            sleep = { clockNs += it },
            awaitInteraction = true,
            ringGainDb = RingAudioGain.FIXED_GAIN_DB,
        )
        feeder.notePeerConnected()
        val buf = ByteBuffer.allocateDirect(frame)
        val sent = drainUntilHandover(feeder, buf)
        assertArrayEquals(RingAudioGain.applyGain(captured, gainDb = RingAudioGain.FIXED_GAIN_DB), sent)
        assertEquals(sha256Hex(captured), feeder.snapshotStats().ringSha256)
    }

    @Test
    fun closeDuringTheWaitFinishesWithoutDrainingTheRing() {
        val ring = PcmRingBuffer(PcmRingBuffer.capacityFor(PcmRingBuffer.LIVE_BUFFER_SECONDS))
        ring.append(framesOf(4) { 0x50 }, 0, frame * 4)
        var clockNs = 5_000_000_000L
        var finished = 0
        val feeder = buildFeeder(
            ring = ring,
            clock = { clockNs },
            sleep = { clockNs += it },
            awaitInteraction = true,
            onFinished = { finished++ },
        )
        feeder.notePeerConnected()
        val buf = ByteBuffer.allocateDirect(frame)
        repeat(10) { feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L) }

        val stats = feeder.finish()
        assertEquals(HandoverFeeder.Phase.COMPLETED, feeder.phase)
        assertEquals(1, finished)
        assertEquals(0, stats.ringFramesSent)
        assertEquals(0, feeder.drainStartedAtNs)
    }

    @Test
    fun twentySecondConnectionWaitKeepsTheRingAndDoesNotDrainBeforeTheEvent() {
        val ring = PcmRingBuffer(PcmRingBuffer.capacityFor(PcmRingBuffer.LIVE_BUFFER_SECONDS))
        val captured = framesOf(2_000) { it }
        ring.append(captured, 0, captured.size)
        var clockNs = 12_000_000_000L
        val feeder = buildFeeder(
            ring = ring,
            clock = { clockNs },
            sleep = { clockNs += it },
            awaitInteraction = true,
        )
        feeder.notePeerConnected()
        clockNs += 20_000_000_000L
        val buf = ByteBuffer.allocateDirect(frame)
        feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
        assertEquals("no debe vaciar antes de interaction.connected", 0, feeder.snapshotStats().ringFramesSent)
        assertEquals(HandoverFeeder.Phase.DRAINING_RING, feeder.phase)
        assertTrue(feeder.drainGateReason == null)

        feeder.noteInteractionConnected()
        val sent = drainUntilHandover(feeder, buf)
        val stats = feeder.snapshotStats()
        assertEquals(HandoverFeeder.GATE_EVENT, feeder.drainGateReason)
        assertEquals(0, stats.ringBytesDropped)
        assertEquals(captured.size, sent.size)
        assertEquals(sha256Hex(captured), stats.ringSha256)
        assertArrayEquals(captured, sent)
    }

    @Test
    fun elevenSecondWaitKeepsTheStartOfTheCommand() {
        val ring = PcmRingBuffer(PcmRingBuffer.capacityFor(PcmRingBuffer.LIVE_BUFFER_SECONDS))
        // 8 s de conexion + 3 s de espera: 11 s de audio ya en el anillo.
        val captured = framesOf(1_100) { it }
        ring.append(captured, 0, captured.size)
        var clockNs = 6_000_000_000L
        val feeder = buildFeeder(
            ring = ring,
            clock = { clockNs },
            sleep = { clockNs += it },
            awaitInteraction = true,
        )
        feeder.notePeerConnected()
        clockNs += 11_000_000_000L

        val buf = ByteBuffer.allocateDirect(frame)
        val sent = drainUntilHandover(feeder, buf)
        val stats = feeder.snapshotStats()
        assertEquals(1_100, stats.ringFramesSent)
        assertEquals(0, stats.ringBytesDropped)
        assertEquals(captured.size, sent.size)
        assertEquals(sha256Hex(captured), stats.ringSha256)
        assertArrayEquals(captured, sent)
        assertEquals(HandoverFeeder.GATE_TIMEOUT, feeder.drainGateReason)
    }

    @Test
    fun aLateCallbackRestartsTheSilenceDeadlineInsteadOfBurstingToCatchUp() {
        val ring = PcmRingBuffer(PcmRingBuffer.capacityFor(PcmRingBuffer.LIVE_BUFFER_SECONDS))
        var clockNs = 1_000_000_000L
        val sleeps = mutableListOf<Long>()
        val feeder = buildFeeder(
            ring = ring,
            clock = { clockNs },
            sleep = {
                sleeps += it
                clockNs += it
            },
            awaitInteraction = true,
        )
        feeder.notePeerConnected()
        val buf = ByteBuffer.allocateDirect(frame)

        feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
        clockNs += 200_000_000L
        feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
        feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)

        assertEquals(listOf(HandoverFeeder.FRAME_NS), sleeps)
    }

    private fun buildFeeder(
        ring: PcmRingBuffer,
        clock: () -> Long,
        sleep: (Long) -> Unit,
        awaitInteraction: Boolean,
        ringGainDb: Double = 0.0,
        onStopDetector: () -> Unit = {},
        onFinished: (HandoverStats) -> Unit = {},
    ): HandoverFeeder = HandoverFeeder(
        sampleRate = 16_000,
        liveDurationMs = null,
        speakerUnmuteDelayMs = 300,
        ring = PcmRingFrameSource.fromOldest(ring),
        maxRingDelayMs = HandoverFeeder.DEFAULT_MAX_RING_DELAY_MS,
        awaitInteractionConnected = awaitInteraction,
        ringGainDb = ringGainDb,
        onStopDetector = onStopDetector,
        setAudioRecordEnabled = {},
        setSpeakerMute = {},
        nanoClock = clock,
        sleeper = sleep,
        onFinished = onFinished,
    )

    private fun drainUntilHandover(feeder: HandoverFeeder, buf: ByteBuffer): ByteArray {
        val out = ByteArrayOutputStream()
        var guard = 0
        while (feeder.phase == HandoverFeeder.Phase.DRAINING_RING && guard < 5_000) {
            feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
            if (feeder.lastFrameKind == HandoverFeeder.FrameKind.RING) {
                out.write(readBuffer(buf))
            }
            guard++
        }
        return out.toByteArray()
    }

    private fun framesOf(count: Int, value: (Int) -> Int): ByteArray =
        ByteArray(count * frame) { i -> ((value(i / frame) + i) and 0xFF).toByte() }

    private fun readBuffer(buf: ByteBuffer): ByteArray {
        val out = ByteArray(buf.capacity())
        val dup = buf.duplicate()
        dup.clear()
        dup.get(out)
        return out
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val hex = StringBuilder(digest.size * 2)
        for (b in digest) hex.append(String.format("%02x", b))
        return hex.toString()
    }

    private fun assertArrayEquals(expected: ByteArray, actual: ByteArray) {
        assertEquals(expected.size, actual.size)
        for (i in expected.indices) {
            assertEquals("byte $i", expected[i], actual[i])
        }
    }
}
