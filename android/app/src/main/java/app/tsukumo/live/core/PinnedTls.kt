package app.tsukumo.live.core

import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Trusts a server only when the leaf public key matches [pin].
 * An empty issuer list keeps the platform CA store out of the decision.
 */
object PinnedTls {
    fun trustManager(pin: String): X509TrustManager {
        val expected = CertificatePin.normalize(pin) ?: throw CertificateException(PinFailure.MESSAGE)
        return object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("no client auth")
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull() ?: throw CertificateException("empty chain")
                val actual = CertificatePin.ofPublicKey(leaf.publicKey)
                if (!CertificatePin.matches(expected, actual)) {
                    throw CertificateException(PinFailure.MESSAGE)
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
    }

    fun socketFactory(pin: String): SSLSocketFactory {
        val trust = trustManager(pin)
        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf<TrustManager>(trust), SecureRandom())
        return context.socketFactory
    }
}
