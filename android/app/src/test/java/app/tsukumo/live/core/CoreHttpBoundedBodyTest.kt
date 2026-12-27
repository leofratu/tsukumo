package app.tsukumo.live.core

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.io.StringReader

class CoreHttpBoundedBodyTest {
    @Test
    fun `a body within the limit is read whole`() {
        assertEquals("hola mundo", readBoundedBody(StringReader("hola mundo"), 32))
    }

    @Test
    fun `the default body cap stays bounded`() {
        org.junit.Assert.assertTrue(CoreHttpClient.MAX_BODY_CHARS <= 1024 * 1024)
    }

    @Test
    fun `a body larger than the limit fails instead of filling memory`() {
        try {
            readBoundedBody(StringReader("x".repeat(1000)), 64)
            fail("debió fallar por tamaño")
        } catch (_: IOException) {
        }
    }
}
