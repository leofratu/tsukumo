package app.tsukumo.live.webrtc

import android.content.Context
import app.tsukumo.live.R
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.Mockito
import org.mockito.stubbing.Answer
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

private val NOMBRES = mapOf(
    R.string.session_error_quota to "session_error_quota",
    R.string.session_error_unknown_provider to "session_error_unknown_provider",
    R.string.session_error_unknown_dialect to "session_error_unknown_dialect",
    R.string.session_error_dialect_changed to "session_error_dialect_changed",
    R.string.session_error_provider_mismatch to "session_error_provider_mismatch",
    R.string.session_error_provider_none to "session_error_provider_none",
    R.string.session_error_peer_connect_timeout to "session_error_peer_connect_timeout",
    R.string.session_error_ring_residual to "session_error_ring_residual",
    R.string.session_error_stub_url_invalid to "session_error_stub_url_invalid",
    R.string.session_error_stub_url_scheme to "session_error_stub_url_scheme",
    R.string.session_error_stub_url_credentials to "session_error_stub_url_credentials",
    R.string.session_error_stub_url_query to "session_error_stub_url_query",
    R.string.session_error_stub_url_host to "session_error_stub_url_host",
)

/** Los `session_error_*` de una carpeta de recursos, tal como los entrega Android. */
internal fun recursosDeSesion(carpeta: String): Map<String, String> {
    val nodos = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(File("src/main/res/$carpeta/strings.xml"))
        .getElementsByTagName("string")
    return (0 until nodos.length)
        .map { nodos.item(it) as Element }
        .filter { it.getAttribute("name").startsWith("session_error_") }
        .associate { it.getAttribute("name") to it.textContent.replace("\\\"", "\"").replace("\\'", "'") }
}

private val ES = recursosDeSesion("values-es")

internal val textoEs: TextoPantalla = { id, args -> String.format(ES.getValue(NOMBRES.getValue(id)), *args) }

/** Un contexto de mentira que responde los textos de sesión en español. */
internal fun responderTextosDeSesion(context: Context) {
    Mockito.`when`(context.getString(anyInt())).thenAnswer { textoEs(it.getArgument(0), emptyArray()) }
    val conHuecos = Answer { llamada ->
        textoEs(llamada.getArgument(0), llamada.arguments.drop(1).map { it as Any }.toTypedArray())
    }
    // `any()` cubre un solo argumento variable: se responde cada cantidad de huecos.
    Mockito.doAnswer(conHuecos).`when`(context).getString(anyInt(), Mockito.any())
    Mockito.doAnswer(conHuecos).`when`(context).getString(anyInt(), Mockito.any(), Mockito.any())
    Mockito.doAnswer(conHuecos).`when`(context).getString(anyInt(), Mockito.any(), Mockito.any(), Mockito.any())
}

// Las mismas llamadas que antes de pasar estos textos a recursos.
internal fun quotaMessage(): String = quotaMessage(textoEs)

internal fun unknownDialect(provider: String, dialect: String): String? =
    unknownDialect(provider, dialect, textoEs)

internal fun dialectMismatch(provider: String, offered: String, answered: String?): String? =
    dialectMismatch(provider, offered, answered, textoEs)

internal fun providerMismatch(expected: String, actual: String?): String? =
    providerMismatch(expected, actual, textoEs)
