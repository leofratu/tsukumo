package app.tsukumo.live.webrtc

import app.tsukumo.live.anillo.PcmRingBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.math.sin

class HandoverFeederRingPacingTest {
    private val sampleRate = 16_000
    private val frame = 320

    @Test
    fun orderAtTheStartPlusFourSecondsOfTelevisionSendsTheWholeOrderQuickly() {
        val harness = harness()
        val order = voice(0, 50)
        val television = noise(50, 400)
        harness.ring.append(order + television, 0, order.size + television.size)

        val out = harness.drain()
        assertArrayEquals(order, out.copyOfRange(0, order.size))
        val stats = harness.feeder.snapshotStats()
        assertTrue("el vaciado debe terminar rapido: ${stats.drainDurationMs} ms", stats.drainDurationMs < 3_000.0)
        assertTrue("debe saltar el televisor: ${stats.ringSilenceSkippedMs} ms", stats.ringSilenceSkippedMs > 2_500.0)
        assertEquals(0, stats.ringBytesDropped)
        assertEquals(
            order.size + television.size,
            stats.ringBytesSent + stats.ringSilenceSkippedBytes + stats.ringBytesDropped,
        )
        assertEquals(0, stats.ringResidualBytes)
        assertEquals(0.0, stats.ringSilenceSkippedMs - stats.ringSilenceSkippedBytes / 32.0, 0.01)
    }

    @Test
    fun pauseInTheMiddleOfTheSentenceKeepsBothVoiceSegments() {
        val harness = harness()
        val first = voice(0, 30)
        val pause = noise(30, 200)
        val second = voice(230, 30)
        harness.ring.append(first + pause + second, 0, first.size + pause.size + second.size)

        val out = harness.drain()
        assertTrue("primer tramo de voz", contains(out, first))
        assertTrue("segundo tramo de voz", contains(out, second))
        val stats = harness.feeder.snapshotStats()
        assertTrue("la pausa larga se recorta", stats.ringSilenceSkippedMs > 800.0)
    }

    @Test
    fun veryQuietVoiceSoCloseToNoiseSkipsNothing() {
        val harness = harness(voiceAmplitude = 950, noiseAmplitude = 900)
        val audio = noise(0, 120)
        harness.ring.append(audio, 0, audio.size)

        harness.drain()
        val stats = harness.feeder.snapshotStats()
        assertEquals(0.0, stats.ringSilenceSkippedMs, 0.01)
        assertEquals(audio.size, stats.ringBytesSent)
    }

    @Test
    fun televisionTwentyDbBelowTheVoiceIsSkipped() {
        val harness = harness()
        val television = noise(0, 200)
        harness.ring.append(television, 0, television.size)

        harness.drain()
        val stats = harness.feeder.snapshotStats()
        assertTrue(stats.ringSilenceSkippedMs > 1_000.0)
        assertTrue(stats.ringDrainSpeed >= 1.45)
    }

    @Test
    fun userKeepsTalkingDuringTheDrainAndNoVoiceIsLost() {
        val harness = harness()
        val first = voice(0, 30)
        val pause = noise(30, 50)
        val second = voice(80, 30)
        harness.ring.append(first + pause + second, 0, first.size + pause.size + second.size)

        val out = ByteArrayOutputStream()
        val blocks = mutableListOf<ByteArray>()
        var guard = 0
        while (harness.feeder.phase == HandoverFeeder.Phase.DRAINING_RING && guard < 20_000) {
            harness.feeder.onBuffer(harness.buffer, 2, 1, sampleRate, 0, 0L)
            if (harness.feeder.lastFrameKind == HandoverFeeder.FrameKind.RING) {
                out.write(readBuffer(harness.buffer))
            }
            // El detector sigue grabando al anillo en bloques de 80 ms.
            if (guard % 8 == 0 && blocks.size < 10) {
                val block = voiceAt(500 + blocks.size * 8, 8, 7_000)
                harness.ring.append(block, 0, block.size)
                blocks.add(block)
            }
            guard++
        }

        val drained = out.toByteArray()
        assertTrue("la primera frase se conserva", contains(drained, first))
        assertTrue("la voz que sigue se conserva", contains(drained, second))
        blocks.forEachIndexed { i, block ->
            assertTrue("el bloque $i del detector se conserva", contains(drained, block))
        }
        assertEquals(0.0, harness.feeder.snapshotStats().ringSilenceSkippedMs, 0.01)
    }

