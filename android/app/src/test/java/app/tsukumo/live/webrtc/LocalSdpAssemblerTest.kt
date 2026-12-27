package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.webrtc.IceCandidate
import org.webrtc.NativePeerConnectionFactory
import org.webrtc.PeerConnection
import org.webrtc.SessionDescription
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class LocalSdpAssemblerTest {
    @Test
    fun insertsHostCandidateIntoItsMediaSection() {
        val sdp = """
            v=0
            o=- 0 0 IN IP4 127.0.0.1
            s=-
            t=0 0
            a=group:BUNDLE 0 1
            m=audio 9 UDP/TLS/RTP/SAVPF 111
            a=ice-ufrag:aaaa
            a=mid:0
            a=sendrecv
            m=video 9 UDP/TLS/RTP/SAVPF 96
            a=ice-ufrag:aaaa
            a=mid:1
            a=sendonly
        """.trimIndent().replace("\n", "\r\n") + "\r\n"
        val host = IceCandidate(
            "0",
            0,
            "candidate:1 1 udp 2122260223 192.168.1.20 51234 typ host generation 0 ufrag aaaa",
        )
        val stale = IceCandidate(
            "0",
            0,
            "candidate:9 1 udp 2122260223 10.0.0.8 9 typ host generation 0 ufrag bbbb",
        )

        val merged = LocalSdpAssembler.withCandidates(sdp, listOf(host, stale))
        val lines = merged.split(Regex("\r\n|\n")).map { it.trim() }
        val audioAt = lines.indexOf("m=audio 9 UDP/TLS/RTP/SAVPF 111")
        val videoAt = lines.indexOf("m=video 9 UDP/TLS/RTP/SAVPF 96")
        val candidateAt = lines.indexOfFirst { it.startsWith("a=candidate:") }

        assertTrue(candidateAt in (audioAt + 1) until videoAt)
        assertTrue(lines[candidateAt].contains("192.168.1.20"))
        assertTrue(lines[candidateAt].contains("typ host"))
        assertFalse(merged.contains("ufrag bbbb"))
        assertTrue(merged.endsWith("\r\n"))
        assertEquals(1, lines.count { it.startsWith("a=candidate:") })
    }

    @Test
    fun doesNotDuplicateACandidateAlreadyPresent() {
        val sdp = "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=ice-ufrag:aaaa\r\n" +
            "a=candidate:1 1 udp 2122260223 192.168.1.20 51234 typ host ufrag aaaa\r\n"
        val host = IceCandidate(
            "0",
            0,
            "candidate:1 1 udp 2122260223 192.168.1.20 51234 typ host ufrag aaaa",
        )
        val merged = LocalSdpAssembler.withCandidates(sdp, listOf(host))
        val lines = merged.split(Regex("\r\n|\n")).map { it.trim() }.filter { it.isNotEmpty() }
        assertEquals(1, lines.count { it.startsWith("a=candidate:") })
        assertTrue(lines.contains("a=end-of-candidates"))
    }

    @Test
    fun keepsCandidateOrderInsideOneSection() {
        val merged = LocalSdpAssembler.withCandidates(
            twoSections(),
            listOf(
                cand(0, "192.168.1.21", port = 1),
                cand(0, "192.168.1.22", port = 2),
                cand(0, "192.168.1.23", port = 3),
            ),
        )
        val ips = mediaSection(merged, "audio")
            .filter { it.startsWith("a=candidate:") }
            .map { it.split(Regex("\\s+"))[4] }
        assertEquals(listOf("192.168.1.21", "192.168.1.22", "192.168.1.23"), ips)
    }

    @Test
    fun insertsTheSameCandidateLineIntoEachSection() {
        val line = "candidate:1 1 udp 2122260223 192.168.1.20 51234 typ host ufrag aaaa"
        val merged = LocalSdpAssembler.withCandidates(
            twoSections(),
            listOf(IceCandidate("0", 0, line), IceCandidate("1", 1, line)),
        )
        assertEquals(listOf("a=$line"), candidatesIn(merged, "audio"))
        assertEquals(listOf("a=$line"), candidatesIn(merged, "video"))
    }

    @Test
    fun putsBundleTagSectionCandidatesOnTheFirstMediaLine() {
        val merged = LocalSdpAssembler.withCandidates(
            twoSections(),
            listOf(cand(1, "192.168.1.30", port = 9)),
        )
        assertTrue(candidatesIn(merged, "video").any { it.contains("192.168.1.30") })
        assertTrue(candidatesIn(merged, "audio").any { it.contains("192.168.1.30") })
    }

    @Test
    fun dropsCandidateWhoseMLineIndexIsOutOfRange() {
        val merged = LocalSdpAssembler.withCandidates(
            twoSections(),
            listOf(
                IceCandidate(
                    "0",
                    9,
                    "candidate:9 1 udp 2122260223 192.168.1.40 9 typ host ufrag aaaa",
                ),
            ),
        )
        assertFalse(merged.contains("192.168.1.40"))
    }

    @Test
    fun filtersUfragAgainstTheDestinationSection() {
        val sdp = twoSections(audioUfrag = "aaaa", videoUfrag = "bbbb")
        val wrongSection = LocalSdpAssembler.withCandidates(
            sdp,
            listOf(cand(0, "192.168.1.50", ufrag = "bbbb")),
        )
        assertFalse(wrongSection.contains("192.168.1.50"))

        val videoOnly = LocalSdpAssembler.withCandidates(
            sdp,
            listOf(cand(1, "192.168.1.51", ufrag = "bbbb")),
        )
        assertTrue(candidatesIn(videoOnly, "video").any { it.contains("192.168.1.51") })
        assertFalse(candidatesIn(videoOnly, "audio").any { it.contains("192.168.1.51") })
    }

    @Test
    fun usernameFragmentMustMatchTheDestinationSection() {
        val sdp = twoSections(audioUfrag = "aaaa", videoUfrag = "bbbb")
        val matching = LocalSdpAssembler.withCandidates(
            sdp,
            listOf(candidateWithFragment(0, "192.168.1.60", "aaaa")),
        )
        assertTrue(matching.contains("192.168.1.60"))

        val otherSection = LocalSdpAssembler.withCandidates(
            sdp,
            listOf(candidateWithFragment(0, "192.168.1.61", "bbbb")),
        )
        assertFalse(otherSection.contains("192.168.1.61"))

        val absent = LocalSdpAssembler.withCandidates(
            sdp,
            listOf(
                IceCandidate(
                    "0",
                    0,
                    "candidate:1 1 udp 2122260223 192.168.1.70 9 typ host",
                ),
            ),
        )
        assertTrue(absent.contains("192.168.1.70"))
    }

    @Test
    fun addsEndOfCandidatesAndStripsTrickle() {
        val merged = LocalSdpAssembler.withCandidates(
            twoSections(),
            listOf(cand(0, "192.168.1.20")),
        )
        assertFalse(merged.contains("trickle"))
        val audio = mediaSection(merged, "audio")
        val video = mediaSection(merged, "video")
        assertTrue(audio.contains("a=end-of-candidates"))
        assertTrue(video.contains("a=end-of-candidates"))
        assertTrue(
            audio.indexOfFirst { it.startsWith("a=candidate:") } <
                audio.indexOf("a=end-of-candidates"),
        )
    }

    @Test
    fun keepsOtherIceOptionsWhenRemovingTrickle() {
        val sdp = twoSections().replace("a=ice-options:trickle", "a=ice-options:trickle ice2")
        val merged = LocalSdpAssembler.withCandidates(sdp, listOf(cand(0, "192.168.1.20")))
        assertTrue(merged.contains("a=ice-options:ice2"))
        assertFalse(merged.contains("trickle"))
    }

    @Test
    fun doesNotDuplicateAnExistingEndOfCandidates() {
        val sdp = "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=ice-ufrag:aaaa\r\n" +
            "a=end-of-candidates\r\n"
        val merged = LocalSdpAssembler.withCandidates(sdp, listOf(cand(0, "192.168.1.20")))
        val audio = mediaSection(merged, "audio")
        assertEquals(1, audio.count { it == "a=end-of-candidates" })
        assertTrue(
            audio.indexOfFirst { it.startsWith("a=candidate:") } <
                audio.indexOf("a=end-of-candidates"),
        )
    }

    @Test
    fun preservesLfNewlines() {
        val sdp = "m=audio 9 UDP/TLS/RTP/SAVPF 111\na=ice-ufrag:aaaa\na=ice-options:trickle\n"
        val merged = LocalSdpAssembler.withCandidates(sdp, listOf(cand(0, "192.168.1.20")))
        assertFalse(merged.contains("\r"))
        assertTrue(merged.endsWith("\n"))
        assertTrue(merged.contains("a=end-of-candidates\n"))
        assertFalse(merged.contains("trickle"))
    }

    @Test
    fun waitsForCandidatesThatArriveAfterGatheringCompletes() {
        val sdp = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=sendrecv\r\n"
        val reads = AtomicInteger(0)
        val first = cand(0, "192.168.1.20", port = 1)
        val second = cand(0, "192.168.1.21", port = 2)
        val startedNs = System.nanoTime()
        val merged = LocalSdpAssembler.awaitGatheredOffer(
            localDescription = { sdp },
            gatheringState = { PeerConnection.IceGatheringState.COMPLETE },
            offerSdp = sdp,
            gatheringComplete = CountDownLatch(0),
            timeoutMs = 1_000,
            candidates = {
                if (reads.incrementAndGet() < 3) listOf(first) else listOf(first, second)
            },
            isCancelled = { false },
        )
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)
        assertEquals(
            listOf("192.168.1.20", "192.168.1.21"),
            candidatesIn(merged, "audio").map { it.split(Regex("\\s+"))[4] },
        )
        assertTrue("salio a los $elapsedMs ms", elapsedMs >= 150)
    }

    @Test
    fun doesNotBusySpinWhenTheLatchIsAlreadyOpen() {
        val reads = AtomicInteger(0)
        val startedNs = System.nanoTime()
        LocalSdpAssembler.awaitGatheredOffer(
            localDescription = { "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n" },
            gatheringState = {
                reads.incrementAndGet()
                PeerConnection.IceGatheringState.GATHERING
            },
            offerSdp = "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n",
            gatheringComplete = CountDownLatch(0),
            timeoutMs = 200,
            candidates = {
                listOf(
                    IceCandidate("0", 0, "candidate:1 1 udp 1 0.0.0.0 9 typ host"),
                )
            },
            isCancelled = { false },
        )
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)
        assertTrue("giros=${reads.get()} en ${elapsedMs} ms", reads.get() < 80)
        assertTrue(elapsedMs >= 150)
    }

    @Test
    fun closeCancelsTheGatherWait() {
        val cancelled = AtomicBoolean(false)
        Thread {
            Thread.sleep(40)
            cancelled.set(true)
        }.start()
        val startedNs = System.nanoTime()
        LocalSdpAssembler.awaitGatheredOffer(
            localDescription = { "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n" },
            gatheringState = { PeerConnection.IceGatheringState.GATHERING },
            offerSdp = "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n",
            gatheringComplete = CountDownLatch(1),
            timeoutMs = 800,
            candidates = { emptyList() },
            isCancelled = { cancelled.get() },
        )
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)
        assertTrue("el cierre tardo $elapsedMs ms", elapsedMs < 350)
    }

    @Test
    fun `withCandidates handles empty no media missing newline and blank lines`() {
        assertEquals("", LocalSdpAssembler.withCandidates("", listOf(cand(0, "192.168.1.20"))))
        val noMedia = "v=0\r\na=ice-ufrag:aaaa\r\n"
        val noMediaMerged = LocalSdpAssembler.withCandidates(
            noMedia,
            listOf(cand(0, "192.168.1.20", ufrag = null)),
        )
        assertTrue(noMediaMerged.contains("a=end-of-candidates"))
        assertEquals(1, noMediaMerged.lines().count { it.trim() == "a=end-of-candidates" })
        val alreadyEnded = "v=0\r\na=end-of-candidates\r\n"
        val endedMerged = LocalSdpAssembler.withCandidates(alreadyEnded, listOf(cand(0, "192.168.1.20")))
        assertEquals(1, endedMerged.lines().count { it.trim() == "a=end-of-candidates" })
        val noTrailing = "m=audio 9 UDP/TLS/RTP/SAVPF 111\na=ice-ufrag:aaaa"
        val merged = LocalSdpAssembler.withCandidates(noTrailing, listOf(cand(0, "192.168.1.20")))
        assertTrue(merged.endsWith("\n"))
        val blankTail = "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=ice-ufrag:aaaa\r\n\r\n\r\n"
        val tailMerged = LocalSdpAssembler.withCandidates(blankTail, listOf(cand(0, "192.168.1.20")))
        val lines = tailMerged.split("\r\n")
        assertTrue(lines.indexOf("a=end-of-candidates") < lines.indexOfLast { it.isEmpty() })
        val noCandidates = "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=ice-ufrag:aaaa\r\n"
        assertFalse(LocalSdpAssembler.withCandidates(noCandidates, emptyList()).contains("a=candidate:"))
    }

    @Test
    fun `trickle option variants are stripped or removed`() {
        for (options in listOf(
            "a=ice-options:trickle",
            "a=ice-options:TRICKLE",
            "a=ice-options:   trickle   ",
        )) {
            val sdp = "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n$options\r\na=ice-ufrag:aaaa\r\n"
            val merged = LocalSdpAssembler.withCandidates(sdp, emptyList())
            assertFalse(options, merged.contains("ice-options"))
        }
        val kept = "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=ice-options:  ice2   trickle  ice3 \r\na=ice-ufrag:aaaa\r\n"
        val merged = LocalSdpAssembler.withCandidates(kept, emptyList())
        assertTrue(merged.contains("a=ice-options:ice2 ice3"))
    }

    @Test
    fun `candidate body variants and ufrag fallbacks`() {
        val sdp = "v=0\r\na=ice-ufrag:session\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"
        val plainBody = IceCandidate("0", 0, "  1 1 udp 1 192.168.1.21 9 typ host  ")
        val blank = IceCandidate("0", 0, "   ")
        val aPrefixed = IceCandidate("0", 0, "a=candidate:2 1 udp 1 192.168.1.22 9 typ host")
        val ufragLast = IceCandidate("0", 0, "candidate:3 1 udp 1 192.168.1.23 9 typ host ufrag")
        val merged = LocalSdpAssembler.withCandidates(
            sdp,
            listOf(plainBody, blank, aPrefixed, ufragLast),
        )
        assertTrue(merged.contains("a=candidate:1 1 udp 1 192.168.1.21 9 typ host"))
        assertTrue(merged.contains("a=candidate:2 1 udp 1 192.168.1.22 9 typ host"))
        assertTrue(merged.contains("a=candidate:3 1 udp 1 192.168.1.23 9 typ host ufrag"))
        assertFalse(merged.contains("a=a="))

        val emptyFragment = candidateWithFragment(0, "192.168.1.24", "")
        val withEmpty = LocalSdpAssembler.withCandidates(
            sdp,
            listOf(emptyFragment),
        )
        assertTrue(withEmpty.contains("192.168.1.24"))

        val noUfragSdp = "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"
        val withUfrag = LocalSdpAssembler.withCandidates(
            noUfragSdp,
            listOf(IceCandidate("0", 0, "candidate:1 1 udp 1 192.168.1.25 9 typ host ufrag x")),
        )
        assertTrue(withUfrag.contains("192.168.1.25"))
        val noUfragCandidate = LocalSdpAssembler.withCandidates(
            noUfragSdp,
            listOf(IceCandidate("0", 0, "candidate:1 1 udp 1 192.168.1.26 9 typ host")),
        )
        assertTrue(noUfragCandidate.contains("192.168.1.26"))

        val mismatch = LocalSdpAssembler.withCandidates(
            sdp,
            listOf(IceCandidate("0", 0, "candidate:1 1 udp 1 192.168.1.27 9 typ host ufrag other")),
        )
        assertFalse(mismatch.contains("192.168.1.27"))
    }

    @Test
    fun `awaitGatheredOffer honors cancellation timeout and fake clock`() {
        val cancelled = LocalSdpAssembler.awaitGatheredOffer(
            localDescription = { null },
            gatheringState = { PeerConnection.IceGatheringState.GATHERING },
            offerSdp = "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n",
            gatheringComplete = CountDownLatch(1),
            timeoutMs = 10_000,
            candidates = { listOf(cand(0, "192.168.1.30")) },
            isCancelled = { true },
            nanoTime = { 0L },
            park = { error("must not park") },
        )
        assertTrue(cancelled.contains("192.168.1.30"))
        assertTrue(cancelled.contains("a=end-of-candidates"))

        var now = 0L
        val timedOut = LocalSdpAssembler.awaitGatheredOffer(
            localDescription = { "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n" },
            gatheringState = { PeerConnection.IceGatheringState.GATHERING },
            offerSdp = "unused",
            gatheringComplete = CountDownLatch(1),
            timeoutMs = 20,
            candidates = { emptyList() },
            isCancelled = { false },
            nanoTime = { now },
            park = { now += it * 1_000_000 },
        )
        assertTrue(timedOut.contains("a=end-of-candidates"))
        assertTrue(now >= 20L * 1_000_000)

        var clock = 0L
        val gathered = LocalSdpAssembler.awaitGatheredOffer(
            localDescription = { "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n" },
            gatheringState = { PeerConnection.IceGatheringState.COMPLETE },
            offerSdp = "unused",
            gatheringComplete = CountDownLatch(0),
            timeoutMs = 500,
            candidates = { listOf(cand(0, "192.168.1.31")) },
            isCancelled = { false },
            nanoTime = { clock },
            park = { clock += it * 1_000_000 },
        )
        assertTrue(gathered.contains("192.168.1.31"))
        assertTrue(gathered.contains("a=end-of-candidates"))
        assertTrue(clock >= LocalSdpAssembler.SETTLE_QUIET_MS * 1_000_000)

        var transition = 0L
        var polls = 0
        val becameComplete = LocalSdpAssembler.awaitGatheredOffer(
            localDescription = { null },
            gatheringState = {
                polls++
                if (polls == 1) PeerConnection.IceGatheringState.GATHERING
                else PeerConnection.IceGatheringState.COMPLETE
            },
            offerSdp = "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n",
            gatheringComplete = CountDownLatch(0),
            timeoutMs = 2_000,
            candidates = { listOf(cand(0, "192.168.1.32")) },
            isCancelled = { false },
            nanoTime = { transition },
            park = { transition += it * 1_000_000 },
        )
        assertTrue(becameComplete.contains("192.168.1.32"))
        assertTrue(polls >= 2)
    }

    private fun twoSections(audioUfrag: String = "aaaa", videoUfrag: String = "aaaa"): String =
        """
        v=0
        a=group:BUNDLE 0 1
        a=ice-options:trickle
        m=audio 9 UDP/TLS/RTP/SAVPF 111
        a=ice-ufrag:$audioUfrag
        a=mid:0
        a=sendrecv
        m=video 9 UDP/TLS/RTP/SAVPF 96
        a=ice-ufrag:$videoUfrag
        a=mid:1
        a=sendonly
        """.trimIndent().replace("\n", "\r\n") + "\r\n"

    private fun cand(index: Int, ip: String, ufrag: String? = "aaaa", port: Int = 51234): IceCandidate {
        val token = if (ufrag == null) "" else " ufrag $ufrag"
        return IceCandidate(
            index.toString(),
            index,
            "candidate:$port 1 udp 2122260223 $ip $port typ host$token",
        )
    }

    private fun candidateWithFragment(index: Int, ip: String, fragment: String): IceCandidate {
        val ctor = IceCandidate::class.java.getDeclaredConstructor(
            String::class.java,
            Int::class.javaPrimitiveType,
            String::class.java,
            String::class.java,
            PeerConnection.AdapterType::class.java,
            String::class.java,
        )
        ctor.isAccessible = true
        return ctor.newInstance(
            index.toString(),
            index,
            "candidate:1 1 udp 2122260223 $ip 9 typ host",
            "",
            PeerConnection.AdapterType.UNKNOWN,
            fragment,
        ) as IceCandidate
    }

    private fun mediaSection(sdp: String, media: String): List<String> {
        val lines = sdp.split(Regex("\r\n|\n")).map { it.trim() }.filter { it.isNotEmpty() }
        val starts = lines.indices.filter { lines[it].startsWith("m=") }
        val index = starts.indexOfFirst { lines[it].startsWith("m=$media ") || lines[it].startsWith("m=$media\t") }
        if (index < 0) return emptyList()
        val from = starts[index]
        val to = if (index + 1 < starts.size) starts[index + 1] else lines.size
        return lines.subList(from, to)
    }

    private fun candidatesIn(sdp: String, media: String): List<String> =
        mediaSection(sdp, media).filter { it.startsWith("a=candidate:") }

    @Test
    fun `awaitGatheredOffer defaults cancellation to false and uses session ufrag`() {
        var clock = 0L
        val merged = LocalSdpAssembler.awaitGatheredOffer(
            localDescription = { null },
            gatheringState = { PeerConnection.IceGatheringState.COMPLETE },
            offerSdp = "v=0\r\na=ice-ufrag:session\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n",
            gatheringComplete = CountDownLatch(0),
            timeoutMs = 500,
            candidates = {
                listOf(
                    IceCandidate("0", 0, "candidate:1 1 udp 1 192.168.1.80 9 typ host ufrag session"),
                )
            },
            nanoTime = { clock },
            park = { clock += it * 1_000_000 },
        )
        assertTrue(merged.contains("192.168.1.80"))
        assertTrue(merged.contains("a=end-of-candidates"))

        clock = 0L
        val early = LocalSdpAssembler.awaitGatheredOffer(
            localDescription = { "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n" },
            gatheringState = { PeerConnection.IceGatheringState.GATHERING },
            offerSdp = "unused",
            gatheringComplete = CountDownLatch(0),
            timeoutMs = 1,
            candidates = { emptyList() },
            nanoTime = { clock },
            park = { clock += it * 1_000_000 },
        )
        assertTrue(early.contains("a=end-of-candidates"))
    }

    @Test
    fun `blank lines between sections and a username fragment field are handled`() {
        val sdp = "v=0\r\n" +
            "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n" +
            "a=ice-ufrag:aaaa\r\n" +
            "\r\n" +
            "\r\n" +
            "m=video 9 UDP/TLS/RTP/SAVPF 96\r\n" +
            "a=ice-ufrag:bbbb\r\n" +
            "\r\n"
        val withUfrag = candidateWithUsernameFragment(
            "candidate:1 1 udp 2122260223 192.168.1.21 9 typ host",
            "aaaa",
        )
        val merged = LocalSdpAssembler.withCandidates(sdp, listOf(withUfrag))
        val lines = merged.split(Regex("\r\n|\n")).map { it.trim() }
        assertTrue(lines.any { it.contains("192.168.1.21") })
        assertEquals(2, lines.count { it == "a=end-of-candidates" })
    }

    @Test
    fun `an empty username fragment falls back to the ufrag token in the candidate`() {
        val sdp = "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=ice-ufrag:aaaa\r\n"
        val candidate = candidateWithUsernameFragment(
            "candidate:1 1 udp 2122260223 192.168.1.22 9 typ host ufrag aaaa",
            "",
        )
        val merged = LocalSdpAssembler.withCandidates(sdp, listOf(candidate))
        assertTrue(merged.contains("192.168.1.22"))
    }

    private fun candidateWithUsernameFragment(
        sdp: String,
        usernameFragment: String,
    ): IceCandidate {
        val constructor = IceCandidate::class.java.getDeclaredConstructor(
            String::class.java,
            Int::class.javaPrimitiveType,
            String::class.java,
            String::class.java,
            PeerConnection.AdapterType::class.java,
            String::class.java,
        )
        constructor.isAccessible = true
        return constructor.newInstance(
            "0",
            0,
            sdp,
            null,
            PeerConnection.AdapterType.ADAPTER_TYPE_ANY,
            usernameFragment,
        )
    }

    @Test
    fun `the PeerConnection overload reads its description and gathering state`() {
        val description = SessionDescription(
            SessionDescription.Type.OFFER,
            "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n",
        )
        val peer = FakePeerConnection(description)
        val merged = LocalSdpAssembler.awaitGatheredOffer(
            peer,
            description,
            CountDownLatch(0),
            1_000,
            { emptyList() },
            { false },
        )
        assertTrue(merged.contains("a=end-of-candidates"))
        assertEquals(description.description, peer.lastDescriptionRead)
        assertTrue(peer.gatheringStateReads >= 1)

        val noDescription = FakePeerConnection(null)
        val fallback = LocalSdpAssembler.awaitGatheredOffer(
            noDescription,
            description,
            CountDownLatch(0),
            1_000,
            { emptyList() },
            { false },
        )
        assertTrue(fallback.contains("a=end-of-candidates"))
    }

    private class FakePeerConnection(
        private val description: SessionDescription?,
    ) : PeerConnection(NativePeerConnectionFactory { 0L }) {
        var lastDescriptionRead: String? = null
        var gatheringStateReads = 0

        override fun getLocalDescription(): SessionDescription? {
            lastDescriptionRead = description?.description
            return description
        }

        override fun iceGatheringState(): PeerConnection.IceGatheringState {
            gatheringStateReads++
            return PeerConnection.IceGatheringState.COMPLETE
        }
    }
}
