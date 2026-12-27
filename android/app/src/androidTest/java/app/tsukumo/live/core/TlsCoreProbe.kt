package app.tsukumo.live.core

import android.util.Base64
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.net.InetAddress
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket

/**
 * Servidor TLS falso local para contar consultas de salud y conexiones del
 * cableado real de CoreLink. El certificado y la clave son de prueba, fijos y
 * sin valor fuera de este test.
 */
internal class TlsCoreProbe : Closeable {
    private val running = AtomicBoolean(true)
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val server: SSLServerSocket
    private val accept: Thread
    val requests = CopyOnWriteArrayList<Pair<String, String>>()
    val pin: String
    val base: String

    init {
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(
                ByteArrayInputStream(Base64.decode(CERT_DER_BASE64, Base64.DEFAULT)),
            ) as X509Certificate
        val key = KeyFactory.getInstance("RSA").generatePrivate(
            PKCS8EncodedKeySpec(Base64.decode(KEY_DER_BASE64, Base64.DEFAULT)),
        )
        pin = CertificatePin.ofPublicKey(cert.publicKey)
        val keyStore = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry("core", key, PASSWORD.toCharArray(), arrayOf(cert))
        }
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        managers.init(keyStore, PASSWORD.toCharArray())
        val ssl = SSLContext.getInstance("TLS")
        ssl.init(managers.keyManagers, null, SecureRandom())
        server = ssl.serverSocketFactory.createServerSocket(
            0,
            16,
            InetAddress.getByName("127.0.0.1"),
        ) as SSLServerSocket
        base = "https://127.0.0.1:${server.localPort}"
        accept = Thread({
            while (running.get()) {
                try {
                    val socket = server.accept()
                    sockets += socket
                    Thread({ serve(socket) }, "tls-core-probe").apply {
                        isDaemon = true
                        start()
                    }
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
        }, "tls-core-probe-accept").apply {
            isDaemon = true
            start()
        }
    }

    fun count(path: String): Int = requests.count { it.second == path }

    fun awaitRequests(path: String, expected: Int, timeoutMs: Long = 3_000L) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (count(path) >= expected) return
            Thread.sleep(10)
        }
        throw AssertionError("no llegaron $expected peticiones a $path: $requests")
    }

    private fun serve(socket: Socket) {
        runCatching {
            socket.use { client ->
                val input = client.getInputStream()
                val header = readHeaders(input)
                val line = header.lineSequence().firstOrNull().orEmpty()
                val parts = line.split(' ')
                val method = parts.getOrElse(0) { "" }
                val path = parts.getOrElse(1) { "" }
                requests += method to path
                when (path) {
                    "/v1/health" -> {
                        val body = "ok".toByteArray()
                        client.getOutputStream().apply {
                            write(
                                ("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n" +
                                    "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n")
                                    .toByteArray(Charsets.ISO_8859_1),
                            )
                            write(body)
                            flush()
                        }
                    }
                    "/v1/live/events" -> {
                        client.getOutputStream().apply {
                            write(
                                ("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n" +
                                    "Cache-Control: no-cache\r\n\r\n")
                                    .toByteArray(Charsets.ISO_8859_1),
                            )
                            flush()
                        }
                        runCatching {
                            while (input.read() >= 0) {
                                // El stream sigue abierto hasta que el cliente corta.
                            }
                        }
                    }
                    else -> {
                        client.getOutputStream().apply {
                            write(
                                "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                    .toByteArray(Charsets.ISO_8859_1),
                            )
                            flush()
                        }
                    }
                }
            }
        }
    }

    private fun readHeaders(input: java.io.InputStream): String {
        val out = java.io.ByteArrayOutputStream()
        var matched = 0
        val marker = byteArrayOf(13, 10, 13, 10)
        while (matched < 4 && out.size() < 16_384) {
            val value = input.read()
            if (value < 0) break
            out.write(value)
            matched = when {
                value.toByte() == marker[matched] -> matched + 1
                value.toByte() == marker[0] -> 1
                else -> 0
            }
        }
        return out.toString(Charsets.ISO_8859_1.name())
    }

    override fun close() {
        running.set(false)
        runCatching { server.close() }
        for (socket in sockets) runCatching { socket.close() }
        accept.join(1_000)
    }

    private companion object {
        const val PASSWORD = "changeit"
        const val KEY_DER_BASE64 =
            "MIIEvgIBADANBgkqhkiG9w0BAQEFAASCBKgwggSkAgEAAoIBAQCe7NzELBikT3w1+hXW7lxQeIoyBPBbkfz" +
                "Xhbh8sIIzdejn96jA8PE0cDVxEo8QuDlj03PdZoM1VXT3eUIrkuqP4iVEShJ7xJJsaYQZKLJfKlNa8U0Rl" +
                "L1dRpYfDqMkI5/Yt8fnudurDb+AJGqHVc0asfU05WGLCZJfSB/cNILwgvqATdWkW3Vtf6E2gAdsuLfDepN" +
                "TS0+OGxJtjsyNJ96lgMge4Gohf5Fetl9/xZBAsb5HQAAnsNpY9fza03gzQq2jWvmWEoE06QbyH8hLOI1iV" +
                "fSItzI1KyKaBjLrPFKJBAA2Hr2avqD7Boe0oudEj1tcSCJLn5oOppH/zeygYHBpAgMBAAECggEALnIIvugo" +
                "N3TnVxsEYPD+V6IyuRWKbSiIHTB+TyqCkqmF7K0LS3/e7jVQ2P/Ugc1lMFBuzyiTdfXInj544SUpme08eO2" +
                "w4yz6oeZgbb3gC0HiZHSa0mWGxgjH/MGZWglzQLHNIWLG2QHGkpuR6oVf0MprYA8dZ7Xfais47HEIR2N5n" +
                "EF9WrPbgfywVDfv+qqhWJUNZ9YgVtZhsRq9/Q5MdX2D10/5XMkqQrgHh/oOCJltjNISwxTAStoSuPYETRH" +
                "MbRwAbR+eyDRsCH/ZVcuXYz5kTvnFqldeA3CUAdKAMLga9V4paH+B9Sy3bQqGdLnkwPxVgIzgnZeYL6HQgv" +
                "o3hQKBgQDcB/YO0Bce02hRhSCgFbhZu+NnodadkxQuOiiVIH+eljCZ/ILQWL+eJngYZsjMVPVR0RlvSGA0c" +
                "XsAcYCrv14dq7L/6vjuQkRo9tIgFvdJADMNkTnHa4d1jzt9cXQ4bvTsI7CHJNukzI+UIrhzX0J5Nasist7L" +
                "O+UzqyPiZuitwwKBgQC457GyAJYAhtCIqQPsfAD+zpsPc8Ovrp3vILHCm5u7lA1D7FevFFrBTI5ImDKXG+2" +
                "HT4OxWYpsrRRJc/CHJgjDrpCasAEuprwIAJI2t7zfuc6mCv1qThHcZpGQI5PCpQ/YNmWfEVkszE8ISmUNiP1" +
                "cwl3gnaBu4B5b6/s1xhvqYwKBgQCN9mT/cas5LFVmI2rFXr4ux1cVigmaaUbf/I4qiWlNvMFm2NDd9CTNuS" +
                "xLMiXkD/yn6S1r61qG+6DMzG6kYTgsFJfNHqG1t/PDdVxlb+vkochOvKB21h3z75IGgajmsFA9+1juGQ3N6" +
                "l3Iyg4QAio1YjckkBvHLMHY8FaawKLnWQKBgBEpmEnAWiv0V3jHz1Bs9h6wiJ33jctJtukSLM22ac8QX+b" +
                "VEhJzHjVg6Lf+QHvcIMD1dXDJsdqCeiaTN1kkA54+Hrfs7D8rRLqtauTfSw2tDmxFCt6KHohJkOtDEhz3+y" +
                "+DZQ1Nq+xHjnJjjVujQnkQpWwK1XBVJxw7HBcSq1anAoGBALNrX1ppDCa6/NJQJwcKDoGbnAbdaS3YwMJH" +
                "h/tKIY3ggxK6CfDnFPh3aIIDbtK+Q+yR7+QkVfXJqPry9z/LpeubkibG4LLtJDLYhLwCp0gdWL70L0N2yy2" +
                "Xqt2k9E9JHrRce5wwZZUmukmRTy+QgVa0I66XtX1o8IpgrawDLD4b"
        const val CERT_DER_BASE64 =
            "MIIC+TCCAeGgAwIBAgIUOp7TbmHrREz53DOSWRPTR72dufAwDQYJKoZIhvcNAQELBQAwFDESMBAGA1UEAwwJ" +
                "MTI3LjAuMC4xMB4XDTI2MTIyMzIwMDUxNloXDTM2MTIyMDIwMDUxNlowFDESMBAGA1UEAwwJMTI3LjAuMC4x" +
                "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAnuzcxCwYpE98NfoV1u5cUHiKMgTwW5H814W4fLCC" +
                "M3Xo5/eowPDxNHA1cRKPELg5Y9Nz3WaDNVV093lCK5Lqj+IlREoSe8SSbGmEGSiyXypTWvFNEZS9XUaWHw6j" +
                "JCOf2LfH57nbqw2/gCRqh1XNGrH1NOVhiwmSX0gf3DSC8IL6gE3VpFt1bX+hNoAHbLi3w3qTU0tPjhsSbY7M" +
                "jSfepYDIHuBqIX+RXrZff8WQQLG+R0AAJ7DaWPX82tN4M0Kto1r5lhKBNOkG8h/ISziNYlX0iLcyNSsimgYy" +
                "6zxSiQQANh69mr6g+waHtKLnRI9bXEgiS5+aDqaR/83soGBwaQIDAQABo0MwQTAdBgNVHQ4EFgQU0BAUkvoO" +
                "9BuLPznnzp7BMc3N6AcwDwYDVR0TAQH/BAUwAwEB/zAPBgNVHREECDAGhwR/AAABMA0GCSqGSIb3DQEBCwUA" +
                "A4IBAQCXtUMuWfkBCgR57ctRCNZ+X6aCdEJcDpjWgMjpWuzf/yvVfdepVSgSDjL74a2KEjx3/dLMKbU8gW9p" +
                "82WjcsAROlzDTym8JDcnT6t/zLsUcNZhegX4i8YAl473eyAp89Tyiu9La3eS7X5NO62Hoy+6zc+y+euTBfi" +
                "9+Sq9sJSvrZvKK79vVzxwvKpgROP7y6XpUJuvqLyBAie3rFAJJnt+sqcFcN7iNV/+a5IYs4tWByv1v9uifRAu" +
                "RTb06B5TONWnwZfJNn/0em88jYnP3Zf9n0vJqNg6NfJnVTDJuTIiY9rdcnp08IZdBiH6smAdgRrmfVudZW8rI" +
                "EG6Wb7kigFW"
    }
}