    @Test
    fun realDrainRunsAtOnePointFiveTimesRealTime() {
        val harness = harness()
        val audio = voice(0, 100)
        harness.ring.append(audio, 0, audio.size)

        harness.drain()
        val stats = harness.feeder.snapshotStats()
        assertTrue("duracion ${stats.drainDurationMs}", stats.drainDurationMs in 600.0..760.0)
        assertTrue("ritmo ${stats.ringDrainSpeed}", stats.ringDrainSpeed in 1.35..1.65)
        assertEquals(0.0, stats.ringSilenceSkippedMs, 0.01)
    }

    @Test
    fun drainCapMovesToLiveAndDiscardsTheRest() {
        val harness = harness(ringDrainSpeed = 1.0, ringDrainCapMs = 8_000)
        val audio = voice(0, 1_200)
        harness.ring.append(audio, 0, audio.size)

        harness.drain()
        val stats = harness.feeder.snapshotStats()
        assertTrue(stats.ringDrainCapped)
        assertEquals(audio.size, stats.ringBytesSent + stats.ringSilenceSkippedBytes + stats.ringBytesDropped)
        assertEquals(0, stats.ringResidualBytes)
        assertTrue(stats.drainDurationMs >= 8_000.0)
        assertEquals(0, stats.ringBytesDroppedStart)
        assertEquals(audio.size - stats.ringBytesSent - stats.ringSilenceSkippedBytes, stats.ringBytesDroppedEnd)
        assertEquals(HandoverFeeder.Phase.HANDOVER_PENDING, harness.feeder.phase)
    }

    @Test
    fun stubWithoutPacingSendsEverythingEvenWithAReferenceWindow() {
        val harness = harness(ringPacing = false)
        val audio = noise(0, 200)
        harness.ring.append(audio, 0, audio.size)

        harness.drain()
        val stats = harness.feeder.snapshotStats()
        assertEquals("el stub no salta nada", 0.0, stats.ringSilenceSkippedMs, 0.01)
        assertEquals("el stub envia todo", audio.size, stats.ringBytesSent)
        assertEquals("el stub no lleva ritmo propio", 0.0, stats.drainDurationMs, 0.01)
    }

    @Test
    fun orderEightDbBelowTheKeywordIsSentWhole() {
        val harness = harness(olderNoiseFrames = 300)
        val order = voiceAt(0, 220, 3_180)
        harness.ring.append(order, 0, order.size)

        val out = harness.drain()
        assertArrayEquals(order, out.copyOfRange(0, order.size))
        assertEquals(0.0, harness.feeder.snapshotStats().ringSilenceSkippedMs, 0.01)
    }

    @Test
    fun keywordRightAfterSpeakingWithoutAPauseIsNotLost() {
        val harness = harness(olderNoiseFrames = 300, referenceVoiceFrames = 120, referenceNoiseFrames = 0)
        val keyword = voice(0, 220)
        harness.ring.append(keyword, 0, keyword.size)

        val out = harness.drain()
        assertTrue("la palabra clave no se pierde", contains(out, keyword))
        assertEquals(0.0, harness.feeder.snapshotStats().ringSilenceSkippedMs, 0.01)
    }

    @Test
    fun voiceJustInsideTheTwoHundredMsWindowIsSeenWithTwentyAhead() {
        val harness = harness()
        val audio = noise(0, 100) + voice(100, 10) + noise(110, 50)
        harness.ring.append(audio, 0, audio.size)

        harness.drain()
        val stats = harness.feeder.snapshotStats()
        // Se conservan 30 tramas iniciales, se saltan 50 y las 20 antes de la
        // voz + la voz + la cola posterior quedan. Con 19 de mirada se saltaba
        // una trama mas (la que esta justo a 200 ms de la voz).
        assertEquals(50 * frame, stats.ringSilenceSkippedBytes)
    }

