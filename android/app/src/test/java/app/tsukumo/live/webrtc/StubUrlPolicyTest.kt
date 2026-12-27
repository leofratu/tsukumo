package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StubUrlPolicyTest {
    private fun normalize(raw: String) = StubUrlPolicy.normalize(raw, textoEs)

    @Test
    fun acceptsLoopbackAndRfc1918() {
        assertEquals("http://127.0.0.1:8765", normalize("http://127.0.0.1:8765"))
        assertEquals("http://localhost:8765", normalize("http://localhost:8765"))
        assertEquals("http://10.1.2.3:8765", normalize("http://10.1.2.3:8765"))
        assertEquals("http://172.16.0.1:8765", normalize("http://172.16.0.1:8765"))
        assertEquals("http://172.31.255.255:8765", normalize("http://172.31.255.255:8765"))
        assertEquals("http://192.168.1.20:8765", normalize("http://192.168.1.20:8765/"))
        assertEquals("http://[::1]:8765", normalize("http://[::1]:8765"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsPublicAddresses() {
        normalize("http://8.8.8.8:8765")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsHostnames() {
        normalize("http://tablet.local:8765")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejects172OutsideTheRfc1918Range() {
        normalize("http://172.32.0.1:8765")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsCredentials() {
        normalize("http://user:secret@127.0.0.1:8765")
    }

    @Test
    fun `normalizes schemes hosts ports and paths`() {
        assertEquals("https://localhost/path", normalize("  HTTPS://LOCALHOST/path  "))
        assertEquals("http://localhost", normalize("http://localhost"))
        assertEquals("http://localhost", normalize("http://localhost/"))
        assertEquals("http://127.0.0.1:1/a/b", normalize("http://127.0.0.1:1/a/b"))
        assertEquals("http://[0:0:0:0:0:0:0:1]:9/x", normalize("http://[0:0:0:0:0:0:0:1]:9/x"))
        assertEquals("http://127.0.0.1:9", normalize("http://127.0.0.1:9/?"))
        assertEquals("http://localhost:80", normalize("http://localhost:80?") )
    }

    @Test
    fun `rejects invalid scheme credentials query fragment and host`() {
        for (raw in listOf(
            "http://[::1",
            "ftp://127.0.0.1:8765",
            "//127.0.0.1:8765",
            "http://127.0.0.1:8765?a=1",
            "http://127.0.0.1:8765#frag",
            "http://127.0.0.1:8765/#frag",
            "http://127.0.0.1:8765#",
            "http:///path",
            "http://:8765",
        )) {
            try {
                normalize(raw)
                throw AssertionError("expected reject: $raw")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun `host policy accepts only loopback and rfc1918 literals`() {
        for (host in listOf(
            "localhost", " LOCALHOST ", "::1", "[::1]", "0:0:0:0:0:0:0:1",
            "127.0.0.1", "127.255.255.255", "10.0.0.1", "172.16.0.1", "172.31.255.255",
            "192.168.0.1", "192.168.255.255", "[192.168.1.1]",
        )) {
            if (!StubUrlPolicy.isLoopbackOrRfc1918(host)) throw AssertionError("expected accept: $host")
        }
        for (host in listOf(
            "", "   ", "example.com", "8.8.8.8", "172.15.255.255", "172.32.0.1",
            "192.169.0.1", "192.168.1", "192.168.1.2.3", "192.168.1.a", "192.168.1.256",
            "192.168.01.1", "169.254.1.1", "::2", "fe80::1",
        )) {
            if (StubUrlPolicy.isLoopbackOrRfc1918(host)) throw AssertionError("expected reject: $host")
        }
    }


    @Test
    fun `non-empty paths are preserved and empty or whitespace hosts rejected`() {
        assertEquals("http://localhost//x", normalize("http://localhost//x"))
        assertEquals("http://localhost/a/", normalize("http://localhost/a/"))
        for (raw in listOf("http://", "http:///x", "http://?q=1")) {
            try {
                normalize(raw)
                throw AssertionError("expected reject: $raw")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun `loopback short circuit and ipv4 bounds are each exercised`() {
        assertTrue(StubUrlPolicy.isLoopbackOrRfc1918("localhost"))
        assertTrue(StubUrlPolicy.isLoopbackOrRfc1918("::1"))
        assertTrue(StubUrlPolicy.isLoopbackOrRfc1918("0:0:0:0:0:0:0:1"))
        assertTrue(StubUrlPolicy.isLoopbackOrRfc1918("127.0.0.1"))
        assertTrue(StubUrlPolicy.isLoopbackOrRfc1918("127.255.255.255"))
        assertTrue(StubUrlPolicy.isLoopbackOrRfc1918("255.255.255.255").not())
        assertTrue(StubUrlPolicy.isLoopbackOrRfc1918("0.0.0.0").not())
        assertTrue(StubUrlPolicy.isLoopbackOrRfc1918("1.2.3.255").not())
        assertTrue(StubUrlPolicy.isLoopbackOrRfc1918("1.2.3.256").not())
        assertTrue(StubUrlPolicy.isLoopbackOrRfc1918("192.168.01.1").not())
        assertTrue(StubUrlPolicy.isLoopbackOrRfc1918("192.168.1.-1").not())
        assertTrue(StubUrlPolicy.isLoopbackOrRfc1918("192.168.255.255"))
        assertTrue(StubUrlPolicy.isLoopbackOrRfc1918("10.255.255.255"))
        assertTrue(StubUrlPolicy.isLoopbackOrRfc1918("[0:0:0:0:0:0:0:1]"))
        assertTrue(StubUrlPolicy.isLoopbackOrRfc1918("[255.255.255.255]").not())
    }

    @Test
    fun `hostless urls without an authority take the null safe-call edges`() {
        for (raw in listOf("http:///path", "http://:80", "http:///")) {
            try {
                normalize(raw)
                throw AssertionError("expected reject: $raw")
            } catch (_: IllegalArgumentException) {
            }
        }
    }
}
