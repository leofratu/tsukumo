package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SdpOfferValidatorTest {
    @Test
    fun inspectsStationOfferWithAudioVideoSendOnlyDataChannelAndHostCandidate() {
        val sdp = """
            v=0
            o=- 12345 2 IN IP4 127.0.0.1
            s=-
            t=0 0
            m=audio 9 UDP/TLS/RTP/SAVPF 111
            c=IN IP4 0.0.0.0
            a=sendrecv
            a=candidate:1 1 udp 2122260223 192.168.1.20 51234 typ host
            m=video 9 UDP/TLS/RTP/SAVPF 102
            c=IN IP4 0.0.0.0
            a=sendonly
            a=candidate:1 1 udp 2122260223 192.168.1.20 51235 typ host
            m=application 9 UDP/DTLS/SCTP webrtc-datachannel
            c=IN IP4 0.0.0.0
            a=sctp-port:5000
        """.trimIndent()

        val info = SdpOfferValidator.inspect(sdp)
        assertTrue(info.hasAudio)
        assertTrue(info.audioSendRecv)
        assertTrue(info.hasVideo)
        assertTrue(info.videoSendOnly)
        assertTrue(info.hasDataChannel)
        assertTrue(info.hasUsableIceCandidate)
        assertEquals(2, info.usableCandidateCount)
        assertTrue(info.meetsRequirements(includeVideo = true))
        assertTrue(info.requirementGaps(includeVideo = true).isEmpty())
    }

    @Test
    fun rejectsOfferWithoutUsableIceCandidates() {
        val noCandidates = """
            v=0
            m=audio 9 UDP/TLS/RTP/SAVPF 111
            a=sendrecv
            a=candidate:1 1 udp 123 0.0.0.0 9 typ host
            a=candidate:2 1 udp 123 192.168.1.20 0 typ host
        """.trimIndent()

        val info = SdpOfferValidator.inspect(noCandidates)
        assertTrue(info.hasAudio)
        assertTrue(info.audioSendRecv)
        assertFalse(info.hasVideo)
        assertFalse(info.hasUsableIceCandidate)
        assertFalse(SdpOfferValidator.hasUsableIceCandidate(noCandidates))
        assertFalse(info.meetsRequirements(includeVideo = false))
        assertEquals(listOf("canal de datos", "candidato ICE"), info.requirementGaps(includeVideo = false))
    }

    @Test
    fun requiresAudioSendRecvDataChannelAndVideoSendOnlyWhenRequested() {
        val audioSendOnly = stationOffer(audioDirection = "sendonly", videoDirection = "sendonly", dataChannel = true)
        assertEquals(listOf("m=audio sendrecv"), SdpOfferValidator.inspect(audioSendOnly).requirementGaps(true))

        val noData = stationOffer(audioDirection = "sendrecv", videoDirection = "sendonly", dataChannel = false)
        assertEquals(listOf("canal de datos"), SdpOfferValidator.inspect(noData).requirementGaps(true))

        val videoSendRecv = stationOffer(audioDirection = "sendrecv", videoDirection = "sendrecv", dataChannel = true)
        assertEquals(listOf("m=video sendonly"), SdpOfferValidator.inspect(videoSendRecv).requirementGaps(true))

        val noVideo = stationOffer(audioDirection = "sendrecv", videoDirection = null, dataChannel = true)
        assertFalse(SdpOfferValidator.inspect(noVideo).meetsRequirements(includeVideo = true))
        assertTrue(SdpOfferValidator.inspect(noVideo).meetsRequirements(includeVideo = false))
    }

    @Test
    fun rejectsLoopbackOrLinkLocalWhenItIsTheOnlyCandidate() {
        assertFalse(SdpOfferValidator.inspect(offerWith("candidate:1 1 udp 1 127.0.0.1 9 typ host")).hasUsableIceCandidate)
        assertFalse(SdpOfferValidator.inspect(offerWith("candidate:1 1 udp 1 ::1 9 typ host")).hasUsableIceCandidate)
        assertFalse(SdpOfferValidator.inspect(offerWith("candidate:1 1 udp 1 fe80::1 9 typ host")).hasUsableIceCandidate)
        assertFalse(SdpOfferValidator.inspect(offerWith("candidate:1 1 udp 1 FE80::abcd 9 typ host")).hasUsableIceCandidate)
        assertFalse(SdpOfferValidator.inspect(offerWith("candidate:1 1 udp 1 169.254.1.5 9 typ host")).hasUsableIceCandidate)
        assertFalse(SdpOfferValidator.inspect(offerWith("candidate:1 1 udp 1 127.0.0.1 9 typ host")).meetsRequirements(false))
    }

    @Test
    fun countsARoutableCandidateAlongsideLoopback() {
        val sdp = offerWith(
            "candidate:1 1 udp 1 127.0.0.1 9 typ host",
            "candidate:2 1 udp 2122260223 192.168.1.20 51234 typ host",
        )
        val info = SdpOfferValidator.inspect(sdp)
        assertEquals(1, info.usableCandidateCount)
        assertTrue(info.meetsRequirements(includeVideo = false))
    }

    @Test
    fun `tracks every media direction and unknown media sections`() {
        val audioRecvOnly = stationOffer(audioDirection = "recvonly", videoDirection = "sendonly", dataChannel = true)
        assertFalse(SdpOfferValidator.inspect(audioRecvOnly).audioSendRecv)
        val audioInactive = stationOffer(audioDirection = "inactive", videoDirection = "sendonly", dataChannel = true)
        assertFalse(SdpOfferValidator.inspect(audioInactive).audioSendRecv)

        val videoRecvOnly = stationOffer(audioDirection = "sendrecv", videoDirection = "recvonly", dataChannel = true)
        assertFalse(SdpOfferValidator.inspect(videoRecvOnly).videoSendOnly)
        val videoInactive = stationOffer(audioDirection = "sendrecv", videoDirection = "inactive", dataChannel = true)
        assertFalse(SdpOfferValidator.inspect(videoInactive).videoSendOnly)

        val other = """
            m=audio 9 UDP/TLS/RTP/SAVPF 111
            a=sendrecv
            m=video 9 UDP/TLS/RTP/SAVPF 102
            a=sendonly
            m=data 9 UDP/TLS/RTP/SAVPF 103
            a=sendonly
            m=application 9 UDP/DTLS/SCTP other
            a=sendonl
            a=candidate:1 1 udp 1 192.168.1.20 9 typ host
        """.trimIndent()
        val info = SdpOfferValidator.inspect(other)
        assertTrue(info.hasAudio)
        assertTrue(info.audioSendRecv)
        assertTrue(info.hasVideo)
        assertTrue(info.videoSendOnly)
        assertFalse(info.hasDataChannel)
        assertEquals(1, info.usableCandidateCount)
    }

    @Test
    fun `directions on unknown media sections do not change audio or video flags`() {
        val sdp = """
            m=audio 9 UDP/TLS/RTP/SAVPF 111
            a=sendrecv
            m=video 9 UDP/TLS/RTP/SAVPF 102
            a=sendonly
            m=data 9 UDP/TLS/RTP/SAVPF 103
            a=sendrecv
            a=recvonly
            a=inactive
            m=application 9 UDP/DTLS/SCTP webrtc-datachannel
            a=sendrecv
            a=recvonly
            a=inactive
            a=candidate:1 1 udp 1 192.168.1.20 9 typ host
        """.trimIndent()
        val info = SdpOfferValidator.inspect(sdp)
        assertTrue(info.hasAudio)
        assertTrue(info.audioSendRecv)
        assertTrue(info.hasVideo)
        assertTrue(info.videoSendOnly)
        assertTrue(info.hasDataChannel)
        assertEquals(1, info.usableCandidateCount)
        assertFalse(SdpOfferValidator.inspect("m=audio 9 UDP a=sendonly").audioSendRecv)
    }

    @Test
    fun `candidate parser rejects malformed ports types addresses and accepts case variants`() {
        val bad = listOf(
            "candidate:1 1 udp 1 192.168.1.20 9 typ",
            "candidate:1 1 udp 1 192.168.1.20 abc typ host",
            "candidate:1 1 udp 1 192.168.1.20 -9 typ host",
            "candidate:1 1 udp 1 :: 9 typ host",
            "candidate:1 1 udp 1 192.168.1.20 9 nope host",
            "candidate:1 1 udp 1 0.0.0.0 9 typ host",
        )
        for (line in bad) {
            assertFalse(line, SdpOfferValidator.inspect(offerWith(line)).hasUsableIceCandidate)
        }
        val good = listOf(
            "candidate:1 1 udp 1 192.168.1.20 9 TYP HOST",
            "candidate:1 1 udp 1 192.168.1.20 9 typ host",
            "candidate:1 1 udp 1 10.0.0.1 9 typ host",
        )
        for (line in good) {
            assertEquals(line, 1, SdpOfferValidator.inspect(offerWith(line)).usableCandidateCount)
        }
        val ignored = listOf(
            "candidate:1 1 udp 1 127.0.0.1 9 typ host",
            "candidate:1 1 udp 1 0:0:0:0:0:0:0:1 9 typ host",
            "candidate:1 1 udp 1 169.254.1.5 9 typ host",
            "candidate:1 1 udp 1 127.255.255.255 9 typ host",
        )
        for (line in ignored) {
            assertFalse(line, SdpOfferValidator.inspect(offerWith(line)).hasUsableIceCandidate)
        }
        val scoped = listOf(
            "candidate:1 1 udp 1 fe80::1%wlan0 9 typ host",
            "candidate:1 1 udp 1 FE80::1 9 typ host",
            "candidate:1 1 udp 1 FEBF::1 9 typ host",
            "candidate:1 1 udp 1 ::1%lo 9 typ host",
        )
        for (line in scoped) {
            assertFalse(line, SdpOfferValidator.inspect(offerWith(line)).hasUsableIceCandidate)
        }
    }

    @Test
    fun `malformed candidate addresses never count as usable`() {
        val malformed = listOf(
            "candidate:1 1 udp 1 999.999.999.999 9 typ host",
            "candidate:1 1 udp 1 300.1.1.1 9 typ host",
            "candidate:1 1 udp 1 192.168.1.999 9 typ host",
            "candidate:1 1 udp 1 1234.1.1.1 9 typ host",
            "candidate:1 1 udp 1 192.168.1 9 typ host",
            "candidate:1 1 udp 1 192.168.1.2.3 9 typ host",
            "candidate:1 1 udp 1 192.168.1. 9 typ host",
            "candidate:1 1 udp 1 ::ffff:192.168.1.999 9 typ host",
            "candidate:1 1 udp 1 ::ffff:192.168.1 9 typ host",
            "candidate:1 1 udp 1 ::ffff:192.168.1.a 9 typ host",
            "candidate:1 1 udp 1 gggg::1 9 typ host",
            "candidate:1 1 udp 1 12345::1 9 typ host",
            "candidate:1 1 udp 1 1:2:3:4:5:6:7 9 typ host",
            "candidate:1 1 udp 1 1:2:3:4:5:6:7:8:9 9 typ host",
            "candidate:1 1 udp 1 1:2:3:4:5:6:7::8 9 typ host",
            "candidate:1 1 udp 1 2001:db8::g 9 typ host",
            "candidate:1 1 udp 1 2001:db8::1- 9 typ host",
            "candidate:1 1 udp 1 ::: 9 typ host",
            "candidate:1 1 udp 1 : 9 typ host",
            "candidate:1 1 udp 1 1..2.3 9 typ host",
            "candidate:1 1 udp 1 .1.2.3 9 typ host",
            "candidate:1 1 udp 1 1.2.3.4. 9 typ host",
            "candidate:1 1 udp 1 1:2:3:4:5:6:7:8: 9 typ host",
            "candidate:1 1 udp 1 :1:2::3 9 typ host",
            "candidate:1 1 udp 1 1:2:3: 9 typ host",
            "candidate:1 1 udp 1 12345:: 9 typ host",
            "candidate:1 1 udp 1 ::12345 9 typ host",
            "candidate:1 1 udp 1 1::2::3 9 typ host",
            "candidate:1 1 udp 1 ::ffff:1.2.3.4.5 9 typ host",
            "candidate:1 1 udp 1 ::ffff:1.2.3 9 typ host",
        )
        for (line in malformed) {
            assertFalse(line, SdpOfferValidator.inspect(offerWith(line)).hasUsableIceCandidate)
        }
        val validIpv6 = listOf(
            "candidate:1 1 udp 1 2001:db8::1 9 typ host",
            "candidate:1 1 udp 1 2001:DB8::A 9 typ host",
            "candidate:1 1 udp 1 ::ffff:192.168.1.20 9 typ host",
            "candidate:1 1 udp 1 2001:db8:0:0:0:0:2:1 9 typ host",
            "candidate:1 1 udp 1 2001:db8:0:0:0:0:0:1 9 typ host",
            "candidate:1 1 udp 1 ::ffff:10.0.0.1 9 typ host",
        )
        for (line in validIpv6) {
            assertEquals(line, 1, SdpOfferValidator.inspect(offerWith(line)).usableCandidateCount)
        }
        val hostnames = listOf(
            "candidate:1 1 udp 1 not-an-ip 9 typ host",
            "candidate:1 1 udp 1 tablet.local 9 typ host",
            "candidate:1 1 udp 1 host-1.example.com 9 typ host",
            "candidate:1 1 udp 1 192.168.a.1 9 typ host",
            "candidate:1 1 udp 1 a.168.1.1 9 typ host",
            "candidate:1 1 udp 1 169.1.1.1 9 typ host",
            "candidate:1 1 udp 1 wxyz 9 typ host",
            "candidate:1 1 udp 1 beef 9 typ host",
            "candidate:1 1 udp 1 ffff 9 typ host",
        )
        for (line in hostnames) {
            assertEquals(line, 1, SdpOfferValidator.inspect(offerWith(line)).usableCandidateCount)
        }
    }

    @Test
    fun `accepts mdns hostnames zoned ipv6 ipv4 embedded and compressed ipv6 candidates`() {
        val legitimate = listOf(
            "candidate:1 1 udp 1 tablet.local 9 typ host",
            "candidate:1 1 udp 1 tablet.local. 9 typ host",
            "candidate:1 1 udp 1 host-1.example.com 9 typ host",
            "candidate:1 1 udp 1 2001:db8::1 9 typ host",
            "candidate:1 1 udp 1 2001:db8::1%wlan0 9 typ host",
            "candidate:1 1 udp 1 2001:db8::1%2 9 typ host",
            "candidate:1 1 udp 1 fd00::1 9 typ host",
            "candidate:1 1 udp 1 ::ffff:192.168.1.20 9 typ host",
            "candidate:1 1 udp 1 ::ffff:192.168.1.20%wlan0 9 typ host",
            "candidate:1 1 udp 1 2001:db8:0:0:0:0:192.168.1.20 9 typ host",
        )
        for (line in legitimate) {
            assertEquals(line, 1, SdpOfferValidator.inspect(offerWith(line)).usableCandidateCount)
        }
        val compressedLoopback = listOf(
            "candidate:1 1 udp 1 ::1 9 typ host",
            "candidate:1 1 udp 1 0:0:0:0:0:0:0:1 9 typ host",
            "candidate:1 1 udp 1 ::1%lo 9 typ host",
        )
        for (line in compressedLoopback) {
            assertFalse(line, SdpOfferValidator.inspect(offerWith(line)).hasUsableIceCandidate)
        }
    }

    private fun offerWith(vararg candidates: String): String {
        val lines = candidates.joinToString("\n") { "a=$it" }
        return """
            m=audio 9 UDP/TLS/RTP/SAVPF 111
            a=sendrecv
            $lines
            m=application 9 UDP/DTLS/SCTP webrtc-datachannel
        """.trimIndent()
    }

    private fun stationOffer(
        audioDirection: String,
        videoDirection: String?,
        dataChannel: Boolean,
    ): String {
        val video = if (videoDirection == null) {
            ""
        } else {
            """
            m=video 9 UDP/TLS/RTP/SAVPF 102
            c=IN IP4 0.0.0.0
            a=$videoDirection
            """.trimIndent()
        }
        val application = if (!dataChannel) {
            ""
        } else {
            """
            m=application 9 UDP/DTLS/SCTP webrtc-datachannel
            c=IN IP4 0.0.0.0
            """.trimIndent()
        }
        return """
            v=0
            m=audio 9 UDP/TLS/RTP/SAVPF 111
            c=IN IP4 0.0.0.0
            a=$audioDirection
            a=candidate:1 1 udp 2122260223 192.168.1.20 51234 typ host
            $video
            $application
        """.trimIndent()
    }
}
