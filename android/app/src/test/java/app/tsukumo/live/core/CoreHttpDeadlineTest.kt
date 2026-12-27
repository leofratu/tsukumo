package app.tsukumo.live.core

import app.tsukumo.live.reminders.CoreRemindersClient
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URL
import java.security.cert.Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreHttpDeadlineTest {
    @Test
    fun `an exhausted deadline before connecting throws plazo agotado`() {
        val deadlineMs = 2
        val connection = StatusHttps(urlForDummy())
        connection.onRequestProperty = {
            val target = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deadlineMs.toLong() + 5)
            while (System.nanoTime() < target) Thread.yield()
        }
        val error = assertThrows(IOException::class.java) {
            CoreHttpClient().get(urlFor(connection), pin, mapOf("X" to "y"), 1_000, deadlineMs)
        }
        assertEquals("plazo agotado", error.message)
    }

    @Test
    fun `a total deadline also bounds a blocked connect and body read`() {
        assertBounded {
            val blockedConnect = BlockingHttps(urlForDummy(), blockConnect = true)
            CoreHttpClient(connectTimeoutMs = 5_000).post(
                urlFor(blockedConnect),
                pin,
                emptyMap(),
                "x".toByteArray(),
                5_000,
                300,
            )
        }
        assertBounded {
            val blockedBody = BlockingHttps(urlForDummy(), blockConnect = false)
            CoreHttpClient(connectTimeoutMs = 5_000).get(
                urlFor(blockedBody),
                pin,
                emptyMap(),
                5_000,
                300,
            )
        }
    }

    @Test
    fun `the reminder action timeout is the constant used for the post deadline`() {
        assertEquals(10_000, CoreRemindersClient.ACTION_TIMEOUT_MS)
    }

    @Test
    fun `a total deadline also bounds connection and read timeouts`() {
        val connection = RecordingHttps(urlForDummy())
        CoreHttpClient().get(urlFor(connection), pin, emptyMap(), 10_000, 3_000)
        assertTrue(connection.connectTimeout in 1..3_000)
        assertTrue(connection.readTimeout in 1..3_000)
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

    private class BlockingHttps(url: URL, private val blockConnect: Boolean) : HttpsURLConnection(url) {
        val released = CountDownLatch(1)
        @Volatile private var disconnected = false

        private fun await() {
            released.await(3, TimeUnit.SECONDS)
            if (disconnected) throw IOException("desconectado")
        }

        override fun connect() {
            if (blockConnect) await()
        }

        override fun disconnect() {
            disconnected = true
            released.countDown()
        }

        override fun usingProxy(): Boolean = false
        override fun getCipherSuite(): String = "TLS"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate>? = null
        override fun getResponseCode(): Int = 200
        override fun getOutputStream(): OutputStream = object : OutputStream() {
            override fun write(b: Int) {}
        }
        override fun getInputStream(): InputStream = object : InputStream() {
            override fun read(): Int {
                await()
                return -1
            }
        }
        override fun getErrorStream(): InputStream? = null
    }

    private fun assertBounded(block: () -> Unit) {
        val started = System.currentTimeMillis()
        var failed = false
        try {
            block()
        } catch (_: Exception) {
            failed = true
        }
        val elapsed = System.currentTimeMillis() - started
        assertTrue("terminó en ${elapsed}ms", elapsed < 1_200)
        assertTrue("no lanzó error al vencer el plazo", failed)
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
