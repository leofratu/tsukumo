package app.tsukumo.live.webrtc

import app.tsukumo.live.anillo.PcmRingBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

class HandoverFeederMainTest {
    @Test
    fun ringDrainPreservesPreRollAndSpeechDuringConnectAndUnmutesAt300ms() {
        val frame = 320 // 10 ms @ 16 kHz PCM16
        val ring = PcmRingBuffer(PcmRingBuffer.capacityFor(PcmRingBuffer.LIVE_BUFFER_SECONDS))

        // Audio previo al pre-roll (1 s) que NO debe enviarse.
        ring.append(ByteArray(frame * 100) { 0x11 }, 0, frame * 100)

        // Pre-roll completo (150 tramas) justo antes de la deteccion.
        val preRollFrames = PcmRingBuffer.WAKE_PRE_ROLL_BYTES / frame
        val preRoll = ByteArray(PcmRingBuffer.WAKE_PRE_ROLL_BYTES) { i -> ((i + 1) and 0x7F).toByte() }
        ring.append(preRoll, 0, preRoll.size)

        // Cursor abierto en el instante de la palabra clave.
        val source = PcmRingFrameSource.fromTail(ring, PcmRingBuffer.WAKE_PRE_ROLL_BYTES)

        // 400 ms de orden hablada mientras WebRTC crea oferta y conecta ICE.
        val postTrigger = ByteArray(frame * 40) { i -> ((i + 53) and 0x7F).toByte() }
        ring.append(postTrigger, 0, postTrigger.size)

        var clockNs = 1_000_000_000L
        var useAudioRecord = false
        var speakerMuted = true
        var remotePlayoutEnabled = true
        var detectorStopped = false
        val phases = mutableListOf<HandoverFeeder.Phase>()
        var finishedStats: HandoverStats? = null

        val feeder = HandoverFeeder(
            sampleRate = 16_000,
            liveDurationMs = 500,
            speakerUnmuteDelayMs = 300,
            ring = source,
            maxRingDelayMs = 10_000,
            onStopDetector = { detectorStopped = true },
            detectorReadChunkBytes = frame * 8,
            setAudioRecordEnabled = { useAudioRecord = it },
            setSpeakerMute = { speakerMuted = it },
            setRemotePlayoutEnabled = { remotePlayoutEnabled = it },
            nanoClock = { clockNs },
            sleeper = { clockNs += it },
            onPhaseChanged = { phases.add(it) },
            onFinished = { finishedStats = it },
        )

        assertTrue(speakerMuted)
        assertFalse(remotePlayoutEnabled)

        val buf = ByteBuffer.allocateDirect(frame)
        val drainedOut = ByteArrayOutputStream()

        // Vaciado de pre-roll + 40 tramas de orden.
        var guard = 0
        while (feeder.phase == HandoverFeeder.Phase.DRAINING_RING && guard < 200) {
            assertFalse(remotePlayoutEnabled)
            feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
            drainedOut.write(readBuffer(buf))
            guard++
        }

        assertEquals(preRollFrames + 40, guard)
        assertTrue(detectorStopped)
        assertTrue(useAudioRecord)
        assertEquals(HandoverFeeder.Phase.HANDOVER_PENDING, feeder.phase)
        assertFalse(remotePlayoutEnabled)

        val expectedCaptured = preRoll + postTrigger
        val expectedDrained = expectedCaptured
        assertArrayEquals(expectedDrained, drainedOut.toByteArray())
        assertEquals(sha256Hex(expectedCaptured), feeder.snapshotStats().ringSha256)

        // 50 tramas en vivo (500 ms). La pista remota se habilita en la trama 31 (300 ms).
        for (i in 0 until 50) {
            clockNs += HandoverFeeder.FRAME_NS
            buf.clear()
            buf.put(makeLiveFrame(i, frame))
            if (i < 30) {
                assertFalse("La pista remota debe seguir deshabilitada en i=$i", remotePlayoutEnabled)
            }
            feeder.onBuffer(buf, 2, 1, 16_000, frame, clockNs)
        }

        assertTrue(remotePlayoutEnabled)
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
        val stats = finishedStats
        assertNotNull(stats)
        assertEquals(preRollFrames + 40, stats!!.ringFramesSent)
        assertEquals(expectedDrained.size, stats.ringBytesSent)
        assertEquals(0, stats.ringBytesDropped)
        assertEquals(0L, stats.ringOverrunBytes)
        assertEquals(31, stats.speakerUnmutedAtLiveFrame)
        assertEquals(300.0, stats.speakerUnmuteDelayActualMs, 0.01)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsRingCapacitySmallerThanMaxRingDelay() {
        val tinyRing = PcmRingBuffer(PcmRingBuffer.capacityFor(1))
        HandoverFeeder(
            sampleRate = 16_000,
            liveDurationMs = 500,
            speakerUnmuteDelayMs = 300,
            ring = PcmRingFrameSource.fromTail(tinyRing),
            maxRingDelayMs = 10_000,
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
        )
    }

    @Test
    fun pacesInFailedStateWhenAudioRecordDisabled() {
        val frame = 320
        val ring = PcmRingBuffer(frame * 20)
        var clockNs = 10_000_000L
        val sleeps = mutableListOf<Long>()

        val feeder = HandoverFeeder(
            sampleRate = 16_000,
            liveDurationMs = 500,
            speakerUnmuteDelayMs = 300,
            ring = PcmRingFrameSource.fromOldest(ring),
            maxRingDelayMs = 200,
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
            nanoClock = { clockNs },
            sleeper = { waitNs ->
                sleeps += waitNs
                clockNs += waitNs
            },
        )

        feeder.fail("error simulado")
        assertEquals(HandoverFeeder.Phase.FAILED, feeder.phase)

        val buf = ByteBuffer.allocateDirect(frame)
        // Primera llamada en FAILED inicializa deadline; siguientes 3 deben dormir 10 ms cada una.
        repeat(4) {
            feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
            assertArrayEquals(ByteArray(frame), readBuffer(buf))
        }
        assertEquals(3, sleeps.size)
        assertTrue(sleeps.all { it == HandoverFeeder.FRAME_NS })

        // Si AudioRecord entrega bytes (bytesRead > 0), no debe dormir.
        val countBeforeLiveRead = sleeps.size
        feeder.onBuffer(buf, 2, 1, 16_000, frame, clockNs + HandoverFeeder.FRAME_NS)
        assertEquals(countBeforeLiveRead, sleeps.size)
    }

    @Test
    fun pacesOnFormatMismatchFailureWhenBytesReadIsZero() {
        val frame = 320
        val ring = PcmRingBuffer(frame * 20)
        var clockNs = 0L
        val sleeps = mutableListOf<Long>()
        val feeder = HandoverFeeder(
            sampleRate = 16_000,
            liveDurationMs = 500,
            speakerUnmuteDelayMs = 300,
            ring = PcmRingFrameSource.fromOldest(ring),
            maxRingDelayMs = 200,
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
            nanoClock = { clockNs },
            sleeper = {
                sleeps += it
                clockNs += it
            },
        )
        val wrongBuf = ByteBuffer.allocateDirect(frame)
        feeder.onBuffer(wrongBuf, 2, 2, 16_000, 0, 0L)
        assertEquals(HandoverFeeder.Phase.FAILED, feeder.phase)
        feeder.onBuffer(wrongBuf, 2, 2, 16_000, 0, 0L)
        assertEquals(listOf(HandoverFeeder.FRAME_NS), sleeps)
    }

    @Test
    fun sendsDetectorStopResidualBeforeLiveAudioWithNoBytesLost() {
        val frame = 320
        val ring = PcmRingBuffer(frame * 30)
        // 1 trama completa + 100 bytes de residual antes de parar el detector.
        val beforeStop = ByteArray(frame + 100) { 5 }
        ring.append(beforeStop, 0, beforeStop.size)

        var clockNs = 1_000_000_000L
        var stats: HandoverStats? = null
        var audioEnabled = false
        val addedDuringStop = ByteArray(640) { 9 }

        val feeder = HandoverFeeder(
            sampleRate = 16_000,
            liveDurationMs = 100,
            speakerUnmuteDelayMs = 0,
            ring = PcmRingFrameSource.fromOldest(ring),
            maxRingDelayMs = 200,
            detectorReadChunkBytes = frame * 8, // 2560 bytes = 80 ms
            onStopDetector = {
                // Simula que el stop tarda 35 ms y el hilo del detector vuelca 640 bytes al salir.
                clockNs += 35_000_000L
                ring.append(addedDuringStop, 0, addedDuringStop.size)
            },
            setAudioRecordEnabled = { enabled -> audioEnabled = enabled },
            setSpeakerMute = {},
            nanoClock = { clockNs },
            sleeper = { clockNs += it },
            onFinished = { stats = it },
        )

        val buf = ByteBuffer.allocateDirect(frame)
        val drainedOut = ByteArrayOutputStream()
        var guard = 0
        while (guard < 20) {
            val phaseBefore = feeder.phase
            if (phaseBefore != HandoverFeeder.Phase.DRAINING_RING &&
                phaseBefore != HandoverFeeder.Phase.HANDOVER_PENDING
            ) {
                break
            }
            feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
            if (feeder.lastFrameKind == HandoverFeeder.FrameKind.RING) {
                drainedOut.write(readBuffer(buf))
            } else if (phaseBefore == HandoverFeeder.Phase.HANDOVER_PENDING) {
                break
            }
            guard++
        }
        assertTrue(audioEnabled)

        val payload = beforeStop + addedDuringStop
        val sent = drainedOut.toByteArray()
        val paddedSize = ((payload.size + frame - 1) / frame) * frame
        assertEquals(paddedSize, sent.size)
        val padded = ByteArray(paddedSize)
        payload.copyInto(padded)
        assertArrayEquals(padded, sent)

        repeat(10) { i ->
            clockNs += HandoverFeeder.FRAME_NS
            buf.clear()
            buf.put(makeLiveFrame(i, frame))
            feeder.onBuffer(buf, 2, 1, 16_000, frame, clockNs)
        }

        val s = stats!!
        // El SHA del anillo sigue calculandose sobre lo capturado, sin ganancia.
        assertEquals(sha256Hex(padded), s.ringSha256)
        assertEquals(0, s.ringBytesDropped)
        assertEquals(35.0, s.detectorStopDurationMs, 0.01)
        assertEquals(frame * 8, s.detectorReadChunkBytes)
        assertEquals(80.0, s.detectorInFlightReadMaxMs, 0.01)
        assertEquals(640, s.ringBytesAddedDuringStop)
        assertEquals(100 + 640, s.ringResidualBytes)
        assertEquals(100 + 640, s.residualBytesSent)
        assertEquals(0, s.residualBytesDropped)
        assertEquals(0, s.liveBytesQueued)
        assertEquals(0, s.liveBytesDropped)
        assertEquals(sent.size, s.ringBytesSent)
        assertTrue(s.ringBytesSent >= payload.size)
        assertTrue(audioEnabled)
    }

    @Test
    fun residualOf80msOverlaps200msOpenWithNoBytesLostAndEnablesAudioRecordOnStop() {
        val frame = 320
        val residualFrames = 8 // 80 ms
        val openFrames = 20 // 200 ms
        val residual = ByteArray(frame * residualFrames) { i -> ((i * 3 + 11) and 0xFF).toByte() }
        val ring = PcmRingBuffer(frame * 40)
        var clockNs = 1_000_000_000L
        var audioEnabled = false
        var callbackActive = false
        var stopCount = 0
        var enabledInSameCall = false
        var stats: HandoverStats? = null

        val feeder = HandoverFeeder(
            sampleRate = 16_000,
            liveDurationMs = 50,
            speakerUnmuteDelayMs = 0,
            ring = PcmRingFrameSource.fromOldest(ring),
            maxRingDelayMs = 200,
            detectorReadChunkBytes = frame * residualFrames,
            onStopDetector = {
                stopCount++
                ring.append(residual, 0, residual.size)
            },
            setAudioRecordEnabled = { enabled ->
                audioEnabled = enabled
                if (enabled && callbackActive && stopCount > 0) enabledInSameCall = true
            },
            setSpeakerMute = {},
            nanoClock = { clockNs },
            sleeper = { clockNs += it },
            onFinished = { stats = it },
        )

        val buf = ByteBuffer.allocateDirect(frame)
        val out = ByteArrayOutputStream()
        callbackActive = true
        feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
        callbackActive = false
        out.write(readBuffer(buf))
        assertEquals(1, stopCount)
        assertTrue(enabledInSameCall)
        assertTrue(audioEnabled)
        assertEquals(HandoverFeeder.Phase.HANDOVER_PENDING, feeder.phase)

        repeat(openFrames - 1) {
            feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
            out.write(readBuffer(buf))
        }

        val sent = out.toByteArray()
        assertEquals(openFrames * frame, sent.size)
        val captured = ByteArray(openFrames * frame)
        residual.copyInto(captured)
        assertArrayEquals(captured, sent)
        val duringOpen = feeder.snapshotStats()
        assertEquals(residual.size, duringOpen.residualBytesSent)
        assertEquals(0, duringOpen.residualBytesDropped)
        assertEquals(0, duringOpen.liveBytesQueued)
        assertEquals(0, duringOpen.liveBytesDropped)
        assertEquals(openFrames - residualFrames, duringOpen.handoverZeroReadFrames)
        assertEquals(sha256Hex(residual), duringOpen.ringSha256)

        val live = ArrayList<ByteArray>(5)
        repeat(5) { i ->
            clockNs += HandoverFeeder.FRAME_NS
            val frameBytes = makeLiveFrame(i, frame)
            live.add(frameBytes)
            buf.clear()
            buf.put(frameBytes)
            feeder.onBuffer(buf, 2, 1, 16_000, frame, clockNs)
            assertArrayEquals(frameBytes, readBuffer(buf))
        }
        val s = stats!!
        assertEquals(0, s.residualBytesDropped)
        assertEquals(residual.size, s.residualBytesSent)
        assertEquals(0, s.liveBytesQueued)
        assertEquals(0, s.liveBytesDropped)
        assertEquals(5, s.liveFramesSent)
        assertEquals(sha256Hex(live.fold(ByteArray(0)) { acc, it -> acc + it }), s.liveSha256)
    }

    @Test
    fun liveArrivingBeforeResidualEndsPreservesOrderWithoutDuplicates() {
        val frame = 320
        val residual = ByteArray(frame * 4) { i -> ((i % 50) + 1).toByte() }
        val ring = PcmRingBuffer(frame * 30)
        var clockNs = 2_000_000_000L
        val liveFrames = List(4) { makeLiveFrame(it + 3, frame) }

        val feeder = HandoverFeeder(
            sampleRate = 16_000,
            liveDurationMs = 200,
            speakerUnmuteDelayMs = 0,
            ring = PcmRingFrameSource.fromOldest(ring),
            maxRingDelayMs = 200,
            onStopDetector = { ring.append(residual, 0, residual.size) },
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
            nanoClock = { clockNs },
            sleeper = { clockNs += it },
        )

        val buf = ByteBuffer.allocateDirect(frame)
        val out = ByteArrayOutputStream()
        repeat(2) {
            feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
            out.write(readBuffer(buf))
        }
        assertEquals(HandoverFeeder.Phase.HANDOVER_PENDING, feeder.phase)
        repeat(liveFrames.size) { i ->
            clockNs += HandoverFeeder.FRAME_NS
            buf.clear()
            buf.put(liveFrames[i])
            feeder.onBuffer(buf, 2, 1, 16_000, frame, clockNs)
            out.write(readBuffer(buf))
        }
        repeat(2) {
            feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
            out.write(readBuffer(buf))
        }

        val captured = residual + liveFrames.fold(ByteArray(0)) { acc, it -> acc + it }
        val expectedSent = residual +
            liveFrames.fold(ByteArray(0)) { acc, it -> acc + it }
        val sent = out.toByteArray()
        assertArrayEquals(expectedSent, sent)
        val stats = feeder.snapshotStats()
        assertEquals(sha256Hex(captured), stats.combinedSha256)
        assertEquals(sha256Hex(residual), stats.ringSha256)
        assertEquals(residual.size, stats.residualBytesSent)
        assertEquals(0, stats.residualBytesDropped)
        assertEquals(captured.size, stats.liveBytesQueued + stats.residualBytesSent)
        assertEquals(liveFrames.sumOf { it.size }, stats.liveBytesQueued)
        assertEquals(0, stats.liveBytesDropped)
        assertEquals(liveFrames.size, stats.liveFramesSent)
    }

    @Test
    fun overlapQueueDropsOldestResidualWhenLiveArrivesAndQueueIsFull() {
        val frame = 320
        val preamble = ByteArray(frame) { 0x11 }
        val residualFrames = listOf(
            ByteArray(frame) { 0x21 },
            ByteArray(frame) { 0x22 },
            ByteArray(frame) { 0x23 },
        )
        val live0 = ByteArray(frame) { 0x31 }
        val live1 = ByteArray(frame) { 0x32 }
        val ring = PcmRingBuffer(frame * 30)
        ring.append(preamble, 0, preamble.size)
        var clockNs = 3_000_000_000L
        var stopCount = 0
        var callbackActive = false
        var enabledInSameCall = false

        val feeder = HandoverFeeder(
            sampleRate = 16_000,
            liveDurationMs = 200,
            speakerUnmuteDelayMs = 0,
            ring = PcmRingFrameSource.fromOldest(ring),
            maxRingDelayMs = 200,
            maxOverlapQueueMs = 30,
            onStopDetector = {
                stopCount++
                residualFrames.forEach { ring.append(it, 0, it.size) }
            },
            setAudioRecordEnabled = { enabled ->
                if (enabled && callbackActive && stopCount > 0) enabledInSameCall = true
            },
            setSpeakerMute = {},
            nanoClock = { clockNs },
            sleeper = { clockNs += it },
        )

        val buf = ByteBuffer.allocateDirect(frame)
        val out = ByteArrayOutputStream()
        callbackActive = true
        feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
        callbackActive = false
        out.write(readBuffer(buf))
        assertTrue(enabledInSameCall)
        assertEquals(HandoverFeeder.Phase.HANDOVER_PENDING, feeder.phase)

        listOf(live0, live1).forEach { live ->
            clockNs += HandoverFeeder.FRAME_NS
            buf.clear()
            buf.put(live)
            feeder.onBuffer(buf, 2, 1, 16_000, frame, clockNs)
            out.write(readBuffer(buf))
        }
        repeat(2) {
            feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L)
            out.write(readBuffer(buf))
        }

        val capturedRing = preamble + residualFrames[1] + residualFrames[2]
        val expectedCaptured = capturedRing + live0 + live1
        val expectedSent = capturedRing + live0 + live1
        val sent = out.toByteArray()
        assertArrayEquals(expectedSent, sent)
        val stats = feeder.snapshotStats()
        assertEquals(sha256Hex(expectedCaptured), stats.combinedSha256)
        assertEquals(sha256Hex(capturedRing), stats.ringSha256)
        assertEquals(frame * 2, stats.residualBytesSent)
        assertEquals(frame, stats.residualBytesDropped)
        assertEquals(frame * 2, stats.liveBytesQueued)
        assertEquals(0, stats.liveBytesDropped)
        assertEquals(stats.ringResidualBytes, stats.residualBytesSent + stats.residualBytesDropped)
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val hex = StringBuilder(digest.size * 2)
        for (b in digest) {
            hex.append(String.format("%02x", b))
        }
        return hex.toString()
    }