    @Test
    fun voiceInTheShortLookaheadTailIsRememberedWhenANewBlockArrives() {
        val harness = harness()
        val head = noise(0, 60)
        val voiceFrame = voice(60, 1)
        val tail = noise(61, 19)
        harness.ring.append(head + voiceFrame + tail, 0, head.size + voiceFrame.size + tail.size)

        val out = ByteArrayOutputStream()
        var guard = 0
        while (harness.feeder.phase == HandoverFeeder.Phase.DRAINING_RING && guard < 2_000) {
            harness.feeder.onBuffer(harness.buffer, 2, 1, sampleRate, 0, 0L)
            if (harness.feeder.lastFrameKind == HandoverFeeder.FrameKind.RING) {
                out.write(readBuffer(harness.buffer))
            }
            guard++
            if (guard == 61) {
                // La voz ya salio con menos de 200 ms por delante; el detector
                // entrega ahora un bloque nuevo de silencio.
                val block = noise(1_000, 40)
                harness.ring.append(block, 0, block.size)
            }
        }

        assertTrue("la voz se conserva", contains(out.toByteArray(), voiceFrame))
        // Con la memoria al dia, el silencio tras la voz se conserva y solo se
        // saltan las 10 tramas de la pausa inicial (las 20 previas a la voz se
        // guardan como keep-before). Sin observe, el Stream seguia creyendo que
        // no habia voz y saltaba tambien las 59 tramas posteriores.
        assertEquals(10 * frame, harness.feeder.snapshotStats().ringSilenceSkippedBytes)
    }

    @Test
    fun aTwoHundredMsPauseDoesNotReleaseTheBacklogInABurst() {
        val harness = harness()
        val audio = voice(0, 400)
        harness.ring.append(audio, 0, audio.size)

        var noWaitRun = 0
        var maxNoWaitRun = 0
        var guard = 0
        while (harness.feeder.phase == HandoverFeeder.Phase.DRAINING_RING && guard < 5_000) {
            val clockBefore = harness.clock.value
            harness.feeder.onBuffer(harness.buffer, 2, 1, sampleRate, 0, 0L)
            if (harness.feeder.lastFrameKind == HandoverFeeder.FrameKind.RING) {
                if (harness.clock.value == clockBefore) {
                    noWaitRun++
                    maxNoWaitRun = maxOf(maxNoWaitRun, noWaitRun)
                } else {
                    noWaitRun = 0
                }
            }
            if (guard == 30) harness.clock.value += 200_000_000L
            guard++
        }

        assertTrue("se drenaron tramas: $guard", guard > 100)
        assertTrue("tras la pausa no salen mas de 3 tramas sin espera: $maxNoWaitRun", maxNoWaitRun <= 3)
    }

    @Test
    fun thirteenPointEightSecondConnectionKeepsTheOrderAfterTheKeyword() {
        val harness = harness(preRollBytes = PcmRingBuffer.WAKE_PRE_ROLL_BYTES)
        val order = voice(500, 200)
        val silence = noise(700, 1_180)
        harness.ring.append(order + silence, 0, order.size + silence.size)

        val out = harness.drain()
        val stats = harness.feeder.snapshotStats()
        assertTrue("la orden completa posterior a la palabra clave se conserva", contains(out, order))
        assertEquals(0, stats.ringBytesDropped)
        assertEquals(0, stats.ringBytesDroppedStart)
        assertEquals(0, stats.ringBytesDroppedEnd)
        assertEquals(
            (120 + 200 + 1_180) * frame,
            stats.ringBytesSent + stats.ringSilenceSkippedBytes + stats.ringBytesDropped,
        )
        assertTrue("el silencio se salta: ${stats.ringSilenceSkippedMs} ms", stats.ringSilenceSkippedMs > 10_000.0)
        assertTrue("no se corta por el tope de tiempo", !stats.ringDrainCapped)
    }

    @Test
    fun twentySecondConnectionKeepsTheOrderAfterTheKeyword() {
        val harness = harness(preRollBytes = PcmRingBuffer.WAKE_PRE_ROLL_BYTES)
        val order = voice(900, 200)
        val silence = noise(1_100, 1_980)
        harness.ring.append(order + silence, 0, order.size + silence.size)

        val out = harness.drain()
        val stats = harness.feeder.snapshotStats()
        assertTrue("la orden completa se conserva tras 20 s", contains(out, order))
        assertEquals(0, stats.ringBytesDropped)
        assertEquals(0, stats.ringBytesDroppedStart)
        assertEquals(0, stats.ringBytesDroppedEnd)
        assertEquals(
            (120 + 200 + 1_980) * frame,
            stats.ringBytesSent + stats.ringSilenceSkippedBytes + stats.ringBytesDropped,
        )
        assertTrue("el silencio no gasta el tope: ${stats.ringSilenceSkippedMs} ms", stats.ringSilenceSkippedMs > 18_000.0)
        assertTrue("no debe activarse el tope", !stats.ringDrainCapped)
    }

