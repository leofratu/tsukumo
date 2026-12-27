package app.tsukumo.live.webrtc

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SessionTranscriptGapTest {
    @Test
    fun `close survives an interrupt and a rejected enqueue after shutdown is swallowed`() {
        val dir = Files.createTempDirectory("transcript-gap").toFile()
        try {
            val transcript = SessionTranscript(
                dir = dir,
                startedAtMs = 77L,
                clock = { 77L },
            )
            transcript.event("interaction.connected", null, null, null)
            Thread.currentThread().interrupt()
            transcript.close("idle")
            Thread.interrupted()

            val enqueue = SessionTranscript::class.java.getDeclaredMethod(
                "enqueue",
                Map::class.java,
            )
            enqueue.isAccessible = true
            enqueue.invoke(transcript, mapOf("type" to "late"))

            val prune = SessionTranscript::class.java.getDeclaredMethod(
                "prune",
                File::class.java,
            )
            prune.isAccessible = true
            val deadline = System.currentTimeMillis() + 2_000
            while (!File(dir, "77.jsonl").exists() && System.currentTimeMillis() < deadline) Thread.sleep(10)
            prune.invoke(transcript, File(dir, "missing"))
            assertTrue(File(dir, "77.jsonl").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a directory that cannot be created disables the writer without escaping`() {
        val parent = Files.createTempDirectory("transcript-blocked").toFile()
        try {
            val blocked = File(parent, "blocked")
            blocked.writeText("x")
            val transcript = SessionTranscript(dir = blocked, startedAtMs = 5L, clock = { 5L })
            transcript.event("first", null, null, null)
            transcript.close("done")
            assertTrue(blocked.isFile)
            assertFalse(File(parent, "5.jsonl").exists())
        } finally {
            parent.deleteRecursively()
        }
    }

    @Test
    fun `a disabled writer ignores direct line writes and batched writes`() {
        val transcript = SessionTranscript(dir = null, startedAtMs = 5L, clock = { 5L })
        val writeLine = SessionTranscript::class.java.getDeclaredMethod(
            "writeLine",
            Map::class.java,
            java.lang.Long.TYPE,
        )
        writeLine.isAccessible = true
        writeLine.invoke(transcript, mapOf("type" to "x"), 0L)
        val buildLine = SessionTranscript::class.java.getDeclaredMethod(
            "buildLine",
            Map::class.java,
            java.lang.Long.TYPE,
        )
        buildLine.isAccessible = true
        val dir = Files.createTempDirectory("transcript-line").toFile()
        try {
            val tiny = SessionTranscript(
                dir = dir,
                startedAtMs = 6L,
                clock = { 6L },
                maxLineBytes = 12,
            )
            val line = buildLine.invoke(tiny, mapOf("type" to "x", "flag" to true), 1L) as String
            assertTrue(line.startsWith("{\"t_ms\":1"))
            transcript.close("done")
            tiny.close("done")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a line made only of booleans shrinks to the type fallback`() {
        val dir = Files.createTempDirectory("transcript-bool").toFile()
        try {
            val transcript = SessionTranscript(
                dir = dir,
                startedAtMs = 7L,
                clock = { 7L },
                maxLineBytes = 12,
            )
            val buildLine = SessionTranscript::class.java.getDeclaredMethod(
                "buildLine",
                Map::class.java,
                java.lang.Long.TYPE,
            )
            buildLine.isAccessible = true
            val line = buildLine.invoke(transcript, mapOf("flag" to false), 1L) as String
            assertTrue(line.contains("\"type\":\"event\""))
            transcript.close("done")
        } finally {
            dir.deleteRecursively()
        }
    }
}
