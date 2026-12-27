package app.tsukumo.live.core

import android.content.Context
import app.tsukumo.live.ajustes.Settings

private const val KEY_CORE_PROVIDER = "core_provider"
private const val KEY_CORE_DIALECT = "core_dialect"
private const val KEY_CORE_IDIOMA = "core_idioma"

/** Lo último que informó Core; sin nada guardado, Gemini. */
fun Settings.coreVoice(context: Context): CoreVoice {
    val prefs = prefs(context)
    val provider = prefs.getString(KEY_CORE_PROVIDER, null) ?: return CoreVoice.LEGACY
    return CoreVoice(
        provider,
        prefs.getString(KEY_CORE_DIALECT, null) ?: provider,
        prefs.getString(KEY_CORE_IDIOMA, null) ?: CoreVoice.IDIOMA_POR_DEFECTO,
    )
}

fun Settings.setCoreVoice(context: Context, voice: CoreVoice) {
    prefs(context).edit()
        .putString(KEY_CORE_PROVIDER, voice.provider)
        .putString(KEY_CORE_DIALECT, voice.dialect)
        .putString(KEY_CORE_IDIOMA, voice.idioma)
        .apply()
}