    @Test
    fun fastConnectionKeepsTheOrderAsBefore() {
        val harness = harness(preRollBytes = PcmRingBuffer.WAKE_PRE_ROLL_BYTES)
        val order = voice(1_300, 200)
        val silence = noise(1_500, 170)
        harness.ring.append(order + silence, 0, order.size + silence.size)

        val out = harness.drain()
        val stats = harness.feeder.snapshotStats()
        assertTrue("la orden completa se conserva", contains(out, order))
        assertEquals(0, stats.ringBytesDropped)
        assertEquals(0, stats.ringBytesDroppedStart)
        assertEquals(0, stats.ringBytesDroppedEnd)
        assertTrue(stats.ringDrainSpeed >= 1.45)
        assertTrue(!stats.ringDrainCapped)
    }

    @Test
    fun continuousThirtySecondsOfSpeechKeepsTheBeginning() {
        val harness = harness(preRollBytes = PcmRingBuffer.WAKE_PRE_ROLL_BYTES)
        val speech = voice(2_000, 3_000)
        harness.ring.append(speech, 0, speech.size)

        val out = harness.drain()
        val stats = harness.feeder.snapshotStats()
        val firstTenSeconds = voice(2_000, 1_000)
        val start = 120 * frame
        assertTrue("se conservan al menos 10 s de voz", out.size >= start + firstTenSeconds.size)
        assertArrayEquals(
            "el principio de la voz no se toca",
            firstTenSeconds,
            out.copyOfRange(start, start + firstTenSeconds.size),
        )
        assertEquals(0, stats.ringBytesDropped)
        assertEquals(0, stats.ringBytesDroppedStart)
        assertEquals(0, stats.ringBytesDroppedEnd)
    }

    @Test
    fun skippedSilenceDoesNotSpendTheDrainCap() {
        val harness = harness(ringDrainCapMs = 2_000)
        val silence = noise(0, 1_000)
        val order = voice(4_000, 100)
        val trailing = noise(2_000, 500)
        harness.ring.append(
            silence + order + trailing,
            0,
            silence.size + order.size + trailing.size,
        )

        val out = harness.drain()
        val stats = harness.feeder.snapshotStats()
        assertTrue("la orden tras el silencio se conserva entera", contains(out, order))
        assertEquals(0, stats.ringBytesDroppedStart)
        assertEquals(0, stats.ringBytesDropped)
        assertTrue("se salto el silencio: ${stats.ringSilenceSkippedMs} ms", stats.ringSilenceSkippedMs > 12_000.0)
        assertTrue(!stats.ringDrainCapped)
    }

    @Test
    fun speechBeyondTheCapKeepsTheBeginningAndDropsTheTail() {
        val harness = harness(ringDrainCapMs = 2_000)
        val speech = voice(3_000, 500)
        harness.ring.append(speech, 0, speech.size)

        val out = harness.drain()
        val stats = harness.feeder.snapshotStats()
        val sentFrames = stats.ringBytesSent / frame
        assertTrue("el tope corta el final: ${stats.ringBytesSent}", sentFrames in 299..301)
        assertArrayEquals(
            "se conserva el principio y se descarta lo posterior",
            speech.copyOfRange(0, stats.ringBytesSent),
            out,
        )
        assertEquals((500 - sentFrames) * frame, stats.ringBytesDropped)
        assertEquals("el principio nunca se descarta", 0, stats.ringBytesDroppedStart)
        assertEquals((500 - sentFrames) * frame, stats.ringBytesDroppedEnd)
        assertEquals(stats.ringBytesDroppedStart + stats.ringBytesDroppedEnd, stats.ringBytesDropped)
        assertTrue("el recorte debe marcar el tope", stats.ringDrainCapped)
    }

    @Test
    fun pacedDrainDoesNotTrimOldestFramesWhenTheBacklogExceedsMaxDelay() {
        val source = FakeRingSource(buffered = 21 * frame)
        var clockNs = 1_000_000_000L
        val feeder = HandoverFeeder(
            sampleRate = sampleRate,
            liveDurationMs = 100,
            speakerUnmuteDelayMs = 0,
            ring = source,
            maxRingDelayMs = 200,
            ringPacing = true,
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
            nanoClock = { clockNs },
            sleeper = { clockNs += it },
            onStopDetector = {},
        )
        val buffer = ByteBuffer.allocateDirect(frame)

        feeder.onBuffer(buffer, 2, 1, sampleRate, 0, 0L)
        // Queda un sobrante de 80 bytes (media trama) con la cola llena.
        source.buffered = 400
        feeder.onBuffer(buffer, 2, 1, sampleRate, 0, 0L)

        assertTrue("nunca se descarta media trama del anillo: ${source.dropped}", source.dropped.all { it % frame == 0 })
        assertEquals("con ritmo nunca se recorta el principio", emptyList<Int>(), source.dropped)
        val stats = feeder.snapshotStats()
        assertEquals(0, stats.ringBytesDropped)
        assertEquals(2, stats.ringFramesSent)
    }

