package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.Mockito
import org.mockito.Mockito.mockConstruction
import java.net.URI

class StubUrlPolicyMockTest {
    private fun normalized(
        host: String?,
        path: String? = "",
        block: (StubUrlPolicy) -> String = { StubUrlPolicy.normalize("http://host", textoEs) },
    ): String {
        val construction = mockConstruction(URI::class.java) { mock, _ ->
            Mockito.`when`(mock.scheme).thenReturn("http")
            Mockito.`when`(mock.userInfo).thenReturn(null)
            Mockito.`when`(mock.query).thenReturn(null)
            Mockito.`when`(mock.fragment).thenReturn(null)
            Mockito.`when`(mock.host).thenReturn(host)
            Mockito.`when`(mock.path).thenReturn(path)
            Mockito.`when`(mock.port).thenReturn(-1)
        }
        try {
            return block(StubUrlPolicy)
        } finally {
            construction.close()
        }
    }

    @Test
    fun `host trimming brackets and path normalization cover the safe-call sides`() {
        assertEquals("http://localhost", normalized(" localhost "))
        assertEquals("http://[::1]", normalized("[::1]"))
        assertEquals("http://127.0.0.1/a", normalized("127.0.0.1", "/a"))
        assertEquals("http://127.0.0.1", normalized("127.0.0.1", "/"))
        assertEquals("http://127.0.0.1", normalized("127.0.0.1", null))
        assertThrows(IllegalArgumentException::class.java) { normalized(null) }
        assertEquals("http://127.0.0.1", normalized("[127.0.0.1"))
        assertEquals("http://127.0.0.1", normalized("127.0.0.1]"))
        assertEquals("http://[::1]", normalized("::1"))
        assertEquals("http://[0:0:0:0:0:0:0:1]", normalized("0:0:0:0:0:0:0:1"))
        assertEquals("http://192.168.0.1", normalized("192.168.0.1"))
        assertEquals("http://172.16.0.1", normalized("172.16.0.1"))
        assertThrows(IllegalArgumentException::class.java) { normalized("8.8.8.8") }
        assertThrows(IllegalArgumentException::class.java) { normalized("1.2.3.999") }
    }
}