    @Test
    fun openEndedLiveSessionContinuesUntilExplicitFinish() {
        val frame = 320
        val ring = PcmRingBuffer(frame * 20)
        ring.append(ByteArray(frame * 2) { 3 }, 0, frame * 2)

        var clockNs = 0L
        var remoteEnabled = false
        var finishedCalls = 0

        val feeder = HandoverFeeder(
            sampleRate = 16_000,
            liveDurationMs = null,
            speakerUnmuteDelayMs = 300,
            ring = PcmRingFrameSource.fromOldest(ring),
            maxRingDelayMs = 200,
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
            setRemotePlayoutEnabled = { remoteEnabled = it },
            nanoClock = { clockNs },
            sleeper = { clockNs += it },
            onFinished = { finishedCalls++ },
        )

        val buf = ByteBuffer.allocateDirect(frame)
        repeat(2) { feeder.onBuffer(buf, 2, 1, 16_000, 0, 0L) }
        assertEquals(HandoverFeeder.Phase.HANDOVER_PENDING, feeder.phase)

        repeat(40) { i ->
            clockNs += HandoverFeeder.FRAME_NS
            buf.clear()
            buf.put(makeLiveFrame(i, frame))
            feeder.onBuffer(buf, 2, 1, 16_000, frame, clockNs)
        }
        assertTrue(remoteEnabled)
        assertEquals(HandoverFeeder.Phase.LIVE, feeder.phase)
        assertEquals(0, finishedCalls)

        // snapshotStats no debe corromper los digests acumulados.
        val snap1 = feeder.snapshotStats()
        val snap2 = feeder.snapshotStats()
        assertEquals(snap1.ringSha256, snap2.ringSha256)
        assertEquals(snap1.liveSha256, snap2.liveSha256)
        assertEquals(40, snap1.liveFramesSent)

        val finalStats = feeder.finish()
        assertEquals(HandoverFeeder.Phase.COMPLETED, feeder.phase)
        assertEquals(1, finishedCalls)
        assertEquals(snap1.liveSha256, finalStats.liveSha256)
    }

    private fun readBuffer(buf: ByteBuffer): ByteArray {
        val out = ByteArray(buf.capacity())
        val dup = buf.duplicate()
        dup.clear()
        dup.get(out)
        return out
    }

    private fun makeLiveFrame(frameIndex: Int, frameBytes: Int): ByteArray {
        val out = ByteArray(frameBytes)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        for (s in 0 until frameBytes / 2) {
            bb.putShort((((frameIndex + 1) * 97 + s * 13) % 16_000 - 8_000).toShort())
        }
        return out
    }
}
