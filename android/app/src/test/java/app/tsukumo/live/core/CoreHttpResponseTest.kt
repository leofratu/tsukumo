package app.tsukumo.live.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import org.junit.Assert.assertEquals
import org.junit.Test

class CoreHttpResponseTest {
    @Test
    fun `get handles informational error codes with and without an error stream`() {
        val withError = StatusHttps(urlForDummy())
        withError.code = 199
        withError.error = ByteArrayInputStream("early".toByteArray())
        val body = CoreHttpClient().get(urlFor(withError), pin, emptyMap(), 1_000)
        assertEquals(199, body.code)
        assertEquals("early", body.body)

        val withoutError = StatusHttps(urlForDummy())
        withoutError.code = 199
        withoutError.error = null
        val empty = CoreHttpClient().get(urlFor(withoutError), pin, emptyMap(), 1_000)
        assertEquals(199, empty.code)
        assertEquals("", empty.body)

        val nullSuccess = StatusHttps(urlForDummy())
        nullSuccess.input = null
        val success = CoreHttpClient().get(urlFor(nullSuccess), pin, emptyMap(), 1_000)
        assertEquals(200, success.code)
        assertEquals("", success.body)
    }

    @Test
    fun `post handles informational error codes with and without an error stream`() {
        val withError = StatusHttps(urlForDummy())
        withError.code = 199
        withError.error = ByteArrayInputStream("early".toByteArray())
        val body = CoreHttpClient().post(urlFor(withError), pin, emptyMap(), ByteArray(0), 1_000)
        assertEquals(199, body.code)
        assertEquals("early", body.body)

        val withoutError = StatusHttps(urlForDummy())
        withoutError.code = 199
        withoutError.error = null
        val empty = CoreHttpClient().post(urlFor(withoutError), pin, emptyMap(), ByteArray(0), 1_000)
        assertEquals(199, empty.code)
        assertEquals("", empty.body)

        val nullSuccess = StatusHttps(urlForDummy())
        nullSuccess.input = null
        val success = CoreHttpClient().post(urlFor(nullSuccess), pin, emptyMap(), ByteArray(0), 1_000)
        assertEquals(200, success.code)
        assertEquals("", success.body)
    }

    @Test
    fun `post reads a success body and an empty error stream`() {
        val success = RecordingHttps(urlForDummy())
        success.input = ByteArrayInputStream("ok".toByteArray())
        val url = urlFor(success)
        val result = CoreHttpClient().post(url, pin, emptyMap(), "body".toByteArray(), 1_000)
        assertEquals(200, result.code)
        assertEquals("ok", result.body)
        assertEquals("body", success.written.toString(Charsets.UTF_8.name()))

        val failure = RecordingHttps(urlForDummy())
        failure.code = 502
        failure.error = null
        val failed = CoreHttpClient().post(urlFor(failure), pin, emptyMap(), ByteArray(0), 1_000)
        assertEquals(502, failed.code)
        assertEquals("", failed.body)

        val withBody = RecordingHttps(urlForDummy())
        withBody.code = 502
        withBody.error = ByteArrayInputStream("bad".toByteArray())
        val errorBody = CoreHttpClient().post(urlFor(withBody), pin, emptyMap(), ByteArray(0), 1_000)
        assertEquals(502, errorBody.code)
        assertEquals("bad", errorBody.body)

        val emptySuccess = RecordingHttps(urlForDummy())
        emptySuccess.input = null
        val empty = CoreHttpClient().post(urlFor(emptySuccess), pin, emptyMap(), ByteArray(0), 1_000)
        assertEquals("", empty.body)
    }

    private class StatusHttps(url: URL) : HttpsURLConnection(url) {
        var code = 200
        var input: InputStream? = ByteArrayInputStream(ByteArray(0))
        var error: InputStream? = null
        var onRequestProperty: (() -> Unit)? = null

        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy(): Boolean = false
        override fun getCipherSuite(): String = "TLS"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate>? = null
        override fun getResponseCode(): Int = code
        override fun getInputStream(): InputStream? = input
        override fun getErrorStream(): InputStream? = error
        override fun getOutputStream(): OutputStream = object : OutputStream() {
            override fun write(b: Int) {}
        }
        override fun setRequestProperty(key: String?, value: String?) {
            onRequestProperty?.invoke()
            super.setRequestProperty(key, value)
        }
    }

    private class RecordingHttps(url: URL) : HttpsURLConnection(url) {
        var code = 200
        var input: InputStream? = ByteArrayInputStream(ByteArray(0))
        var error: InputStream? = null
        val written = ByteArrayOutputStream()

        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy(): Boolean = false
        override fun getCipherSuite(): String = "TLS"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate>? = null
        override fun getResponseCode(): Int = code
        override fun getInputStream(): InputStream? = input
        override fun getErrorStream(): InputStream? = error
        override fun getOutputStream(): OutputStream = written
    }
}
