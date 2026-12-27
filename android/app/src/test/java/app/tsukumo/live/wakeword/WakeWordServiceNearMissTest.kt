package app.tsukumo.live.wakeword

import app.tsukumo.live.BuildConfig
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.WakeWordService
import app.tsukumo.live.escucha.ListeningStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class WakeWordServiceNearMissTest : WakeWordServiceTestBase() {
    @Test
    fun `near miss clip is saved after a dropped score only in debug`() {
        WakeWordServiceHarness().use { h ->
            val dir = h.artifactDir()
            nearMissPair(h)
            try {
                h.create()
                h.start()
                if (BuildConfig.DEBUG) {
                    val nearMissDir = File(dir, "near-misses")
                    awaitUntil("clip de casi activacion escrito") {
                        nearMissDir.listFiles { f -> f.isFile && f.name.endsWith(".wav") }?.isNotEmpty() == true
                    }
                    val file = nearMissDir.listFiles { f -> f.isFile && f.name.endsWith(".wav") }!!.single()
                    assertTrue(file.name.startsWith("near-"))
                    assertEquals(44L + 5120L, file.length())
                } else {
                    awaitUntil("lecturas procesadas") {
                        h.recordControls.single().feed.processed(2)
                    }
                    assertFalse(File(dir, "near-misses").exists())
                }
            } finally {
                h.stopAndAwaitFileExecutor()
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `near miss clip is written when listening stops mid episode`() {
        WakeWordServiceHarness().use { h ->
            val dir = h.artifactDir()
            h.recordSetup = { it.feed.pushPcm(2560) }
            h.engineSetup = { control ->
                var calls = 0
                control.process = { _, _ ->
                    calls++
                    if (calls == 1) {
                        control.score = 0.8f
                        control.inferenceCounter.incrementAndGet()
                    }
                    null
                }
            }
            try {
                h.create()
                h.start()
                awaitUntil("pico registrado") {
                    h.recordControls.single().feed.processed(1)
                }
                h.start(WakeWordService.ACTION_STOP)
                h.stopAndAwaitFileExecutor()
                val nearMissDir = File(dir, "near-misses")
                if (BuildConfig.DEBUG) {
                    assertEquals(1, nearMissDir.listFiles { f -> f.isFile && f.name.endsWith(".wav") }!!.size)
                } else {
                    assertFalse(nearMissDir.exists())
                }
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `near miss clips disabled writes nothing even in debug`() {
        WakeWordServiceHarness(
            initialPrefs = mapOf(Settings.KEY_NEAR_MISS_CLIPS_ENABLED to false),
        ).use { h ->
            val dir = h.artifactDir()
            nearMissPair(h)
            try {
                h.create()
                h.start()
                awaitUntil("lecturas procesadas") {
                    h.recordControls.single().feed.processed(2)
                }
                h.stopAndAwaitFileExecutor()
                assertFalse(File(dir, "near-misses").exists())
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `near miss throttle allows only one clip inside the interval`() {
        WakeWordServiceHarness().use { h ->
            val dir = h.artifactDir()
            nearMissPair(h, pairCount = 2)
            try {
                h.create()
                h.start()
                awaitUntil("cuatro lecturas procesadas") {
                    h.recordControls.single().feed.processed(4)
                }
                h.stopAndAwaitFileExecutor()
                val nearMissDir = File(dir, "near-misses")
                if (BuildConfig.DEBUG) {
                    assertEquals(1, nearMissDir.listFiles { f -> f.isFile && f.name.endsWith(".wav") }!!.size)
                } else {
                    assertFalse(nearMissDir.exists())
                }
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `near miss writer that starts too late discards the clip`() {
        WakeWordServiceHarness().use { h ->
            val dir = h.artifactDir()
            h.clockAutoAdvance = 600L
            nearMissPair(h)
            try {
                h.create()
                h.start()
                awaitUntil("episodio de casi activacion procesado") {
                    h.recordControls.single().feed.processed(2)
                }
                h.stopAndAwaitFileExecutor()
                assertFalse(File(dir, "near-misses").exists())
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `near miss disk failure does not affect listening`() {
        WakeWordServiceHarness().use { h ->
            val dir = h.artifactDir()
            val blocked = File(dir, "near-misses").apply { writeText("bloqueado") }
            nearMissPair(h)
            try {
                h.create()
                h.start()
                awaitUntil("lecturas procesadas") {
                    h.recordControls.single().feed.processed(2)
                }
                assertTrue(ListeningStatus.isRunning)
                h.stopAndAwaitFileExecutor()
                assertTrue(blocked.isFile)
                assertEquals("bloqueado", blocked.readText())
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `near miss waits for quiet after a session and is blocked during another live state`() {
        WakeWordServiceHarness().use { h ->
            val dir = h.artifactDir()
            h.installCoreLink(loader = { enrolled() })
            h.recordSetup = { it.feed.pushPcm(2560) }
            h.engineSetup = { control ->
                var calls = 0
                control.process = { _, _ ->
                    calls++
                    if (calls == 1) {
                        control.score = 0.9f
                        control.inferenceCounter.incrementAndGet()
                        0.9f
                    } else {
                        null
                    }
                }
            }
            h.liveRun = { rec ->
                rec.stateMachine.resetToIdle("fin")
                app.tsukumo.live.webrtc.LiveWebRtcSession.SessionResult(
                    ok = true,
                    sessionId = rec.sessionId,
                    detectorStopped = false,
                    error = null,
                    report = org.json.JSONObject(),
                )
            }
            try {
                h.create()
                h.start()
                awaitUntil("sesion termina") {
                    h.liveSessions.size == 1 &&
                        h.liveRunFinished.get() == h.liveSessions.size &&
                        Thread.getAllStackTraces().keys.none {
                            it.isAlive && it.name == "webrtc-session"
                        }
                }
                val record = h.recordControls.single()
                val engine = h.engineControls.single()
                val scores = java.util.concurrent.ConcurrentLinkedQueue<Float>()
                engine.process = process@{ _, _ ->
                    val score = scores.poll() ?: return@process null
                    engine.score = score
                    engine.inferenceCounter.incrementAndGet()
                    null
                }

                scores.addAll(listOf(0.8f, 0.4f))
                record.feed.pushReads(2, 2560)
                awaitUntil("casi activacion bloqueada por pausa") {
                    record.feed.processed(3)
                }
                assertFalse(File(dir, "near-misses").exists())

                h.clock.addAndGet(4_000L)
                val stateMachine = h.liveSessions.single().stateMachine
                assertTrue(stateMachine.tryBeginTrigger("manual"))
                assertTrue(ListeningStatus.isLiveSessionActive)
                scores.addAll(listOf(0.4f, 0.8f, 0.4f))
                record.feed.pushReads(3, 2560)
                awaitUntil("casi activacion bloqueada por live") {
                    record.feed.processed(6)
                }
                h.stopAndAwaitFileExecutor()
                assertFalse(File(dir, "near-misses").exists())
                stateMachine.resetToIdle("fin manual")
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `near miss clip submission is dropped after the file executor shuts down`() {
        WakeWordServiceHarness().use { h ->
            val dir = Files.createTempDirectory("wws-near-reject").toFile()
            h.filesDirOverride = dir
            val submissions = AtomicInteger(0)
            h.fileExecutorExecuteHook = { submissions.incrementAndGet() }
            h.recordSetup = { record ->
                record.unblockOnStop = false
                record.feed.pushPcm(2560)
            }
            h.engineSetup = { control ->
                var calls = 0
                control.process = { _, _ ->
                    calls++
                    if (calls == 1) {
                        control.score = 0.8f
                        control.inferenceCounter.incrementAndGet()
                    }
                    null
                }
            }
            try {
                h.create()
                h.start()
                // readCount sube antes de procesar el pico. Solo con el hilo ya
                // bloqueado en la lectura siguiente el episodio quedó abierto y
                // el hilo no puede cerrarlo hasta feed.stop(), tras el shutdown.
                awaitUntil("pico procesado y lectura siguiente bloqueada") {
                    h.recordControls.singleOrNull()?.feed?.let {
                        it.readCount.get() == 1 && it.blocked.get()
                    } == true
                }
                h.destroy()
                assertEquals(0, submissions.get())
                h.recordControls.single().feed.stop()
                awaitUntil("hilo de audio termina") {
                    Thread.getAllStackTraces().keys.none {
                        it.isAlive && it.name == "wake-word"
                    }
                }
                assertEquals(1, h.recordControls.single().releaseCalls.get())
                assertEquals(1, h.wakeLockReleases.single().get())
                h.awaitFileExecutorStopped()
                assertEquals(if (BuildConfig.DEBUG) 1 else 0, submissions.get())
                assertFalse(File(dir, "near-misses").exists())
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `near miss episode with an empty aligned ring does not write`() {
        WakeWordServiceHarness().use { h ->
            val dir = Files.createTempDirectory("wws-near-empty").toFile()
            h.filesDirOverride = dir
            h.recordSetup = { it.feed.pushPcm(1) }
            h.engineSetup = { control ->
                var calls = 0
                control.process = { _, _ ->
                    calls++
                    if (calls == 1) {
                        control.score = 0.8f
                        control.inferenceCounter.incrementAndGet()
                    }
                    null
                }
            }
            try {
                h.create()
                h.start()
                awaitUntil("pico con un byte") {
                    h.recordControls.singleOrNull()?.feed?.processed(1) == true
                }
                h.start(WakeWordService.ACTION_STOP)
                awaitUntil("audio termina") {
                    Thread.getAllStackTraces().keys.none {
                        it.isAlive && it.name == "wake-word"
                    }
                }
                h.stopAndAwaitFileExecutor()
                assertEquals(1, h.recordControls.single().releaseCalls.get())
                assertFalse(File(dir, "near-misses").exists())
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `near miss clip recheck after clock retreat skips the clip`() {
        WakeWordServiceHarness().use { h ->
            val dir = Files.createTempDirectory("wws-near-retreat").toFile()
            h.filesDirOverride = dir
            h.configureCoreDetection()
            h.recordSetup = { it.feed.pushPcm(2560) }
            try {
                h.create()
                h.start()
                awaitUntil("sesion termina") {
                    h.liveSessions.size == 1 &&
                        h.liveRunFinished.get() == h.liveSessions.size &&
                        Thread.getAllStackTraces().keys.none {
                            it.isAlive && it.name == "webrtc-session"
                        }
                }
                val record = h.recordControls.single()
                val engine = h.engineControls.single()
                var calls = 1
                engine.process = { _, _ ->
                    calls++
                    val score = when (calls) {
                        2 -> 0.4f
                        3 -> 0.8f
                        else -> 0.4f
                    }
                    engine.score = score
                    engine.inferenceCounter.incrementAndGet()
                    null
                }
                val closedAt = h.clock.get()
                h.clockAutoAdvance = -100L
                h.clock.set(closedAt + 4_300L)
                record.feed.pushReads(3, 2560)
                awaitUntil("episodio procesado") {
                    record.feed.processed(4)
                }
                h.stopAndAwaitFileExecutor()
                assertEquals(1, h.recordControls.single().releaseCalls.get())
                assertFalse(File(dir, "near-misses").exists())
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `a failed launch closes its near miss episode and clears the pending session`() {
        WakeWordServiceHarness().use { h ->
            val dir = h.artifactDir()
            h.installCoreLink(loader = { enrolled() })
            h.engineSetup = { control ->
                var calls = 0
                control.process = { _, _ ->
                    calls++
                    when (calls) {
                        1 -> {
                            control.score = 0.9f
                            control.inferenceCounter.incrementAndGet()
                            0.9f
                        }
                        2 -> {
                            control.score = 0.8f
                            control.inferenceCounter.incrementAndGet()
                            null
                        }
                        3 -> {
                            control.score = 0.4f
                            control.inferenceCounter.incrementAndGet()
                            null
                        }
                        else -> null
                    }
                }
            }
            try {
                h.create()
                h.start()
                awaitUntil("audio loop arranca") {
                    h.recordControls.singleOrNull()?.startCalls?.get() == 1
                }
                h.threadStartFailure = RuntimeException("no arranca el hilo WebRTC")
                h.recordControls.single().feed.pushPcm(2560)
                awaitUntil("lanzamiento fallido") {
                    h.nackTones() == 1 &&
                        h.broadcastsOf(WakeWordService.ACTION_LIVE_STATE)
                            .any { it.extras[WakeWordService.EXTRA_LIVE_STATE] == "FAILED" }
                }
                h.clock.addAndGet(4_300L)
                h.recordControls.single().feed.pushPcm(2560)
                h.recordControls.single().feed.pushPcm(2560)
                awaitUntil("episodio de casi activacion procesado") {
                    h.recordControls.single().feed.processed(3)
                }
                h.stopAndAwaitFileExecutor()
                val nearMissDir = File(dir, "near-misses")
                if (BuildConfig.DEBUG) {
                    awaitUntil("clip de casi activacion tras lanzamiento fallido") {
                        nearMissDir.listFiles { f -> f.isFile && f.name.endsWith(".wav") }
                            ?.isNotEmpty() == true
                    }
                    assertEquals(1, nearMissDir.listFiles { f -> f.isFile && f.name.endsWith(".wav") }!!.size)
                } else {
                    assertFalse(nearMissDir.exists())
                }
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    private fun nearMissPair(h: WakeWordServiceHarness, pairCount: Int = 1) {
        h.recordSetup = { it.feed.pushReads(pairCount * 2, 2560) }
        h.engineSetup = { control ->
            var calls = 0
            control.process = { _, _ ->
                calls++
                val score = if (calls % 2 == 1) 0.8f else 0.4f
                control.score = score
                control.inferenceCounter.incrementAndGet()
                null
            }
        }
    }

}
