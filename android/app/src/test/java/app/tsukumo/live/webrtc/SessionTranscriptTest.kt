package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SessionTranscriptTest {
    private val tempDirs = mutableListOf<File>()

    private fun tempDir(): File = Files.createTempDirectory("transcript").toFile().also {
        tempDirs += it
    }

    private fun cleanup() {
        tempDirs.forEach { runCatching { it.deleteRecursively() } }
        tempDirs.clear()
    }

    private fun readLines(file: File): List<String> =
        if (!file.exists()) emptyList() else file.readLines().filter { it.isNotBlank() }

    @Test
    fun `wall clock names the file and the monotonic clock sets t_ms`() {
        try {
            val dir = tempDir()
            var elapsed = 50_000L
            val transcript = SessionTranscript(
                dir = dir,
                startedAtMs = 1_797_866_962_657L,
                clock = { elapsed },
            )
            transcript.event("interaction.connected", null, null, null)
            elapsed = 51_200L
            transcript.event("output.transcript.text", "user", null, """{"text":"hola"}""")
            transcript.close("idle")

            val lines = readLines(File(dir, "1797866962657.jsonl"))
            assertEquals(3, lines.size)
            assertTrue(lines[0].startsWith("""{"t_ms":0,"type":"interaction.connected""""))
            assertTrue(lines[1].startsWith("""{"t_ms":1200,"type":"output.transcript.text""""))
        } finally {
            cleanup()
        }
    }

    @Test
    fun `a debug session writes one jsonl line per event with the fields it has`() {
        try {
            val dir = tempDir()
            var now = 9_000L
            val transcript = SessionTranscript(
                dir = dir,
                startedAtMs = 9_000L,
                clock = { now },
            )
            now = 10_000L
            transcript.event(
                type = "output.transcript.text",
                source = "user",
                streamId = null,
                raw = """{"event_type":"output.transcript.text","text":"hola"}""",
            )
            now = 10_450L
            transcript.event(
                type = "output.audio.start",
                source = null,
                streamId = "out_0",
                raw = null,
            )
            transcript.close("idle")

            val lines = readLines(File(dir, "9000.jsonl"))
            assertEquals(3, lines.size)
            assertTrue(lines[0].startsWith("""{"t_ms":1000,"type":"output.transcript.text""""))
            assertTrue(lines[0].contains(""""source":"user""""))
            assertFalse(lines[0].contains("stream_id"))
            assertTrue(lines[0].contains(""""event":""""))
            assertTrue(lines[1].contains(""""type":"output.audio.start""""))
            assertTrue(lines[1].contains(""""stream_id":"out_0""""))
            assertTrue(lines[2].contains(""""type":"close""""))
            assertTrue(lines[2].contains(""""reason":"idle""""))
        } finally {
            cleanup()
        }
    }

    @Test
    fun `function call and result keep name arguments and error flag`() {
        try {
            val dir = tempDir()
            val transcript = SessionTranscript(
                dir = dir,
                startedAtMs = 5L,
                clock = { 5L },
            )
            transcript.functionCall("luz", """{"area":"living"}""")
            transcript.functionResult("luz", isError = false, result = "listo")
            transcript.close("goodbye")

            val lines = readLines(File(dir, "5.jsonl"))
            assertTrue(lines[0].contains(""""type":"function_call""""))
            assertTrue(lines[0].contains(""""name":"luz""""))
            assertTrue(lines[0].contains("arguments"))
            assertTrue(lines[0].contains("area"))
            assertTrue(lines[1].contains(""""type":"function_result""""))
            assertTrue(lines[1].contains(""""is_error":false"""))
            assertTrue(lines[1].contains(""""result":"listo""""))
        } finally {
            cleanup()
        }
    }

    @Test
    fun `a disabled session does not create anything`() {
        try {
            val dir = File(tempDir(), "transcripts")
            val transcript = SessionTranscript(dir = null, startedAtMs = 1L, clock = { 1L })
            transcript.event("output.interrupted", null, null, "{}")
            transcript.close("idle")
            assertFalse(dir.exists())
        } finally {
            cleanup()
        }
    }

    @Test
    fun `the oldest files are pruned so only thirty remain`() {
        try {
            val dir = tempDir()
            dir.mkdirs()
            for (i in 1..35) {
                File(dir, "$i.jsonl").writeText("viejo\n")
            }
            val transcript = SessionTranscript(
                dir = dir,
                startedAtMs = 100L,
                clock = { 100L },
            )
            transcript.event("interaction.connected", null, null, null)
            transcript.close("idle")

            val files = dir.listFiles { f -> f.name.endsWith(".jsonl") }!!.map { it.name }
            assertEquals(SessionTranscript.MAX_FILES, files.size)
            assertTrue(files.contains("100.jsonl"))
            assertFalse(files.contains("1.jsonl"))
            assertTrue(files.contains("35.jsonl"))
        } finally {
            cleanup()
        }
    }

    @Test
    fun `a huge event never writes more than four kibibytes on one line`() {
        try {
            val dir = tempDir()
            val transcript = SessionTranscript(
                dir = dir,
                startedAtMs = 7L,
                clock = { 7L },
            )
            val huge = "\"".repeat(50_000)
            transcript.event("output.transcript.delta", "model", "out_0", huge)
            transcript.close("idle")

            val lines = readLines(File(dir, "7.jsonl"))
            assertTrue(lines.isNotEmpty())
            for (line in lines) {
                assertTrue(line.toByteArray(Charsets.UTF_8).size <= SessionTranscript.MAX_LINE_BYTES)
            }
        } finally {
            cleanup()
        }
    }

    @Test
    fun `a disk failure never escapes and the session keeps running`() {
        try {
            val notADirectory = File(tempDir(), "archivo")
            notADirectory.writeText("no soy carpeta")
            val transcript = SessionTranscript(
                dir = File(notADirectory, "transcripts"),
                startedAtMs = 3L,
                clock = { 3L },
            )
            transcript.event("output.audio.stop", null, "out_0", "{}")
            transcript.functionResult("luz", true, "fallo")
            transcript.close("idle")
            transcript.event("output.interrupted", null, null, null)
        } finally {
            cleanup()
        }
    }

    @Test
    fun `events after close are ignored instead of rejected`() {
        try {
            val dir = tempDir()
            val transcript = SessionTranscript(dir = dir, startedAtMs = 9L, clock = { 9L })
            transcript.event("interaction.connected", null, null, null)
            transcript.close("idle")
            transcript.event("output.audio.start", null, "out_0", null)

            val lines = readLines(File(dir, "9.jsonl"))
            assertEquals(2, lines.size)
        } finally {
            cleanup()
        }
    }

    @Test
    fun `blank types are ignored and close is idempotent`() {
        try {
            val dir = tempDir()
            val transcript = SessionTranscript(dir = dir, startedAtMs = 11L, clock = { 11L })
            transcript.event("   ", "user", "out", "{}")
            transcript.event("interaction.connected", "   ", "  ", null)
            transcript.close("idle")
            transcript.close("again")
            val lines = readLines(File(dir, "11.jsonl"))
            assertEquals(2, lines.size)
            assertTrue(lines[0].startsWith("""{"t_ms":0,"type":"interaction.connected"}"""))
            assertEquals("""{"t_ms":0,"type":"close","reason":"idle"}""", lines[1])
        } finally {
            cleanup()
        }
    }

    @Test
    fun `boolean results render both values and a zero line budget falls back to type`() {
        try {
            val dir = tempDir()
            val transcript = SessionTranscript(dir = dir, startedAtMs = 12L, clock = { 12L })
            transcript.functionResult("a", isError = true, result = "x")
            transcript.functionResult("b", isError = false, result = "y")
            transcript.close("idle")
            val lines = readLines(File(dir, "12.jsonl"))
            assertTrue(lines[0].contains(""""is_error":true"""))
            assertTrue(lines[1].contains(""""is_error":false"""))

            val tinyDir = tempDir()
            val tiny = SessionTranscript(
                dir = tinyDir,
                startedAtMs = 13L,
                clock = { 13L },
                maxLineBytes = 0,
            )
            tiny.event("output.transcript.delta", null, null, "muchisimo texto")
            tiny.close("idle")
            val tinyLines = readLines(File(tinyDir, "13.jsonl"))
            assertEquals(2, tinyLines.size)
            assertTrue(tinyLines.all { it == """{"t_ms":0,"type":""}""" })
        } finally {
            cleanup()
        }
    }

    @Test
    fun `prune ignores directories and malformed names and tolerates deletion failures`() {
        try {
            val dir = tempDir()
            dir.mkdirs()
            File(dir, "good.txt").writeText("ignore")
            File(dir, "not-a-number.jsonl").writeText("old")
            val sub = File(dir, "99.jsonl")
            sub.mkdirs()
            File(sub, "keep.txt").writeText("keep")
            for (i in 1..3) File(dir, "$i.jsonl").writeText("old")
            val transcript = SessionTranscript(
                dir = dir,
                startedAtMs = 200L,
                clock = { 200L },
                maxFiles = 2,
            )
            transcript.event("interaction.connected", null, null, null)
            transcript.close("idle")
            val names = dir.list()!!.toSet()
            assertTrue(names.contains("good.txt"))
            assertFalse(names.contains("not-a-number.jsonl"))
            assertTrue(names.contains("99.jsonl"))
            assertTrue(names.contains("200.jsonl"))
        } finally {
            cleanup()
        }
    }
}
