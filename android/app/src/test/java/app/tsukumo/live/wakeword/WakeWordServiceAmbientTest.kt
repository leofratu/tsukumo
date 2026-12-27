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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class WakeWordServiceAmbientTest : WakeWordServiceTestBase() {
    @Test
    fun `ambient capture writes a wav chunk and stops from the broadcast receiver`() {
        WakeWordServiceHarness().use { h ->
            val dir = h.artifactDir()
            h.recordSetup = { it.feed.pushPcm(2560) }
            try {
                h.create()
                if (!BuildConfig.DEBUG) {
                    assertTrue(h.receivers.isEmpty())
                    return@use
                }
                h.start()
                awaitUntil("lectura en el anillo") {
                    h.recordControls.single().feed.processed(1)
                }
                val capture = h.receivers[1].receiver
                capture.onReceive(h.service, h.intent(WakeWordService.ACTION_START_CAPTURE))
                h.awaitAmbientControlWaiting()
                awaitUntil("escritor ambiente arranca") {
                    Thread.getAllStackTraces().keys.any { it.isAlive && it.name == "ambient" }
                }
                h.recordControls.single().feed.pushPcm(2560)
                awaitUntil("segunda lectura") {
                    h.recordControls.single().feed.processed(2)
                }
                capture.onReceive(h.service, h.intent(WakeWordService.ACTION_STOP_CAPTURE))
                val ambientDir = File(dir, "ambient")
                awaitUntil("chunk ambiente cerrado") {
                    ambientDir.listFiles { f -> f.isFile && f.name.endsWith(".wav") }?.isNotEmpty() == true
                }
                val file = ambientDir.listFiles { f -> f.isFile && f.name.endsWith(".wav") }!!.single()
                assertTrue(file.name.startsWith("amb-"))
                assertEquals(44L + 2560L, file.length())
                assertTrue(ListeningStatus.isRunning)
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `ambient capture writer error clears the active writer and duplicate start is ignored`() {
        WakeWordServiceHarness().use { h ->
            val dir = h.artifactDir()
            val ambientDir = File(dir, "ambient").apply { mkdirs() }
            assertTrue(ambientDir.setWritable(false))
            h.recordSetup = { it.feed.pushPcm(2560) }
            try {
                h.create()
                if (!BuildConfig.DEBUG) {
                    assertTrue(h.receivers.isEmpty())
                    return@use
                }
                val capture = h.receivers[1].receiver
                capture.onReceive(h.service, h.intent(WakeWordService.ACTION_STOP_CAPTURE))
                capture.onReceive(h.service, h.intent(WakeWordService.ACTION_START_CAPTURE))
                awaitUntil("sin sesion no arranca ambiente") {
                    Thread.getAllStackTraces().keys.none { it.isAlive && it.name == "ambient" }
                }
                h.start()
                awaitUntil("lectura en el anillo") {
                    h.recordControls.single().feed.processed(1)
                }
                val oneMinute = h.intent(WakeWordService.ACTION_START_CAPTURE).also {
                    h.intents.of(it).extras[WakeWordService.EXTRA_MINUTES] = 1
                }
                capture.onReceive(h.service, oneMinute)
                capture.onReceive(h.service, h.intent(WakeWordService.ACTION_START_CAPTURE))
                h.awaitAmbientControlWaiting()
                h.recordControls.single().feed.pushPcm(2560)
                awaitUntil("escritor ambiente termina por fallo") {
                    Thread.getAllStackTraces().keys.none { it.isAlive && it.name == "ambient" }
                }
                assertTrue(ListeningStatus.isRunning)
            } finally {
                ambientDir.setWritable(true)
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `ambient start failure and rejected control after destroy are ignored`() {
        WakeWordServiceHarness().use { h ->
            val dir = h.artifactDir()
            File(dir, "ambient").writeText("bloqueado")
            h.recordSetup = { it.feed.pushPcm(2560) }
            try {
                h.create()
                if (!BuildConfig.DEBUG) {
                    assertTrue(h.receivers.isEmpty())
                    return@use
                }
                val capture = h.receivers[1].receiver
                h.start()
                awaitUntil("lectura en el anillo") {
                    h.recordControls.single().feed.processed(1)
                }
                capture.onReceive(h.service, h.intent(WakeWordService.ACTION_START_CAPTURE))
                h.awaitAmbientControlWaiting()
                h.destroy()
                capture.onReceive(h.service, h.intent(WakeWordService.ACTION_STOP_CAPTURE))
                assertTrue(File(dir, "ambient").isFile)
                assertTrue(
                    Thread.getAllStackTraces().keys.none { it.isAlive && it.name == "ambient" },
                )
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `stopping listening closes an active ambient writer`() {
        WakeWordServiceHarness().use { h ->
            val dir = Files.createTempDirectory("wws-amb-stop").toFile()
            h.filesDirOverride = dir
            h.recordSetup = { it.feed.pushPcm(2560) }
            try {
                h.create()
                if (!BuildConfig.DEBUG) {
                    assertTrue(h.receivers.isEmpty())
                    return@use
                }
                h.start()
                awaitUntil("lectura en el anillo") {
                    h.recordControls.single().feed.processed(1)
                }
                val capture = h.receivers[1].receiver
                capture.onReceive(h.service, h.intent(WakeWordService.ACTION_START_CAPTURE))
                h.awaitAmbientControlWaiting()
                awaitUntil("escritor ambiente arranca") {
                    Thread.getAllStackTraces().keys.any { it.isAlive && it.name == "ambient" }
                }
                h.recordControls.single().feed.pushPcm(2560)
                awaitUntil("segunda lectura") {
                    h.recordControls.single().feed.processed(2)
                }
                h.start(WakeWordService.ACTION_STOP)
                awaitUntil("servicio y ambiente terminan") {
                    !ListeningStatus.isRunning &&
                        Thread.getAllStackTraces().keys.none {
                            it.isAlive && (it.name == "wake-word" || it.name == "ambient")
                        }
                }
                val ambientDir = File(dir, "ambient")
                assertTrue(
                    ambientDir.listFiles { f -> f.isFile && f.name.endsWith(".wav") }?.isNotEmpty() == true,
                )
                assertEquals(1, h.recordControls.single().releaseCalls.get())
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `unchecking the recording preference closes the ambient capture`() {
        WakeWordServiceHarness(mapOf(Settings.KEY_RECORDING_ENABLED to false)).use { h ->
            val dir = Files.createTempDirectory("wws-amb-switch").toFile()
            h.filesDirOverride = dir
            h.recordSetup = { it.feed.pushPcm(2560) }
            try {
                h.create()
                if (!BuildConfig.DEBUG) {
                    assertTrue(h.receivers.isEmpty())
                    return@use
                }
                h.start()
                awaitUntil("lectura en el anillo") {
                    h.recordControls.single().feed.readCount.get() == 1
                }
                Settings.setRecordingEnabled(h.service, true)
                val capture = h.receivers[1].receiver
                capture.onReceive(h.service, h.intent(WakeWordService.ACTION_START_CAPTURE))
                h.awaitAmbientControlWaiting()
                awaitUntil("escritor ambiente arranca") {
                    Thread.getAllStackTraces().keys.any { it.isAlive && it.name == "ambient" }
                }
                h.recordControls.single().feed.pushPcm(2560)
                awaitUntil("segunda lectura") {
                    h.recordControls.single().feed.readCount.get() == 2
                }

                Settings.setRecordingEnabled(h.service, false)

                awaitUntil("la captura ambiente se cierra") {
                    Thread.getAllStackTraces().keys.none { it.isAlive && it.name == "ambient" }
                }
                val chunk = File(dir, "ambient").listFiles()!!.single()
                assertTrue(chunk.name.endsWith(".wav"))
                assertTrue(ListeningStatus.isRunning)
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `capture receiver ignores null and unknown intents in debug`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            if (!BuildConfig.DEBUG) {
                assertTrue(h.receivers.isEmpty())
                return@use
            }
            val capture = h.receivers[1].receiver
            capture.onReceive(h.service, null)
            capture.onReceive(h.service, h.intent("otra.accion"))
            assertTrue(Thread.getAllStackTraces().keys.none { it.isAlive && it.name == "ambient" })
        }
    }

    @Test
    fun `capture receiver ignores action strings with colliding hashes`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            if (!BuildConfig.DEBUG) {
                assertTrue(h.receivers.isEmpty())
                return@use
            }
            val capture = h.receivers[1].receiver
            capture.onReceive(h.service, h.intent("wepjtf\uff6d\u001c"))
            capture.onReceive(h.service, h.intent("xgnybm\u5e9d\u0001"))
            assertTrue(Thread.getAllStackTraces().keys.none { it.isAlive && it.name == "ambient" })
        }
    }

    @Test
    fun `ambient start is skipped while a session is ending after a failed read`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            if (!BuildConfig.DEBUG) {
                assertTrue(h.receivers.isEmpty())
                return@use
            }
            val dir = h.artifactDir()
            h.recordSetup = {
                it.feed.pushPcm(2560)
                it.feed.push(ReadFeed.Step.Return(0))
            }
            h.engineSetup = detectionOnFirstRead()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            h.fileExecutorExecuteHook = {
                h.fileExecutorExecuteHook = null
                entered.countDown()
                assertTrue(release.await(8, TimeUnit.SECONDS))
            }
            try {
                h.start()
                awaitUntil("finishSession bloqueado antes de detach") { entered.count == 0L }
                val capture = h.receivers[1].receiver
                capture.onReceive(h.service, h.intent(WakeWordService.ACTION_START_CAPTURE))
                h.awaitAmbientControlWaiting()
                assertTrue(
                    Thread.getAllStackTraces().keys.none {
                        it.isAlive && it.name == "ambient"
                    },
                )
                assertFalse(File(dir, "ambient").exists())
            } finally {
                release.countDown()
            }
            awaitUntil("audio termina") {
                Thread.getAllStackTraces().keys.none {
                    it.isAlive && it.name == "wake-word"
                }
            }
            h.stopAndAwaitFileExecutor()
            assertEquals(1, h.recordControls.single().releaseCalls.get())
            assertFalse(ListeningStatus.isRunning)
        }
    }
}
