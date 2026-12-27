package app.tsukumo.live.wakeword

import app.tsukumo.live.AudioFramer
import app.tsukumo.live.BuildConfig
import app.tsukumo.live.WakeWordConfirmation
import app.tsukumo.live.WakeWordService
import app.tsukumo.live.WavWriter
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.escucha.ListeningStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class WakeWordServiceConfirmTest : WakeWordServiceTestBase() {
    private class FakeConfirmation(
        override val cutoff: Float = 0.5f,
    ) : WakeWordConfirmation {
        val scores = ArrayDeque<Float?>()
        val inputs = mutableListOf<ByteArray>()
        var failure: Exception? = null
        var closes = 0

        override fun score(pcm: ByteArray): Float? {
            inputs += pcm.copyOf()
            failure?.let { throw it }
            return scores.removeFirstOrNull()
        }

        override fun close() {
            closes++
        }
    }

    @Test
    fun `a rejected activation has no effect and is recorded apart in debug`() {
        WakeWordServiceHarness().use { h ->
            val dir = h.artifactDir()
            val confirmation = FakeConfirmation().apply { scores.addLast(0.1f) }
            h.recordSetup = { it.feed.pushPcm(2560) }
            h.engineSetup = { control ->
                control.confirmation = confirmation
                // One detection on the first read, then normal listening.
                control.process = { _, _ ->
                    control.inferenceCounter.incrementAndGet()
                    control.score = 0.9f
                    if (control.processCalls.get() == 1) 0.9f else null
                }
            }
            try {
                h.create()
                h.start()
                awaitUntil("lectura procesada") { h.recordControls.single().feed.processed(1) }
                assertTrue(ListeningStatus.isRunning)
                assertTrue(h.broadcastsOf(WakeWordService.ACTION_DETECTED).isEmpty())
                assertEquals(0, Settings.count(h.service))
                assertTrue(h.liveSessions.isEmpty())
                assertEquals(0, h.toneControls.single().playCalls.get())
                assertEquals(0, h.nackTones())
                assertEquals(1, confirmation.inputs.size)
                assertEquals(2560, confirmation.inputs.single().size)

                if (BuildConfig.DEBUG) {
                    awaitUntil("clip de rechazo escrito") {
                        File(dir, "near-misses").listFiles {
                            f -> f.isFile && f.name.startsWith("reject-") && f.name.endsWith(".wav")
                        }?.isNotEmpty() == true
                    }
                    val clip = File(dir, "near-misses").listFiles {
                        f -> f.isFile && f.name.startsWith("reject-") && f.name.endsWith(".wav")
                    }!!.single()
                    assertTrue(clip.name.contains("-0.900-0.100.wav"))
                    assertTrue(clip.length() > WavWriter.HEADER_BYTES)
                    assertTrue(dir.listFiles { f -> f.isFile && f.name.startsWith("near-") && f.name.endsWith(".wav") }.orEmpty().isEmpty())
                    h.stopAndAwaitFileExecutor()
                } else {
                    h.stopAndAwaitFileExecutor()
                    assertFalse(File(dir, "near-misses").exists())
                }
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `a true activation immediately after a rejected one still runs`() {
        WakeWordServiceHarness().use { h ->
            val confirmation = FakeConfirmation().apply {
                scores.addLast(0.1f)
                scores.addLast(0.9f)
            }
            val frame = AudioFramer.SAMPLES_PER_CHUNK
            h.recordSetup = { it.feed.pushReads(2, 2560) }
            h.engineSetup = { control ->
                control.confirmation = confirmation
                control.process = { _, _ ->
                    control.inferenceCounter.incrementAndGet()
                    var fired: Float? = null
                    fun high() {
                        control.score = 0.996f
                        fired = control.decision.accept(0.996f, frame)
                    }
                    if (control.processCalls.get() == 1) {
                        repeat(control.decision.windowSize) { high() }
                    } else {
                        repeat(control.decision.windowSize) {
                            assertNull(control.decision.accept(0.1f, frame))
                        }
                        repeat(control.decision.windowSize) { high() }
                    }
                    fired
                }
            }
            h.create()
            h.start()
            awaitUntil("segunda activacion detectada") {
                h.broadcastsOf(WakeWordService.ACTION_DETECTED).size == 1 &&
                    h.recordControls.single().feed.processed(2)
            }
            assertEquals(2, confirmation.inputs.size)
            assertEquals(1, Settings.count(h.service))
            assertEquals(0.996f, h.broadcastsOf(WakeWordService.ACTION_DETECTED).single().extras[WakeWordService.EXTRA_SCORE] as Float, 0.0001f)
            assertTrue(ListeningStatus.isRunning)
        }
    }

    @Test
    fun `a scoring failure accepts the activation, logs it and keeps the loop alive`() {
        WakeWordServiceHarness().use { h ->
            val confirmation = FakeConfirmation().apply {
                failure = IllegalStateException("interpreter failed")
            }
            h.recordSetup = { it.feed.pushReads(2, 2560) }
            h.engineSetup = { control ->
                control.confirmation = confirmation
                control.process = { _, _ ->
                    control.inferenceCounter.incrementAndGet()
                    control.score = 0.9f
                    0.9f
                }
            }
            h.create()
            h.start()
            awaitUntil("ambas activaciones aceptadas") {
                h.broadcastsOf(WakeWordService.ACTION_DETECTED).size == 2 &&
                    h.recordControls.single().feed.processed(2)
            }
            assertEquals(2, Settings.count(h.service))
            assertTrue(ListeningStatus.isRunning)
            assertEquals(0, h.recordControls.single().releaseCalls.get())
        }
    }

    @Test
    fun `a short clip with no score accepts the activation`() {
        WakeWordServiceHarness().use { h ->
            val confirmation = FakeConfirmation()
            h.recordSetup = { it.feed.pushPcm(2560) }
            h.engineSetup = { control ->
                control.confirmation = confirmation
                control.process = { _, _ ->
                    control.inferenceCounter.incrementAndGet()
                    control.score = 0.9f
                    if (control.processCalls.get() == 1) 0.9f else null
                }
            }
            h.create()
            h.start()
            awaitUntil("activacion aceptada sin puntaje") {
                h.broadcastsOf(WakeWordService.ACTION_DETECTED).size == 1 &&
                    h.recordControls.single().feed.processed(1)
            }
            assertEquals(1, Settings.count(h.service))
        }
    }
}
