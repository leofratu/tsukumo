package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.webrtc.IceCandidate
import org.webrtc.PeerConnection
import java.util.concurrent.CountDownLatch

class WebrtcSdpAndPolicyEdgeTest {
    @Test
    fun `sdp validator covers malformed hosts and ipv6 edge cases`() {
        val usable = listOf(
            "candidate:1 1 udp 1 127.a.1.1 9 typ host",
            "candidate:1 1 udp 1 169.x.1.1 9 typ host",
            "candidate:1 1 udp 1 169.255.1.1 9 typ host",
            "candidate:1 1 udp 1 . 9 typ host",
            "candidate:1 1 udp 1 .... 9 typ host",
            "candidate:1 1 udp 1 a.b.c.d 9 typ host",
            "candidate:1 1 udp 1 1.2.3.a 9 typ host",
            "candidate:1 1 udp 1 1:2:3:4:5:6:1.2.3.4 9 typ host",
            "candidate:1 1 udp 1 0000::1 9 typ host",
        )
        for (line in usable) {
            assertEquals(line, 1, count(line))
        }
        val invalid = listOf(
            "candidate:1 1 udp 1 169.254.0.1 9 typ host",
            "candidate:1 1 udp 1 127.254.1.1 9 typ host",
            "candidate:1 1 udp 1 .1.1.1 9 typ host",
            "candidate:1 1 udp 1 1.2.3. 9 typ host",
            "candidate:1 1 udp 1 1..2.3 9 typ host",
            "candidate:1 1 udp 1 1.2.3.4.5 9 typ host",
            "candidate:1 1 udp 1 ::ffff:192.168.1. 9 typ host",
            "candidate:1 1 udp 1 1:2:3:4:5:6:7:1.2.3.4 9 typ host",
            "candidate:1 1 udp 1 1:2:3:4:5:6:1.2.3 9 typ host",
            "candidate:1 1 udp 1 :1 9 typ host",
            "candidate:1 1 udp 1 1: 9 typ host",
            "candidate:1 1 udp 1 1::2::3 9 typ host",
            "candidate:1 1 udp 1 00000::1 9 typ host",
            "candidate:1 1 udp 1 1:2:3:4:5:6:7:8:: 9 typ host",
            "candidate:1 1 udp 1 1:2:3:4:5:6:7:8:9:10 9 typ host",
            "candidate:1 1 udp 1 1:2:3:4:5:6:7::8:9 9 typ host",
        )
        for (line in invalid) {
            assertEquals(line, 0, count(line))
        }
        assertEquals(1, count("candidate:1 1 udp 1 10.0.0.1 9 typ host"))
        val unknownMedia = "m=audio 9 UDP a=sendrecv\nm=unknown 9 x\na=sendrecv\na=inactive\na=candidate:1 1 udp 1 10.0.0.1 9 typ host"
        assertTrue(SdpOfferValidator.inspect(unknownMedia).hasUsableIceCandidate)
    }

    private fun count(line: String): Int =
        SdpOfferValidator.inspect(offer(line)).usableCandidateCount

    private fun offer(line: String): String =
        "m=audio 9 UDP/TLS/RTP/SAVPF 111\na=sendrecv\na=$line\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel"

