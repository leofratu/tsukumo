package app.tsukumo.live.core

import androidx.test.platform.app.InstrumentationRegistry
import app.tsukumo.live.BuildConfig
import app.tsukumo.live.webrtc.CoreSignalingClient
import app.tsukumo.live.webrtc.OfferMetadata
import app.tsukumo.live.webrtc.idioma.IDIOMA_VOZ_ES
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Assume.assumeTrue
import java.io.File

/**
 * La tablet enrolada pide la sesión a Core por HTTPS con el pin y el token,
 * sin abrir el micrófono. El answer falso no tiene que conectar por ICE.
 *
 * Usa un almacén aparte (directorio propio de prueba y alias de Keystore de
 * prueba): nunca toca `core-enrollment.v1` ni la clave real de la app.
 *
 * Argumentos: core_url, core_pin, core_token, expect_max.
 */
class CoreLiveSessionDeviceTest {
    @Test
    fun enrolledDevicePostsTheOfferAndCloses() {
        val args = InstrumentationRegistry.getArguments()
        // Solo corre contra un Core real si se pasan sus argumentos; en la
        // tablet compartida se salta para no usar red ni servicios reales.
        assumeTrue(
            "requiere core_url, core_pin, core_token y expect_max de un Core real",
            !args.getString("core_url").isNullOrBlank() &&
                !args.getString("core_pin").isNullOrBlank() &&
                !args.getString("core_token").isNullOrBlank() &&
                !args.getString("expect_max").isNullOrBlank(),
        )
        val url = requireArg(args.getString("core_url"), "core_url")
        val pin = requireArg(args.getString("core_pin"), "core_pin")
        val token = requireArg(args.getString("core_token"), "core_token")
        val expectMax = requireArg(args.getString("expect_max"), "expect_max").toInt()
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val protectedContext = app.createDeviceProtectedStorageContext()
        val directory = File(protectedContext.cacheDir, TEST_DIRECTORY)
        assertNotEquals(protectedContext.filesDir, directory)
        directory.deleteRecursively()
        val cipher = AndroidTokenCipher(protectedContext, TEST_ALIAS)
        val store = EnrollmentStore(directory, cipher)
        try {
            val session = EnrollmentSession(
                checkHealth = { base, pinned -> CoreHttpClient().checkHealth(base, pinned) },
                probeEvents = { base, pinned, deviceToken ->
                    CoreHttpClient().probeEvents(base, pinned, deviceToken)
                },
                store = store,
            )
            val saved = session.enroll(url, pin, token)
            assertTrue("$saved", saved is EnrollResult.Saved)
            val stored = checkNotNull(store.load())
            assertEquals(token, stored.token)
            val client = CoreSignalingClient(
                base = stored.baseUrl,
                pin = stored.pin,
                token = stored.token,
                clientVersion = BuildConfig.VERSION_NAME,
                idioma = IDIOMA_VOZ_ES,
                quotaText = { "provider_quota" },
            )
            val result = client.exchangeOffer(OFFER, OfferMetadata(mode = "station"))
            assertEquals(expectMax, result.maxSeconds)
            assertTrue(result.sessionId.isNotBlank())
            assertTrue(result.answerSdp.startsWith("v=0"))
            client.closeLiveSession(result.sessionId)
        } finally {
            runCatching { store.delete() }
            runCatching { cipher.deleteKey() }
            directory.deleteRecursively()
        }
    }

    private fun requireArg(value: String?, name: String): String {
        if (value.isNullOrBlank()) error("falta $name")
        return value
    }

    private companion object {
        const val TEST_DIRECTORY = "core-enrollment-device-test"
        const val TEST_ALIAS = "core_device_token_test"
        const val OFFER = "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"
    }
}
