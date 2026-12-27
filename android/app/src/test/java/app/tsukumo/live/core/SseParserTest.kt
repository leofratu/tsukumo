package app.tsukumo.live.core

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class SseParserTest {
    @Test
    fun `the parser reads events and heartbeats and ignores replay fields`() {
        val parser = SseParser()
        assertEquals(SseItem.Heartbeat, parser.push(": heartbeat"))
        assertNull(parser.push(": other"))
        assertNull(parser.push("id: 42"))
        assertNull(parser.push("retry: 1000"))
        assertNull(parser.push("event: camera.on"))
        assertNull(parser.push("data: {\"type\":\"camera.on\"}"))
        val item = parser.push("")
        val event = (item as SseItem.Event).event
        assertEquals(LiveEvent.CAMERA_ON, event.name)
        assertEquals("{\"type\":\"camera.on\"}", event.data)

        assertNull(parser.push("data: one"))
        assertNull(parser.push("data: two"))
        val multiline = (parser.push("\r") as SseItem.Event).event
        assertEquals("message", multiline.name)
        assertEquals("one\ntwo", multiline.data)
        assertThrows(IOException::class.java) {
            parser.push("x".repeat(SseParser.MAX_LINE_CHARS + 1))
        }
    }

    @Test
    fun `an sse line stops at the parser limit before the newline`() {
        val payload = "x".repeat(SseParser.MAX_LINE_CHARS + 1).toByteArray(Charsets.UTF_8)
        val source = HttpLineSource(IdleConnection(), ByteArrayInputStream(payload))
        val error = assertThrows(IOException::class.java) { source.readLine() }
        assertEquals("sse line", error.message)
        val exact = "y".repeat(SseParser.MAX_LINE_CHARS) + "\n"
        val bounded = HttpLineSource(IdleConnection(), ByteArrayInputStream(exact.toByteArray(Charsets.UTF_8)))
        assertEquals("y".repeat(SseParser.MAX_LINE_CHARS), bounded.readLine())
    }

    @Test
    fun `a carriage return ends an sse line`() {
        val split = HttpLineSource(
            IdleConnection(),
            ByteArrayInputStream("event: ping\rdata: hi\r\n\n".toByteArray(Charsets.UTF_8)),
        )
        assertEquals("event: ping", split.readLine())
        assertEquals("data: hi", split.readLine())
        assertEquals("", split.readLine())
        assertNull(split.readLine())

        val ending = HttpLineSource(
            IdleConnection(),
            ByteArrayInputStream("ping\r".toByteArray(Charsets.UTF_8)),
        )
        assertEquals("ping", ending.readLine())
        assertNull(ending.readLine())

        val paired = HttpLineSource(
            IdleConnection(),
            ByteArrayInputStream("a\r\nb\n".toByteArray(Charsets.UTF_8)),
        )
        assertEquals("a", paired.readLine())
        assertEquals("b", paired.readLine())
        assertNull(paired.readLine())
    }

    @Test
    fun `a bare carriage return returns the line without reading ahead`() {
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val body = PayloadThenBlock(
            "data: x\r".toByteArray(Charsets.UTF_8),
            blocked,
            release,
        )
        val source = HttpLineSource(IdleConnection(body), body)
        val line = AtomicReference<String?>(null)
        val failure = AtomicReference<Throwable?>(null)
        val reader = Thread {
            try {
                line.set(source.readLine())
            } catch (error: Throwable) {
                failure.set(error)
            }
        }
        reader.isDaemon = true
        reader.start()
        try {
            reader.join(500)
            assertFalse("read past the carriage return", reader.isAlive)
            assertNull(failure.get())
            assertEquals("data: x", line.get())
            assertEquals(1L, blocked.count)
        } finally {
            release.countDown()
            reader.join(1_000)
        }
    }

    @Test
    fun `sse parser ignores blank lines without data and handles colonless data`() {
        val parser = SseParser(maxLineChars = 20)
        assertNull(parser.push(""))
        assertNull(parser.push("data"))
        assertEquals(SseItem.Event(SseEvent("message", "")), parser.push(""))
        assertNull(parser.push(":"))
        assertNull(parser.push("data:1234567890"))
        assertThrows(java.io.IOException::class.java) { parser.push("data: 1234567890") }
        assertThrows(java.io.IOException::class.java) { parser.push("x".repeat(21)) }
    }

    private class IdleConnection(
        private val body: InputStream? = null,
    ) : HttpURLConnection(URL("https://127.0.0.1/")) {
        override fun disconnect() {
            body?.close()
        }

        override fun usingProxy(): Boolean = false

        override fun connect() = Unit
    }

    /**
     * Delivers [payload] and then blocks. [read] of a whole buffer returns
     * only the bytes still queued, so a decoder can see the CR before the
     * stream stalls.
     */

    private class PayloadThenBlock(
        private val payload: ByteArray,
        private val blocked: CountDownLatch,
        private val release: CountDownLatch,
    ) : InputStream() {
        private var index = 0

        override fun read(): Int {
            if (index >= payload.size) return waitForMore()
            return payload[index++].toInt() and 0xff
        }

        override fun read(buffer: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (index >= payload.size) return waitForMore()
            val count = minOf(len, payload.size - index)
            payload.copyInto(buffer, off, index, index + count)
            index += count
            return count
        }

        private fun waitForMore(): Int {
            blocked.countDown()
            release.await(2, TimeUnit.SECONDS)
            return -1
        }
    }
}