    @Test
    fun theMeasuredNoiseFloorIsPreferredOverTheReference() {
        // La referencia es solo voz: medir el piso sobre ella no separaria nada.
        val skipped = silenceSkippedMs(reference = voice(0, 60), noiseFloor = noise(0, 60))
        assertTrue("el piso medido permite saltar: $skipped ms", skipped > 1_000.0)
    }

    @Test
    fun anEmptyNoiseFloorFallsBackToTheReference() {
        val skipped = silenceSkippedMs(reference = noise(0, 60) + voice(60, 60), noiseFloor = ByteArray(0))
        assertTrue("el piso sale de la referencia: $skipped ms", skipped > 1_000.0)
    }

    private fun silenceSkippedMs(reference: ByteArray, noiseFloor: ByteArray): Double {
        val ring = PcmRingBuffer(PcmRingBuffer.capacityFor(PcmRingBuffer.LIVE_BUFFER_SECONDS))
        val television = noise(0, 200)
        ring.append(television, 0, television.size)
        val source = object : HandoverFeeder.RingFrameSource by PcmRingFrameSource.fromOldest(ring) {
            override val referencePcm: ByteArray = reference
            override val noiseFloorPcm: ByteArray = noiseFloor
        }
        val clock = Clock(1_000_000_000L)
        val feeder = HandoverFeeder(
            sampleRate = sampleRate,
            liveDurationMs = 100,
            speakerUnmuteDelayMs = 0,
            ring = source,
            ringPacing = true,
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
            nanoClock = { clock.value },
            sleeper = { clock.value += it },
        )
        Harness(ring, feeder, ByteBuffer.allocateDirect(frame), clock).drain()
        return feeder.snapshotStats().ringSilenceSkippedMs
    }

    @Test
    fun finishWhileDrainingCountsPendingFramesAsDropped() {
        val harness = harness()
        val audio = voice(0, 100)
        harness.ring.append(audio, 0, audio.size)

        harness.feeder.onBuffer(harness.buffer, 2, 1, sampleRate, 0, 0L)
        assertEquals(HandoverFeeder.Phase.DRAINING_RING, harness.feeder.phase)
        val stats = harness.feeder.finish()
        assertEquals(20 * frame, stats.ringBytesDropped)
        assertEquals(0, stats.ringBytesDroppedStart)
        assertEquals(20 * frame, stats.ringBytesDroppedEnd)
    }

    @Test
    fun failureWhileDrainingCountsPendingFramesAsDropped() {
        val harness = harness()
        val audio = voice(0, 100)
        harness.ring.append(audio, 0, audio.size)

        harness.feeder.onBuffer(harness.buffer, 2, 1, sampleRate, 0, 0L)
        harness.feeder.fail("fallo simulado")
        assertEquals(HandoverFeeder.Phase.FAILED, harness.feeder.phase)
        val stats = harness.feeder.snapshotStats()
        assertEquals(20 * frame, stats.ringBytesDropped)
        assertEquals(0, stats.ringBytesDroppedStart)
        assertEquals(20 * frame, stats.ringBytesDroppedEnd)
    }

    private inner class Harness(
        val ring: PcmRingBuffer,
        val feeder: HandoverFeeder,
        val buffer: ByteBuffer,
        val clock: Clock,
    ) {
        fun drain(): ByteArray {
            val out = ByteArrayOutputStream()
            var guard = 0
            while (feeder.phase == HandoverFeeder.Phase.DRAINING_RING && guard < 20_000) {
                feeder.onBuffer(buffer, 2, 1, sampleRate, 0, 0L)
                if (feeder.lastFrameKind == HandoverFeeder.FrameKind.RING) {
                    out.write(readBuffer(buffer))
                }
                guard++
            }
            return out.toByteArray()
        }
    }

