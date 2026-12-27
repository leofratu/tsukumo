package app.tsukumo.live.wakeword

import app.tsukumo.live.BuildConfig
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.WakeWordService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class WakeWordServiceClipTest : WakeWordServiceTestBase() {
    @Test
    fun `detection clip is written only in debug builds`() {
        WakeWordServiceHarness().use { h ->
            val dir = h.artifactDir()
            h.recordSetup = { it.feed.pushReads(16, 2560) }
            h.engineSetup = detectionOnFirstRead()
            try {
                h.create()
                h.start()
                if (BuildConfig.DEBUG) {
                    val clips = File(dir, "detections")
                    awaitUntil("clip de deteccion escrito") {
                        clips.listFiles { f -> f.isFile && f.name.endsWith(".wav") }?.isNotEmpty() == true
                    }
                    val file = clips.listFiles { f -> f.isFile && f.name.endsWith(".wav") }!!.single()
                    assertTrue(file.name.startsWith("det-"))
                    assertTrue(file.name.endsWith("-0.900.wav"))
                    assertEquals(44L + 2560L + 32000L, file.length())
                    val header = file.readBytes().copyOfRange(0, 4)
                    assertEquals("RIFF", String(header, Charsets.US_ASCII))
                } else {
                    awaitUntil("deteccion en release") {
                        h.broadcastsOf(WakeWordService.ACTION_DETECTED).isNotEmpty()
                    }
                    awaitUntil("lecturas procesadas") {
                        h.recordControls.single().feed.processed(16)
                    }
                    assertFalse(File(dir, "detections").exists())
                    assertFalse(File(dir, "near-misses").exists())
                }
            } finally {
                h.stopAndAwaitFileExecutor()
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `a second detection before the previous post-roll keeps one clip`() {
        WakeWordServiceHarness().use { h ->
            val dir = h.artifactDir()
            h.recordSetup = { it.feed.pushReads(20, 2560) }
            h.engineSetup = { control ->
                var calls = 0
                control.process = { _, _ ->
                    calls++
                    if (calls <= 2) {
                        control.score = 0.9f
                        control.inferenceCounter.incrementAndGet()
                        0.9f
                    } else {
                        null
                    }
                }
            }
            try {
                h.create()
                h.start()
                awaitUntil("dos detecciones") {
                    h.broadcastsOf(WakeWordService.ACTION_DETECTED).size == 2 &&
                        h.recordControls.single().feed.processed(20)
                }
                h.stopAndAwaitFileExecutor()
                val clips = File(dir, "detections")
                if (BuildConfig.DEBUG) {
                    val files = clips.listFiles { f -> f.isFile && f.name.endsWith(".wav") }!!
                    assertEquals(1, files.size)
                } else {
                    assertFalse(clips.exists())
                }
                assertEquals(2, Settings.count(h.service))
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `stopping during the post-roll writes the partial clip in debug only`() {
        WakeWordServiceHarness().use { h ->
            val dir = h.artifactDir()
            h.recordSetup = { it.feed.pushReads(2, 2560) }
            h.engineSetup = detectionOnFirstRead()
            try {
                h.create()
                h.start()
                awaitUntil("clip pendiente") {
                    h.broadcastsOf(WakeWordService.ACTION_DETECTED).isNotEmpty() &&
                        h.recordControls.single().feed.processed(2)
                }
                h.start(WakeWordService.ACTION_STOP)
                h.stopAndAwaitFileExecutor()
                val clips = File(dir, "detections")
                if (BuildConfig.DEBUG) {
                    val file = clips.listFiles { f -> f.isFile && f.name.endsWith(".wav") }!!.single()
                    assertEquals(44L + 2560L + 2560L, file.length())
                } else {
                    assertFalse(clips.exists())
                }
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `destroying during the post-roll still writes the partial clip in debug only`() {
        WakeWordServiceHarness().use { h ->
            val dir = h.artifactDir()
            h.recordSetup = { it.feed.pushReads(2, 2560) }
            h.engineSetup = detectionOnFirstRead()
            try {
                h.create()
                h.start()
                awaitUntil("clip pendiente") {
                    h.broadcastsOf(WakeWordService.ACTION_DETECTED).isNotEmpty() &&
                        h.recordControls.single().feed.processed(2)
                }
                // El clip sale del cierre del hilo de audio: el escritor tiene que seguir abierto.
                h.destroy()
                val clips = File(dir, "detections")
                if (BuildConfig.DEBUG) {
                    awaitUntil("clip parcial escrito") {
                        clips.listFiles { f -> f.isFile && f.name.endsWith(".wav") }?.isNotEmpty() == true
                    }
                    val file = clips.listFiles { f -> f.isFile && f.name.endsWith(".wav") }!!.single()
                    assertEquals(44L + 2560L + 2560L, file.length())
                } else {
                    assertFalse(clips.exists())
                }
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `clip writer survives an unavailable detections directory`() {
        WakeWordServiceHarness().use { h ->
            val dir = h.artifactDir()
            val unavailable = File(dir, "detections")
            unavailable.writeText("no es carpeta")
            h.recordSetup = { it.feed.pushReads(16, 2560) }
            h.engineSetup = detectionOnFirstRead()
            try {
                h.create()
                h.start()
                awaitUntil("deteccion procesada") {
                    h.recordControls.single().feed.processed(16)
                }
                h.stopAndAwaitFileExecutor()
                assertTrue(unavailable.isFile)
                assertEquals("no es carpeta", unavailable.readText())
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `clip writer swallows a disk write failure`() {
        WakeWordServiceHarness().use { h ->
            val dir = h.artifactDir()
            val clips = File(dir, "detections").apply { mkdirs() }
            assertTrue("no se pudo quitar escritura al directorio", clips.setWritable(false))
            h.recordSetup = { it.feed.pushReads(16, 2560) }
            h.engineSetup = detectionOnFirstRead()
            try {
                h.create()
                h.start()
                awaitUntil("deteccion procesada") {
                    h.recordControls.single().feed.processed(16)
                }
                h.stopAndAwaitFileExecutor()
                if (BuildConfig.DEBUG) {
                    assertFalse(
                        clips.listFiles { f -> f.isFile && f.name.endsWith(".wav") }?.isNotEmpty() == true,
                    )
                }
            } finally {
                clips.setWritable(true)
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `clip retention keeps the newest files and drops temps and old clips`() {
        WakeWordServiceHarness().use { h ->
            val dir = h.artifactDir()
            val clips = File(dir, "detections").apply { mkdirs() }
            for (i in 1..302) {
                File(clips, "det-$i-0.100.wav").writeBytes(ByteArray(8))
            }
            val tmp = File(clips, "det-999-0.100.wav.tmp").apply { writeBytes(ByteArray(4)) }
            val malformed = File(clips, "det-bad-name.wav").apply { writeBytes(ByteArray(2)) }
            h.recordSetup = { it.feed.pushReads(16, 2560) }
            h.engineSetup = detectionOnFirstRead()
            try {
                h.create()
                h.start()
                awaitUntil("deteccion procesada") {
                    h.recordControls.single().feed.processed(16)
                }
                h.stopAndAwaitFileExecutor()
                if (BuildConfig.DEBUG) {
                    val valid = clips.listFiles { f ->
                        f.isFile && f.name.matches(Regex("det-\\d+-0\\.100\\.wav")) ||
                            f.isFile && f.name.startsWith("det-") && f.name.endsWith(".wav") &&
                            f.name.removePrefix("det-").substringBefore('-').toLongOrNull() != null
                    }!!
                    assertEquals(300, valid.size)
                    assertFalse(File(clips, "det-1-0.100.wav").exists())
                    assertTrue(File(clips, "det-302-0.100.wav").exists())
                    assertFalse(tmp.exists())
                    assertTrue(malformed.exists())
                } else {
                    assertEquals(303, clips.listFiles { f -> f.isFile && f.name.endsWith(".wav") }!!.size)
                    assertTrue(tmp.exists())
                    assertTrue(malformed.exists())
                }
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `prune detections ignores unrelated files and still limits valid clips`() {
        WakeWordServiceHarness().use { h ->
            val dir = Files.createTempDirectory("wws-clip-prune").toFile()
            h.filesDirOverride = dir
            val clips = File(dir, "detections").apply { mkdirs() }
            for (i in 1..301) {
                File(clips, "det-$i-0.100.wav").writeBytes(ByteArray(8))
            }
            File(clips, "det-dir.wav.tmp").mkdirs()
            File(clips, "other.wav.tmp").writeBytes(ByteArray(2))
            File(clips, "det-not-temp.txt").writeBytes(ByteArray(2))
            File(clips, "det-dir.wav").mkdirs()
            File(clips, "other.wav").writeBytes(ByteArray(2))
            File(clips, "det-not-wav.txt").writeBytes(ByteArray(2))
            h.recordSetup = { it.feed.pushReads(16, 2560) }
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
            try {
                h.create()
                h.start()
                awaitUntil("deteccion procesada") {
                    h.recordControls.single().feed.processed(16)
                }
                h.stopAndAwaitFileExecutor()
                if (BuildConfig.DEBUG) {
                    val valid = clips.listFiles { f ->
                        f.isFile && f.name.startsWith("det-") && f.name.endsWith(".wav") &&
                            f.name.removePrefix("det-").substringBefore('-').toLongOrNull() != null
                    }!!
                    assertEquals(300, valid.size)
                    assertTrue(File(clips, "det-dir.wav.tmp").isDirectory)
                    assertTrue(File(clips, "other.wav.tmp").isFile)
                    assertTrue(File(clips, "det-not-temp.txt").isFile)
                    assertTrue(File(clips, "det-dir.wav").isDirectory)
                    assertTrue(File(clips, "other.wav").isFile)
                    assertTrue(File(clips, "det-not-wav.txt").isFile)
                }
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `clip submission is dropped after the file executor shuts down`() {
        WakeWordServiceHarness().use { h ->
            val dir = Files.createTempDirectory("wws-reject").toFile()
            h.filesDirOverride = dir
            h.recordSetup = { record ->
                record.unblockOnStop = false
                record.feed.pushPcm(1)
            }
            h.engineSetup = { control ->
                var calls = 0
                control.process = { _, _ ->
                    calls++
                    if (calls == 1) {
                        control.score = 0.8f
                        control.inferenceCounter.incrementAndGet()
                        0.9f
                    } else {
                        null
                    }
                }
            }
            try {
                h.create()
                h.start()
                awaitUntil("deteccion con post-roll pendiente") {
                    h.recordControls.singleOrNull()?.feed?.readCount?.get() == 1 &&
                        h.recordControls.single().feed.blocked.get() &&
                        h.broadcastsOf(WakeWordService.ACTION_DETECTED).isNotEmpty()
                }
                h.destroy()
                h.recordControls.single().feed.stop()
                awaitUntil("hilo de audio termina") {
                    Thread.getAllStackTraces().keys.none {
                        it.isAlive && it.name == "wake-word"
                    }
                }
                assertEquals(1, h.recordControls.single().releaseCalls.get())
                assertFalse(File(dir, "detections").exists())
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `clip prune handles an unreadable detections directory`() {
        WakeWordServiceHarness().use { h ->
            val dir = Files.createTempDirectory("wws-clip-unreadable").toFile()
            h.filesDirOverride = dir
            val clips = File(dir, "detections").apply { mkdirs() }
            val perms = java.nio.file.attribute.PosixFilePermissions.fromString("-wx------")
            Files.setPosixFilePermissions(clips.toPath(), perms)
            h.recordSetup = { it.feed.pushReads(16, 2560) }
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
            try {
                h.create()
                h.start()
                awaitUntil("deteccion procesada") {
                    h.recordControls.single().feed.processed(16)
                }
                h.stopAndAwaitFileExecutor()
                assertEquals(1, h.recordControls.single().releaseCalls.get())
                if (BuildConfig.DEBUG) {
                    Files.setPosixFilePermissions(
                        clips.toPath(),
                        java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"),
                    )
                    assertEquals(
                        1,
                        clips.listFiles { f -> f.isFile && f.name.endsWith(".wav") }!!.size,
                    )
                }
            } finally {
                runCatching {
                    Files.setPosixFilePermissions(
                        clips.toPath(),
                        java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"),
                    )
                }
                dir.deleteRecursively()
            }
        }
    }
}
