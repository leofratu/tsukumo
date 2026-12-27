package app.tsukumo.live.webrtc

import android.content.Context
import app.tsukumo.live.R
import app.tsukumo.live.core.CoreEnrollmentState
import app.tsukumo.live.core.JsonMini
import app.tsukumo.live.webrtc.dialect.LiveDialects
import java.util.concurrent.atomic.AtomicBoolean

enum class LiveSignalingRoute {
    CORE,
    STUB,
    LOCAL,
}

/**
 * Enrolado en Core: la sesión sale por Core, también en release y sin el
 * ajuste de desarrollo. Sin enrolamiento se conserva el stub solo en debug.
 */
fun selectLiveSignalingRoute(
    enrolledInCore: Boolean,
    debugBuild: Boolean,
    stubSettingEnabled: Boolean,
): LiveSignalingRoute {
    if (enrolledInCore) return LiveSignalingRoute.CORE
    if (debugBuild && stubSettingEnabled) return LiveSignalingRoute.STUB
    return LiveSignalingRoute.LOCAL
}

/**
 * Ruta y aviso de una detección. [missingEnrollment] es cierto solo cuando no
 * hay registro utilizable y tampoco hay otra ruta (el stub de depuración):
 * ahí la app tiene que sonar NACK y pedir que se registre la tablet.
 */
data class LiveRouteDecision(
    val route: LiveSignalingRoute,
    val missingEnrollment: Boolean,
)

fun decideLiveRoute(
    state: CoreEnrollmentState,
    debugBuild: Boolean,
    stubSettingEnabled: Boolean,
): LiveRouteDecision {
    val route = selectLiveSignalingRoute(state.usable, debugBuild, stubSettingEnabled)
    return LiveRouteDecision(
        route = route,
        missingEnrollment = route == LiveSignalingRoute.LOCAL,
    )
}

internal object SessionCap {
    const val STUB_FALLBACK_SECONDS = 900L

    fun limitSeconds(coreSession: Boolean, reportedMaxSeconds: Int?): Long {
        if (coreSession) {
            require(reportedMaxSeconds != null && reportedMaxSeconds > 0) {
                "Core no devolvio max_seconds"
            }
            return reportedMaxSeconds.toLong()
        }
        val reported = reportedMaxSeconds ?: STUB_FALLBACK_SECONDS.toInt()
        require(reported > 0)
        return reported.toLong()
    }
}

/** Un cierre que falló no se vuelve a intentar. */
internal class SingleClose {
    private val sent = AtomicBoolean(false)

    /** @return false si el cierre ya se intentó. */
    fun run(block: () -> Unit): Boolean {
        if (!sent.compareAndSet(false, true)) return false
        block()
        return true
    }
}

/**
 * El parlante queda mudo durante el vaciado y la guarda de eco. Después la
 * sesión real lo abre.
 */
/** El canal remoto que se cierra sin un fallo de ICE es un fin normal. */
internal fun remoteChannelCloseIsNormal(iceFailed: Boolean): Boolean = !iceFailed

/**
 * `interaction.connected` solo existe en la conversacion Gemini de Core. Con
 * el stub local o con otro proveedor no se espera, aunque el plazo de espera
 * siga cubriendo el caso de que nunca llegue.
 */
internal fun awaitsInteractionConnected(usesCoreCap: Boolean, liveProvider: String): Boolean =
    LiveDialects.profile(usesCoreCap, liveProvider).waitsForReady

/**
 * Gemini abre su propio DataChannel con el mismo label `events` y manda por
 * ahí todos sus eventos, también `function_call`. Ese canal se adopta con el
 * mismo observador que el del cliente. Cualquier otro label se ignora.
 */
internal fun isServerEventsChannel(provider: String, label: String): Boolean =
    label == LiveDialects.profile(usesCoreCap = true, provider = provider).serverChannel

/**
 * Con dos canales, el cierre no es simetrico: los eventos solo llegan por el
 * canal del servidor, asi que su cierre termina la sesion siempre. Solo el
 * cierre del canal del cliente con el del servidor abierto deja seguir.
 */
internal fun sessionEndsOnChannelClose(fromServer: Boolean, otherChannelOpen: Boolean): Boolean =
    fromServer || !otherChannelOpen

/** Resuelve un texto de pantalla en el idioma de Android. */
typealias TextoPantalla = (id: Int, args: Array<out Any>) -> String

internal fun Context.textoPantalla(): TextoPantalla = { id, args ->
    if (args.isEmpty()) getString(id) else getString(id, *args)
}

internal val textoSinRecursos: TextoPantalla = { id, _ -> "string:$id" }

/** Mensaje que ve el dueño cuando el proveedor rechaza por cupo. */
internal fun quotaMessage(texto: TextoPantalla): String =
    texto(R.string.session_error_quota, emptyArray())

internal fun peerConnectTimeout(texto: TextoPantalla): String =
    texto(R.string.session_error_peer_connect_timeout, emptyArray())

internal fun ringResidualMessage(texto: TextoPantalla): String =
    texto(R.string.session_error_ring_residual, emptyArray())

internal fun shouldSendInteractionCancel(fromServer: Boolean): Boolean = !fromServer

internal fun releaseSessionClose(
    cancel: () -> Unit,
    finishFeeder: () -> Unit,
    countDownLatch: () -> Unit,
    releaseWakeLock: () -> Unit,
) {
    runCatching { cancel() }
    runCatching { finishFeeder() }
    runCatching { countDownLatch() }
    runCatching { releaseWakeLock() }
}

/** Null si la app sabe hablar [dialect]. */
internal fun unknownDialect(provider: String, dialect: String, texto: TextoPantalla): String? = when {
    LiveDialects.find(dialect) != null -> null
    dialect == provider -> texto(R.string.session_error_unknown_provider, arrayOf(dialect))
    else -> texto(R.string.session_error_unknown_dialect, arrayOf(dialect, provider))
}

/** La oferta ya se armó para [offered]: si Core habla otro, su answer no se aplica. */
internal fun dialectMismatch(
    provider: String,
    offered: String,
    answered: String?,
    texto: TextoPantalla,
): String? {
    if (answered == null || answered == offered) return null
    return unknownDialect(provider, answered, texto)
        ?: texto(R.string.session_error_dialect_changed, arrayOf(answered, offered))
}

/**
 * Null si Core confirmó el proveedor esperado. Un valor ausente no coincide:
 * la sesión no aplica el answer.
 */
internal fun providerMismatch(expected: String, actual: String?, texto: TextoPantalla): String? {
    val got = actual?.trim().orEmpty()
    if (got == expected) return null
    val shown = got.ifEmpty { texto(R.string.session_error_provider_none, emptyArray()) }
    return texto(R.string.session_error_provider_mismatch, arrayOf(expected, shown))
}

internal object RemotePlayback {
    fun speakerMuted(playResponseAudio: Boolean, liveFrameIndex: Int, unmuteDelayMs: Int): Boolean {
        if (!playResponseAudio) return true
        if (liveFrameIndex <= 0) return true
        return (liveFrameIndex - 1) * 10 < unmuteDelayMs
    }
}