    @Test
    fun `stub url covers null host path and ipv4 variants`() {
        for (raw in listOf(
            "http:///x",
            "http://user@127.0.0.1",
            "http://127.0.0.1:99999",
            "http://[::1]:99999",
            "http://localhost:0",
            "http://localhost:-1",
            "http://127.0.0.1:65535/a",
            "http://[0:0:0:0:0:0:0:1]:9/x",
            "HTTP://LOCALHOST:8765/%20",
            "http://127.0.0.1:8765//",
        )) {
            runCatching { StubUrlPolicy.normalize(raw, textoEs) }
        }
        assertTrue(StubUrlPolicy.isLoopbackOrRfc1918("localhost"))
        assertFalse(StubUrlPolicy.isLoopbackOrRfc1918("LOCALHOST.EXAMPLE"))
        assertFalse(StubUrlPolicy.isLoopbackOrRfc1918("127.0.0.999"))
        assertFalse(StubUrlPolicy.isLoopbackOrRfc1918("127.0.0.1.2"))
        assertFalse(StubUrlPolicy.isLoopbackOrRfc1918("10.0.0"))
        assertFalse(StubUrlPolicy.isLoopbackOrRfc1918("10.0.0.256"))
        assertFalse(StubUrlPolicy.isLoopbackOrRfc1918("10.0.0.a"))
        assertTrue(StubUrlPolicy.isLoopbackOrRfc1918("10.0.0.1"))
        assertTrue(StubUrlPolicy.isLoopbackOrRfc1918("172.16.0.1"))
        assertTrue(StubUrlPolicy.isLoopbackOrRfc1918("192.168.1.1"))
        val e = assertThrows(IllegalArgumentException::class.java) {
            StubUrlPolicy.normalize("http://127.0.0.1:8765?q=1", textoEs)
        }
        assertTrue(e.message!!.contains("query"))
        val e2 = assertThrows(IllegalArgumentException::class.java) {
            StubUrlPolicy.normalize("http://10.0.0.999", textoEs)
        }
        assertTrue(e2.message!!.contains("host"))
    }

    @Test
    fun `silence skipper handles negative frame and tiny inputs`() {
        assertThrows(IllegalArgumentException::class.java) { RingSilenceSkipper(16_000, -1, ByteArray(0)) }
        assertThrows(IllegalArgumentException::class.java) { RingSilenceSkipper(-16_000, 1, ByteArray(0)) }
        val skipper = RingSilenceSkipper(16_000, 10, ByteArray(0), ByteArray(321))
        assertFalse(skipper.enabled)
        assertTrue(skipper.rmsDb(ByteArray(3)).isFinite())
        assertEquals(RingSilenceSkipper.MIN_DBFS, skipper.rmsDb(ByteArray(1)), 0.0)
        val onlyOneFrame = ByteArray(320)
        val threshold = RingSilenceSkipper(16_000, 10, onlyOneFrame + onlyOneFrame)
        assertFalse(threshold.enabled)
    }

    @Test
    fun `local sdp covers missing media empty candidate and ufrag fallbacks`() {
        assertEquals("", LocalSdpAssembler.withCandidates("", emptyList()))
        val sdp = "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"
        val blank = IceCandidate("0", 0, "   ")
        val noUfrag = IceCandidate("0", 0, "candidate:1 1 udp 1 10.0.0.1 9 typ host")
        val emptyBody = IceCandidate("0", 0, "a=")
        val onlyCandidate = IceCandidate("0", 0, "a=candidate:2 1 udp 1 10.0.0.2 9 typ host")
        val negativeIndex = IceCandidate("0", -1, "candidate:3 1 udp 1 10.0.0.3 9 typ host")
        val merged = LocalSdpAssembler.withCandidates(
            sdp,
            listOf(blank, noUfrag, emptyBody, onlyCandidate, negativeIndex),
        )
        assertTrue(merged.contains("10.0.0.1"))
        assertTrue(merged.contains("10.0.0.2"))
        assertFalse(merged.contains("10.0.0.3"))
        val alreadyCandidate = "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n" +
            "a=candidate:2 1 udp 1 10.0.0.2 9 typ host\r\n"
        assertEquals(1, LocalSdpAssembler.withCandidates(alreadyCandidate, listOf(onlyCandidate)).split("a=candidate:").size - 1)
        val withCrOnly = "m=audio 9 UDP/TLS/RTP/SAVPF 111\ra=ice-ufrag:aaaa\r"
        val crMerged = LocalSdpAssembler.withCandidates(
            withCrOnly,
            listOf(IceCandidate("0", 0, "candidate:4 1 udp 1 10.0.0.4 9 typ host")),
        )
        assertTrue(crMerged.contains("10.0.0.4"))
        val videoSectionUfrag = "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n" +
            "m=video 9 UDP/TLS/RTP/SAVPF 96\r\na=ice-ufrag:video-ufrag\r\n"
        val videoCand = IceCandidate("0", 1, "candidate:5 1 udp 1 10.0.0.5 9 typ host")
        val videoMerged = LocalSdpAssembler.withCandidates(videoSectionUfrag, listOf(videoCand))
        assertTrue(videoMerged.contains("10.0.0.5"))
        val missingUfrag = "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\n"
        val missingMerged = LocalSdpAssembler.withCandidates(
            missingUfrag,
            listOf(IceCandidate("0", 1, "candidate:6 1 udp 1 10.0.0.6 9 typ host ufrag x")),
        )
        assertTrue(missingMerged.contains("10.0.0.6"))
        val badFamily = IceCandidate("0", 0, "candidate:7 1 udp 1 10.0.0.7 9 typ host")
        assertTrue(LocalSdpAssembler.withCandidates("v=0\r\n", listOf(badFamily)).contains("end-of-candidates"))
    }

