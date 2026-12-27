package app.tsukumo.live.webrtc

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL

class StubAnswerPolicyTest {
    @Test
    fun acceptsLoopbackCandidatesAndUnspecifiedConnectionAddress() {
        val sdp = """
            v=0
            c=IN IP4 0.0.0.0
            m=audio 9 UDP/TLS/RTP/SAVPF 111
            c=IN IP4 0.0.0.0
            a=candidate:1 1 udp 2122260223 127.0.0.1 40000 typ host
            a=candidate:2 1 udp 2122260223 192.168.1.20 40001 typ host
            a=candidate:3 1 udp 2122260223 10.0.0.8 40002 typ host
            a=candidate:4 1 udp 2122260223 172.16.5.5 40003 typ host
        """.trimIndent()
        StubAnswerPolicy.rejectPublicMediaAddresses(sdp)
    }

    @Test
    fun rejectsPublicCandidateAndPublicConnectionAddress() {
        val sdp = """
            v=0
            c=IN IP4 8.8.8.8
            m=audio 9 UDP/TLS/RTP/SAVPF 111
            a=candidate:1 1 udp 1 1.2.3.4 9 typ host
            a=candidate:2 1 udp 1 192.168.1.20 9 typ host
        """.trimIndent()
        try {
            StubAnswerPolicy.rejectPublicMediaAddresses(sdp)
            fail("debio rechazar la IP publica")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("8.8.8.8"))
            assertTrue(e.message!!.contains("1.2.3.4"))
            assertFalse(e.message!!.contains("192.168.1.20"))
        }
    }

    @Test
    fun rejectsMdnsAndLinkLocalCandidates() {
        val sdp = """
            a=candidate:1 1 udp 1 tablet.local 9 typ host
            a=candidate:2 1 udp 1 169.254.1.1 9 typ host
        """.trimIndent()
        try {
            StubAnswerPolicy.rejectPublicMediaAddresses(sdp)
            fail("debio rechazar candidatos que no son loopback ni RFC1918")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("tablet.local"))
            assertTrue(e.message!!.contains("169.254.1.1"))
        }
    }

    @Test
    fun disablesInstanceRedirectsOnTheDevelopmentStubConnection() {
        val conn = URL("http://127.0.0.1:9").openConnection() as HttpURLConnection
        conn.applyDevelopmentStubPolicy()
        assertFalse(conn.instanceFollowRedirects)
    }

    @Test
    fun `malformed lines are ignored and the rejected list is capped at four`() {
        val sdp = """
            c=IN
            c=IN IP4
            a=candidate:1 1 udp 1
            a=candidate:1 1 udp 1
            a=candidate:1 1 udp 1 1.1.1.1 9 typ host
            a=candidate:2 1 udp 1 2.2.2.2 9 typ host
            a=candidate:3 1 udp 1 3.3.3.3 9 typ host
            a=candidate:4 1 udp 1 4.4.4.4 9 typ host
            a=candidate:5 1 udp 1 5.5.5.5 9 typ host
            c=IN IP6 ::
            c=IN IP6 0:0:0:0:0:0:0:0
            c=IN IP6 0.0.0.0
        """.trimIndent()
        try {
            StubAnswerPolicy.rejectPublicMediaAddresses(sdp)
            fail("debio rechazar")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("1.1.1.1"))
            assertTrue(e.message!!.contains("4.4.4.4"))
            assertFalse(e.message!!.contains("5.5.5.5"))
        }
    }
}
