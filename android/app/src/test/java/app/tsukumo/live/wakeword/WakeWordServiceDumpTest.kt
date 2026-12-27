package app.tsukumo.live.wakeword

import android.content.BroadcastReceiver
import app.tsukumo.live.BuildConfig
import app.tsukumo.live.WakeWordService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import java.io.File
import java.nio.file.Files

class WakeWordServiceDumpTest : WakeWordServiceTestBase() {
    @Test
    fun `dump receiver copies the ring to a wav and keeps the newest five`() {
        WakeWordServiceHarness().use { h ->
            val dir = h.artifactDir()
            h.recordSetup = { it.feed.pushPcm(2560) }
            try {
                h.create()
                if (!BuildConfig.DEBUG) {
                    assertTrue(h.receivers.isEmpty())
                    return@use
                }
                val dump = h.receivers[0].receiver
                val spy = Mockito.spy(dump)
                val pending = Mockito.mock(BroadcastReceiver.PendingResult::class.java)
                Mockito.doReturn(pending).`when`(spy).goAsync()
                for (i in 1..7) {
                    File(dir, "dump-000000000000$i.wav").writeBytes(ByteArray(4))
                }
                val tmp = File(dir, "dump-0000000000-1.wav.tmp").apply { writeBytes(ByteArray(4)) }
                h.start()
                awaitUntil("lectura en el anillo") {
                    h.recordControls.single().feed.processed(1)
                }
                spy.onReceive(h.service, h.intent(WakeWordService.ACTION_DUMP_AUDIO))
                Mockito.verify(pending, Mockito.timeout(5_000)).finish()
                val dumps = dir.listFiles { f -> f.isFile && f.name.startsWith("dump-") && f.name.endsWith(".wav") }!!
                assertEquals(5, dumps.size)
                assertFalse(File(dir, "dump-0000000000001.wav").exists())
                assertFalse(tmp.exists())
                val newest = dumps.maxByOrNull { it.name }!!
                assertEquals(44L + 2560L, newest.length())
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `dump receiver ignores other actions and a null intent`() {
        WakeWordServiceHarness().use { h ->
            val dir = h.artifactDir()
            try {
                h.create()
                if (!BuildConfig.DEBUG) {
                    assertTrue(h.receivers.isEmpty())
                    return@use
                }
                val dump = h.receivers[0].receiver
                val spy = Mockito.spy(dump)
                spy.onReceive(h.service, h.intent("otra.accion"))
                spy.onReceive(h.service, null)
                Mockito.verify(spy, Mockito.never()).goAsync()
                assertEquals(0, dir.listFiles { f -> f.name.startsWith("dump-") }?.size)
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `dump skips when not listening and finishes the pending result`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            if (!BuildConfig.DEBUG) {
                assertTrue(h.receivers.isEmpty())
                return@use
            }
            val spy = Mockito.spy(h.receivers[0].receiver)
            val pending = Mockito.mock(BroadcastReceiver.PendingResult::class.java)
            Mockito.doReturn(pending).`when`(spy).goAsync()
            spy.onReceive(h.service, h.intent(WakeWordService.ACTION_DUMP_AUDIO))
            Mockito.verify(pending, Mockito.timeout(5_000)).finish()
        }
    }

    @Test
    fun `dump after destroy is rejected and finishes the pending result`() {
        WakeWordServiceHarness().use { h ->
            h.create()
            if (!BuildConfig.DEBUG) {
                assertTrue(h.receivers.isEmpty())
                return@use
            }
            val spy = Mockito.spy(h.receivers[0].receiver)
            val pending = Mockito.mock(BroadcastReceiver.PendingResult::class.java)
            Mockito.doReturn(pending).`when`(spy).goAsync()
            h.destroy()
            spy.onReceive(h.service, h.intent(WakeWordService.ACTION_DUMP_AUDIO))
            Mockito.verify(pending, Mockito.timeout(5_000)).finish()
        }
    }

    @Test
    fun `dump disk failure does not crash the receiver`() {
        WakeWordServiceHarness().use { h ->
            val broken = File(Files.createTempDirectory("wws-broken").toFile(), "file").apply {
                writeText("x")
            }
            h.filesDirOverride = broken
            h.recordSetup = { it.feed.pushPcm(2560) }
            try {
                h.create()
                if (!BuildConfig.DEBUG) {
                    assertTrue(h.receivers.isEmpty())
                    return@use
                }
                val spy = Mockito.spy(h.receivers[0].receiver)
                val pending = Mockito.mock(BroadcastReceiver.PendingResult::class.java)
                Mockito.doReturn(pending).`when`(spy).goAsync()
                h.start()
                awaitUntil("lectura en el anillo") {
                    h.recordControls.single().feed.processed(1)
                }
                spy.onReceive(h.service, h.intent(WakeWordService.ACTION_DUMP_AUDIO))
                Mockito.verify(pending, Mockito.timeout(5_000)).finish()
                assertTrue(broken.isFile)
            } finally {
                broken.parentFile.deleteRecursively()
            }
        }
    }

    @Test
    fun `prune ignores directories and unrelated names while keeping five dumps`() {
        WakeWordServiceHarness().use { h ->
            val dir = Files.createTempDirectory("wws-dump-prune").toFile()
            h.filesDirOverride = dir
            h.recordSetup = { it.feed.pushPcm(2560) }
            try {
                h.create()
                if (!BuildConfig.DEBUG) {
                    assertTrue(h.receivers.isEmpty())
                    return@use
                }
                File(dir, "dump-dir.wav.tmp").mkdirs()
                File(dir, "other.wav.tmp").writeBytes(ByteArray(2))
                File(dir, "dump-not-temp.txt").writeBytes(ByteArray(2))
                File(dir, "dump-dir.wav").mkdirs()
                File(dir, "other.wav").writeBytes(ByteArray(2))
                File(dir, "dump-not-wav.txt").writeBytes(ByteArray(2))
                for (i in 1..6) {
                    File(dir, "dump-000000000000$i.wav").writeBytes(ByteArray(2))
                }
                val spy = Mockito.spy(h.receivers[0].receiver)
                val pending = Mockito.mock(BroadcastReceiver.PendingResult::class.java)
                Mockito.doReturn(pending).`when`(spy).goAsync()
                h.start()
                awaitUntil("lectura en el anillo") {
                    h.recordControls.single().feed.processed(1)
                }
                spy.onReceive(h.service, h.intent(WakeWordService.ACTION_DUMP_AUDIO))
                Mockito.verify(pending, Mockito.timeout(5_000)).finish()
                val dumps = dir.listFiles { f ->
                    f.isFile && f.name.startsWith("dump-") && f.name.endsWith(".wav") &&
                        f.name.removePrefix("dump-").substringBefore('.').toLongOrNull() != null
                }!!
                assertEquals(5, dumps.size)
                assertTrue(File(dir, "dump-dir.wav.tmp").isDirectory)
                assertTrue(File(dir, "other.wav.tmp").isFile)
                assertTrue(File(dir, "dump-not-temp.txt").isFile)
                assertTrue(File(dir, "dump-dir.wav").isDirectory)
                assertTrue(File(dir, "other.wav").isFile)
                assertTrue(File(dir, "dump-not-wav.txt").isFile)
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `dump prune handles a null temp listing and a null dump listing`() {
        WakeWordServiceHarness().use { h ->
            val real = Files.createTempDirectory("wws-scripted-null").toFile()
            val dir = ScriptedDir(real)
            h.filesDirOverride = dir
            h.recordSetup = { it.feed.pushPcm(2560) }
            try {
                h.create()
                if (!BuildConfig.DEBUG) {
                    assertTrue(h.receivers.isEmpty())
                    return@use
                }
                dir.respond = { call ->
                    if (call == 1) null else emptyArray()
                }
                val spy = Mockito.spy(h.receivers[0].receiver)
                val pending = Mockito.mock(BroadcastReceiver.PendingResult::class.java)
                Mockito.doReturn(pending).`when`(spy).goAsync()
                h.start()
                awaitUntil("lectura en el anillo") {
                    h.recordControls.single().feed.processed(1)
                }
                spy.onReceive(h.service, h.intent(WakeWordService.ACTION_DUMP_AUDIO))
                Mockito.verify(pending, Mockito.timeout(5_000)).finish()
                assertEquals(2, dir.calls)
                val dumps = real.listFiles { f -> f.isFile && f.name.startsWith("dump-") && f.name.endsWith(".wav") }!!
                assertEquals(1, dumps.size)
                assertEquals(44L + 2560L, dumps.single().length())

                dir.calls = 0
                dir.respond = { call ->
                    if (call == 1) emptyArray() else null
                }
                val spy2 = Mockito.spy(h.receivers[0].receiver)
                val pending2 = Mockito.mock(BroadcastReceiver.PendingResult::class.java)
                Mockito.doReturn(pending2).`when`(spy2).goAsync()
                spy2.onReceive(h.service, h.intent(WakeWordService.ACTION_DUMP_AUDIO))
                Mockito.verify(pending2, Mockito.timeout(5_000)).finish()
                assertEquals(2, dir.calls)
                assertTrue(
                    real.listFiles { f -> f.isFile && f.name.startsWith("dump-") && f.name.endsWith(".wav") }!!
                        .isNotEmpty(),
                )
            } finally {
                real.deleteRecursively()
            }
        }
    }

    @Test
    fun `dump prune logs when an old dump cannot be deleted`() {
        WakeWordServiceHarness().use { h ->
            val real = Files.createTempDirectory("wws-scripted-delete").toFile()
            val dir = ScriptedDir(real)
            h.filesDirOverride = dir
            h.recordSetup = { it.feed.pushPcm(2560) }
            try {
                h.create()
                if (!BuildConfig.DEBUG) {
                    assertTrue(h.receivers.isEmpty())
                    return@use
                }
                val stuck = File(real, "dump-000000000001.wav").apply { mkdirs() }
                File(stuck, "child").writeBytes(ByteArray(2))
                val fakes = (1..6).map { i ->
                    val name = "dump-00000000000" + i + ".wav"
                    NamedFile(File(real, name).path, name)
                }
                dir.respond = { call ->
                    if (call == 1) emptyArray() else fakes.toTypedArray()
                }
                val spy = Mockito.spy(h.receivers[0].receiver)
                val pending = Mockito.mock(BroadcastReceiver.PendingResult::class.java)
                Mockito.doReturn(pending).`when`(spy).goAsync()
                h.start()
                awaitUntil("lectura en el anillo") {
                    h.recordControls.single().feed.processed(1)
                }
                spy.onReceive(h.service, h.intent(WakeWordService.ACTION_DUMP_AUDIO))
                Mockito.verify(pending, Mockito.timeout(5_000)).finish()
                assertTrue(stuck.isDirectory)
                assertTrue(File(stuck, "child").isFile)
            } finally {
                real.deleteRecursively()
            }
        }
    }


    private class NamedFile(
        path: String,
        private val leaf: String,
    ) : File(path) {
        override fun getName(): String = leaf
        override fun isFile(): Boolean = true
    }

    private class ScriptedDir(real: File) : File(real.path) {
        var calls = 0
        var respond: (Int) -> Array<File>? = { null }
        override fun listFiles(filter: java.io.FileFilter?): Array<File>? {
            calls++
            return respond(calls)
        }
    }

}