    @Test
    fun `session renewal handles closed restart and short network retry`() {
        var now = 0L
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val expired = mutableListOf<String>()
        var outcome: RenewOutcome = RenewOutcome.Network
        var controller: SessionRenewal? = null
        controller = SessionRenewal(
            renewable = true,
            initialCapSeconds = 120,
            clockMs = { now },
            schedule = { delayMs, task -> scheduled += (now + delayMs) to task },
            dispatchNetwork = { it() },
            renew = { outcome },
            onExtended = { controller?.onClosed() },
            onExpired = { expired += it },
        )
        controller.start()
        controller.start()
        now = 119_000
        while (true) {
            val due = scheduled.filter { it.first <= now }.minByOrNull { it.first } ?: break
            scheduled.remove(due)
            now = maxOf(now, due.first)
            due.second()
        }
        assertTrue(expired.isEmpty())
        controller.onClosed()
        controller.start()
        assertTrue(expired.isEmpty())

        val scheduled2 = mutableListOf<Pair<Long, () -> Unit>>()
        var calls = 0
        var networkTask2: (() -> Unit)? = null
        var c2: SessionRenewal? = null
        now = 0
        c2 = SessionRenewal(
            renewable = true,
            initialCapSeconds = 120,
            clockMs = { now },
            schedule = { delayMs, task -> scheduled2 += (now + delayMs) to task },
            dispatchNetwork = { networkTask2 = it },
            renew = {
                calls++
                if (calls == 1) RenewOutcome.Extended(240) else RenewOutcome.Unsupported
            },
            onExtended = { c2?.onClosed() },
            onExpired = {},
        )
        now = 0
        c2.start()
        now = 60_000
        while (scheduled2.any { it.first <= now }) {
            val due = scheduled2.filter { it.first <= now }.minByOrNull { it.first }!!
            scheduled2.remove(due)
            now = maxOf(now, due.first)
            due.second()
        }
        assertEquals(0, calls)
        networkTask2?.invoke()
        assertEquals(1, calls)
        c2.onClosed()
        c2.start()
    }

    @Test
    fun `session renewal ignores a tick while renewing and at deadline`() {
        var now = 0L
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        var networkTask: (() -> Unit)? = null
        var renews = 0
        val controller = SessionRenewal(
            renewable = true,
            initialCapSeconds = 120,
            clockMs = { now },
            schedule = { delayMs, task -> scheduled += (now + delayMs) to task },
            dispatchNetwork = { networkTask = it },
            renew = {
                renews++
                RenewOutcome.Extended(240)
            },
            onExtended = {},
            onExpired = {},
        )
        controller.start()
        now = 60_000
        val tick = scheduled.filter { it.first <= now }.minByOrNull { it.first }!!
        scheduled.remove(tick)
        now = 60_000
        tick.second()
        assertEquals(0, renews)
        tick.second()
        assertEquals(0, renews)
        networkTask?.invoke()
        assertEquals(1, renews)
        controller.onClosed()
    }
}
