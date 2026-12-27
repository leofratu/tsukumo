package app.tsukumo.live.core

import java.net.MalformedURLException
import java.net.URI
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.mockito.Mockito
import org.mockito.Mockito.mockConstruction

class CoreUrlTest {
    @Test
    fun `core origin is https without a path and the token is 32 bytes of hex`() {
        val url = CoreUrl.parse(" https://127.0.0.1:8443/ ")
        assertEquals("https://127.0.0.1:8443", url?.let(CoreUrl::format))
        assertNull(CoreUrl.parse("http://127.0.0.1:8443"))
        assertNull(CoreUrl.parse("https://user:secret@127.0.0.1:8443"))
        assertNull(CoreUrl.parse("https://127.0.0.1:8443/v1/health"))
        assertNull(CoreUrl.parse("https://127.0.0.1:8443?x=1"))
        assertNull(CoreUrl.parse("https://127.0.0.1:0"))
        assertNull(CoreUrl.parse("https://127.0.0.1:99999"))
        assertNull(CoreUrl.parse("https://127.0.0.1:65536"))
        assertNull(CoreUrl.parse("https://ex ample.com"))
        assertNull(CoreUrl.parse("https://bad\nhost.example"))
        assertEquals("https://127.0.0.1:65535", CoreUrl.parse("https://127.0.0.1:65535")?.let(CoreUrl::format))
        assertEquals("https://[::1]:8443", CoreUrl.parse("https://[::1]:8443")?.let(CoreUrl::format))
        val token = DeviceToken.normalize("  " + "AB".repeat(32) + "\n")
        assertEquals("ab".repeat(32), token)
        assertNull(DeviceToken.normalize("zz".repeat(32)))
        assertNull(DeviceToken.normalize("ab".repeat(31)))
    }

    @Test
    fun `core url rejects missing hosts paths and control characters`() {
        assertNull(CoreUrl.parse(""))
        assertNull(CoreUrl.parse("   "))
        assertNull(CoreUrl.parse("https://"))
        assertNull(CoreUrl.parse("https:///path"))
        assertNull(CoreUrl.parse("https://:8443"))
        assertNull(CoreUrl.parse("https://127.0.0.1:8443/."))
        assertNull(CoreUrl.parse("https://127.0.0.1:8443/a"))
        assertNull(CoreUrl.parse("https://127.0.0.1:8443/#x"))
        assertNull(CoreUrl.parse("https://127.0.0.1:8443?x=1"))
        assertNull(CoreUrl.parse("https://127.0.0.1:abc"))
        assertNull(CoreUrl.parse("https://127.0.0.1:8443\u0000"))
        assertNull(CoreUrl.parse("https://ex\u007fample.com"))
        assertEquals("https://127.0.0.1", CoreUrl.parse("HTTPS://127.0.0.1/")?.let(CoreUrl::format))
        assertEquals("https://localhost:443", CoreUrl.parse("https://localhost:443")?.let(CoreUrl::format))
    }

    @Test
    fun `hostless empty control pathless and unconvertible uris are rejected`() {
        stubUri { Mockito.`when`(it.host).thenReturn("") }
        stubUri { Mockito.`when`(it.host).thenReturn("exa\u0001mple") }
        stubUri { Mockito.`when`(it.path).thenReturn("/path") }
        stubUri {
            Mockito.`when`(it.toURL()).thenThrow(MalformedURLException("bad"))
        }
    }

    @Test
    fun `core url rejects empty, malformed, cleartext, hostless and fragmented values`() {
        assertNull(CoreUrl.parse(""))
        assertNull(CoreUrl.parse("   "))
        assertNull(CoreUrl.parse("https://[bad"))
        assertNull(CoreUrl.parse("ftp://127.0.0.1:8443"))
        assertNull(CoreUrl.parse("https://"))
        assertNull(CoreUrl.parse("https:///path"))
        assertNull(CoreUrl.parse("https://ex\u0001ample.com"))
        assertNull(CoreUrl.parse("https://bad\u007fhost"))
        assertNull(CoreUrl.parse("/relative"))
        assertNull(CoreUrl.parse("https://127.0.0.1:8443/#frag"))
        assertEquals("https://127.0.0.1:8443", CoreUrl.parse("https://127.0.0.1:8443")?.let(CoreUrl::format))
        assertEquals(
            "https://127.0.0.1:8443/v1/health",
            CoreUrl.endpoint(java.net.URL("https://127.0.0.1:8443"), "/v1/health").toString(),
        )
    }

    @Test
    fun `core url rejects fragments without a path and invalid host edge forms`() {
        assertNull(CoreUrl.parse("https://127.0.0.1:8443#frag"))
        assertNull(CoreUrl.parse("https://@127.0.0.1"))
        assertNull(CoreUrl.parse("https://:8443"))
        assertNull(CoreUrl.parse("https://127.0.0.1:8443?x=1#frag"))
    }

    @Test
    fun `core url accepts defaults and rejects user info and port zero`() {
        assertNull(CoreUrl.parse("https://user:pass@127.0.0.1"))
        assertNull(CoreUrl.parse("https://127.0.0.1:0"))
        assertNull(CoreUrl.parse("https://127.0.0.1/path"))
        assertNull(CoreUrl.parse("https://127.0.0.1?x=1"))
        assertEquals("https://Example.COM", CoreUrl.parse("HTTPS://Example.COM/")?.let(CoreUrl::format))
        assertNull(DeviceToken.normalize("0".repeat(63)))
        assertEquals("a".repeat(64), DeviceToken.normalize(" A".repeat(1) + "A".repeat(63)))
    }

    private fun stubUri(block: (URI) -> Unit) {
        val construction = mockConstruction(URI::class.java) { mock, _ ->
            Mockito.`when`(mock.scheme).thenReturn("https")
            Mockito.`when`(mock.userInfo).thenReturn(null)
            Mockito.`when`(mock.host).thenReturn("host")
            Mockito.`when`(mock.path).thenReturn("")
            Mockito.`when`(mock.query).thenReturn(null)
            Mockito.`when`(mock.fragment).thenReturn(null)
            Mockito.`when`(mock.port).thenReturn(-1)
            block(mock)
        }
        try {
            assertNull(CoreUrl.parse("https://host"))
        } finally {
            construction.close()
        }
    }
}