    private fun harness(
        voiceAmplitude: Int = 8_000,
        noiseAmplitude: Int = 800,
        ringDrainSpeed: Double = HandoverFeeder.DEFAULT_RING_DRAIN_SPEED,
        ringPacing: Boolean = true,
        olderNoiseFrames: Int = 0,
        referenceNoiseFrames: Int = 60,
        referenceVoiceFrames: Int = 60,
        maxRingDelayMs: Int = HandoverFeeder.DEFAULT_MAX_RING_DELAY_MS,
        ringDrainCapMs: Int = HandoverFeeder.DEFAULT_RING_DRAIN_CAP_MS,
        preRollBytes: Int = 0,
    ): Harness {
        val ring = PcmRingBuffer(PcmRingBuffer.capacityFor(PcmRingBuffer.LIVE_BUFFER_SECONDS))
        if (olderNoiseFrames > 0) {
            val older = frames(List(olderNoiseFrames) { noiseFrame(it, noiseAmplitude) })
            ring.append(older, 0, older.size)
        }
        val reference = frames(
            List(referenceNoiseFrames) { noiseFrame(it, noiseAmplitude) } +
                List(referenceVoiceFrames) { sine(it, voiceAmplitude) },
        )
        ring.append(reference, 0, reference.size)
        val source = PcmRingFrameSource.fromTail(ring, preRollBytes)
        val clock = Clock(1_000_000_000L)
        val feeder = HandoverFeeder(
            sampleRate = sampleRate,
            liveDurationMs = 100,
            speakerUnmuteDelayMs = 0,
            ring = source,
            maxRingDelayMs = maxRingDelayMs,
            ringPacing = ringPacing,
            ringDrainSpeed = ringDrainSpeed,
            ringDrainCapMs = ringDrainCapMs,
            setAudioRecordEnabled = {},
            setSpeakerMute = {},
            nanoClock = { clock.value },
            sleeper = { clock.value += it },
            onStopDetector = {},
        )
        return Harness(ring, feeder, ByteBuffer.allocateDirect(frame), clock)
    }

    private fun contains(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || needle.size > haystack.size) return false
        for (start in 0..haystack.size - needle.size) {
            var matches = true
            for (i in needle.indices) {
                if (haystack[start + i] != needle[i]) {
                    matches = false
                    break
                }
            }
            if (matches) return true
        }
        return false
    }

    private fun voice(index: Int, count: Int): ByteArray = frames(List(count) { sine(index + it, 8_000) })

    private fun voiceAt(index: Int, count: Int, amplitude: Int): ByteArray =
        frames(List(count) { sine(index + it, amplitude) })

    private class FakeRingSource(var buffered: Int) : HandoverFeeder.RingFrameSource {
        override val capacityBytes: Int = 1_000_000
        val dropped = mutableListOf<Int>()

        override fun bufferedBytes(): Int = buffered

        override fun overrunBytes(): Long = 0L

        override fun dropOldest(bytes: Int): Int {
            val n = (bytes.coerceAtLeast(0)) and 1.inv()
            dropped += bytes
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
            val max = minOf(maxBytes, dest.size, buffered) and 1.inv()
            if (max <= 0) return 0
            dest.fill(0, 0, max)
            buffered -= max
            return max
        }
    }

    private class Clock(var value: Long)

    private fun noise(index: Int, count: Int): ByteArray = frames(List(count) { noiseFrame(index + it, 800) })

    private fun frames(list: List<ByteArray>): ByteArray {
        val out = ByteArray(list.size * frame)
        list.forEachIndexed { i, bytes -> bytes.copyInto(out, i * frame) }
        return out
    }

    private fun sine(index: Int, amplitude: Int): ByteArray = pcm(index) { sample ->
        (amplitude * sin(2.0 * Math.PI * 440.0 * sample / sampleRate)).toInt()
    }

    private fun noiseFrame(index: Int, amplitude: Int): ByteArray {
        var state = (index + 1) * 2_654_435_761L
        return pcm(index) { _ ->
            state = state * 6_364_136_223_846_793_005L + 1_442_695_040_888_963_407L
            (((state ushr 33).toInt() % (2 * amplitude + 1)) - amplitude)
        }
    }

    private fun pcm(index: Int, sampleAt: (Int) -> Int): ByteArray {
        val bytes = ByteArray(frame)
        for (i in 0 until frame / 2) {
            val value = sampleAt(index * (frame / 2) + i).coerceIn(-32768, 32767)
            bytes[i * 2] = (value and 0xFF).toByte()
            bytes[i * 2 + 1] = ((value shr 8) and 0xFF).toByte()
        }
        return bytes
    }

    private fun readBuffer(buffer: ByteBuffer): ByteArray {
        val out = ByteArray(buffer.capacity())
        val dup = buffer.duplicate()
        dup.clear()
        dup.get(out)
        return out
    }
}
