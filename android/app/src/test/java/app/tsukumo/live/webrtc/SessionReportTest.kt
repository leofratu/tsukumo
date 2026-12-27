package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class SessionReportTest {
    @Test
    fun `the report keeps the last value written for a key`() {
        val report = SessionReport()
        report.put("max_seconds", 120)
        report.put("max_seconds", 240)
        assertEquals(240, report.optInt("max_seconds"))
    }

    @Test
    fun `a null value removes the key like jsonobject does`() {
        val report = SessionReport()
        report.put("session_id", "int_1")
        report.put("session_id", null)
        assertEquals(0, report.optInt("session_id"))
    }

    @Test
    fun `concurrent writes never lose a count`() {
        val report = SessionReport()
        val threads = 8
        val perThread = 500
        val start = CountDownLatch(1)
        val workers = (1..threads).map {
            Thread {
                start.await()
                repeat(perThread) { report.incrementInt("renewal_count") }
            }
        }
        val failure = AtomicReference<Throwable?>()
        workers.forEach { worker ->
            worker.setUncaughtExceptionHandler { _, error -> failure.set(error) }
            worker.start()
        }
        start.countDown()
        workers.forEach { it.join(TimeUnit.SECONDS.toMillis(5)) }
        assertEquals(null, failure.get())
        assertEquals(threads * perThread, report.optInt("renewal_count"))
    }

    @Test
    fun `events are counted by type and function calls and results separately`() {
        val stats = SessionEventStats()
        stats.onEvent("interaction.connected")
        stats.onEvent("interaction.connected")
        stats.onEvent("function_call")
        stats.onFunctionCallReceived()
        stats.onFunctionResultSent()
        val json = stats.counts()
        assertEquals(2, json["interaction.connected"])
        assertEquals(1, json["function_call"])
        assertFalse(json.containsKey(""))
        assertEquals(1, stats.functionCallsReceived())
        assertEquals(1, stats.functionResultsSent())
    }

    @Test
    fun `rtp audio counters only add audio streams`() {
        val counters = rtpAudioCounters(
            listOf(
                mapOf(
                    "type" to "outbound-rtp",
                    "kind" to "audio",
                    "packetsSent" to 10,
                    "bytesSent" to 900.0,
                ),
                mapOf(
                    "type" to "outbound-rtp",
                    "kind" to "video",
                    "packetsSent" to 99,
                    "bytesSent" to 9999,
                ),
                mapOf(
                    "type" to "inbound-rtp",
                    "mediaType" to "audio",
                    "packetsReceived" to 7,
                    "bytesReceived" to 700,
                ),
            ),
        )
        assertEquals(10L, counters.packetsSent)
        assertEquals(900L, counters.bytesSent)
        assertEquals(7L, counters.packetsReceived)
        assertEquals(700L, counters.bytesReceived)
    }

    @Test
    fun `blank events are ignored and not addressed tools are counted`() {
        val stats = SessionEventStats()
        stats.onEvent("")
        stats.onEvent("   ")
        stats.onNotAddressedToolReceived()
        stats.onNotAddressedToolReceived()
        assertTrue(stats.counts().isEmpty())
        assertEquals(2, stats.notAddressedToolsReceived())
    }

    @Test
    fun `rtp counters ignore malformed stats and default missing numbers to zero`() {
        val counters = rtpAudioCounters(
            listOf(
                mapOf("kind" to "audio", "packetsSent" to 5),
                mapOf("type" to "outbound-rtp", "packetsSent" to 5),
                mapOf("type" to "outbound-rtp", "kind" to "audio", "packetsSent" to "bad"),
                mapOf("type" to "candidate-pair", "kind" to "audio"),
                mapOf("type" to "inbound-rtp", "kind" to "audio", "packetsReceived" to 3),
            ),
        )
        assertEquals(0L, counters.packetsSent)
        assertEquals(0L, counters.bytesSent)
        assertEquals(3L, counters.packetsReceived)
        assertEquals(0L, counters.bytesReceived)
    }
}
