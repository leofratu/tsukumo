package app.tsukumo.live.wakeword

import app.tsukumo.live.MicResources
import app.tsukumo.live.WakeWordDecision
import app.tsukumo.live.WakeWordService
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** What each exit of [WakeWordService] frees, and in which order. */
class WakeWordServiceReleaseOrderTest : WakeWordServiceTestBase() {
    private fun released(index: Int = 0) = listOf(
        "record.release#$index",
        "engine.close#$index",
        "tone.release#$index",
        "wakeLock.release#$index",
    )

    private fun failedStart(setup: WakeWordServiceHarness.() -> Unit): List<String> =
        WakeWordServiceHarness().use { h ->
            h.create()
            h.setup()
            h.start()
            h.releaseLog.toList()
        }

    private fun WakeWordServiceHarness.startListeningAndBlock() {
        create()
        start()
        awaitUntil("detector leyendo") { recordControls.singleOrNull()?.feed?.blocked?.get() == true }
        assertEquals(emptyList<String>(), releaseLog.toList())
    }

    @Test
    fun `releasing twice frees everything once`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            val mic = checkNotNull(
                MicResources.open(h.service, WakeWordDecision(windowSize = 5, threshold = 0.5f)),
            )
            mic.release()
            mic.release()
            assertEquals(released(), h.releaseLog.toList())
        }
    }

    @Test
    fun `engine failure frees nothing`() {
        val log = failedStart { engineConstructionError = RuntimeException("modelo roto") }
        assertEquals(emptyList<String>(), log)
    }

    @Test
    fun `record construction failure frees engine then tone`() {
        val log = failedStart { recordConstructionError = RuntimeException("sin microfono") }
        assertEquals(listOf("engine.close#0", "tone.release#0"), log)
    }

    @Test
    fun `uninitialised record frees record, engine then tone`() {
        val log = failedStart { recordSetup = { it.initialized = false } }
        assertEquals(released().dropLast(1), log)
    }

    @Test
    fun `wake lock creation failure frees record, engine then tone`() {
        val log = failedStart { newWakeLockError = RuntimeException("sin wakelock") }
        assertEquals(released().dropLast(1), log)
    }

    @Test
    fun `wake lock acquire failure frees record, engine then tone`() {
        val log = failedStart { wakeLockAcquireError = RuntimeException("sin bateria") }
        assertEquals(released().dropLast(1), log)
    }

    @Test
    fun `losing the installation race frees everything it built in order`() {
        WakeWordServiceHarness().use { h ->
            val reentered = AtomicBoolean(false)
            h.newWakeLockHook = {
                if (reentered.compareAndSet(false, true)) h.start()
            }
            h.create()
            h.start()
            // The loser built record, engine and tone first, and its lock second.
            assertEquals(released().dropLast(1) + "wakeLock.release#1", h.releaseLog.toList())
        }
    }

    @Test
    fun `worker start failure stops the record and frees everything`() {
        val log = failedStart { threadStartFailure = RuntimeException("sin hilo") }
        assertEquals(listOf("record.stop#0") + released(), log)
    }

    @Test
    fun `a normal stop stops the record before the audio thread frees everything`() {
        WakeWordServiceHarness().use { h ->
            h.startListeningAndBlock()
            h.start(WakeWordService.ACTION_STOP)
            awaitUntil("todo liberado") { h.releaseLog.size == 6 }
            assertEquals(listOf("record.stop#0", "record.stop#0") + released(), h.releaseLog.toList())
        }
    }

    @Test
    fun `onDestroy stops the record before the audio thread frees everything`() {
        WakeWordServiceHarness().use { h ->
            h.startListeningAndBlock()
            h.destroy()
            awaitUntil("todo liberado") { h.releaseLog.size == 6 }
            assertEquals(listOf("record.stop#0", "record.stop#0") + released(), h.releaseLog.toList())
        }
    }

    @Test
    fun `a read error stops the record once and frees everything`() {
        WakeWordServiceHarness().use { h ->
            h.startListeningAndBlock()
            h.recordControls[0].feed.push(ReadFeed.Step.Return(-6))
            awaitUntil("todo liberado") { h.releaseLog.size == 5 }
            assertEquals(listOf("record.stop#0") + released(), h.releaseLog.toList())
        }
    }

    @Test
    fun `handover has freed the detector microphone when the session gets its turn`() {
        WakeWordServiceHarness().use { h ->
            val atHandover = AtomicReference<List<String>>()
            h.configureCoreDetection()
            h.liveRun = { rec ->
                awaitUntil("detector leyendo") { h.recordControls[0].feed.blocked.get() }
                rec.onStopDetector()
                atHandover.set(h.releaseLog.toList())
                rec.stateMachine.resetToIdle("fin")
                liveResult(detectorStopped = true)
            }
            h.create()
            h.start()
            awaitUntil("traspaso") { atHandover.get() != null }
            assertEquals(listOf("record.stop#0", "record.stop#0") + released(), atHandover.get())
            awaitUntil("sesion terminada") {
                h.liveRunFinished.get() == 1 && h.handlerPosted.isNotEmpty() &&
                    Thread.getAllStackTraces().keys.none {
                        it.isAlive && it.name == "webrtc-session"
                    }
            }
        }
    }
}
