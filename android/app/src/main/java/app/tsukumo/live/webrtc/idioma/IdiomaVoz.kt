package app.tsukumo.live.webrtc.idioma

import android.util.Log

/**
 * Lo que depende del idioma de la voz y no es pantalla: lo que se interpreta de
 * lo oído y lo que la app le contesta al modelo. El idioma lo decide Core; la
 * pantalla sigue a Android.
 */
data class IdiomaVoz(
    val codigo: String,
    /** Saludos que pueden ir antes del nombre y no cuentan como habla ajena. */
    val palabrasLlamado: Set<String>,
    /** Resultado de una herramienta que falló. */
    val errorHerramienta: String,
    /** Resultado cuando quien señaliza no ejecuta herramientas. */
    val sinHerramienta: String,
    /** Acuse de `no_es_para_mi`, si se llega a enviar. */
    val entendido: String,
    /** Resultado de la herramienta de despedida. */
    val despedida: String,
)

private val IDIOMAS = listOf(IDIOMA_VOZ_ES).associateBy { it.codigo }

/** Un idioma que la app no conoce usa `es` y lo deja en el registro. */
internal fun idiomaVoz(
    codigo: String,
    avisar: (String) -> Unit = { Log.w("IdiomaVoz", it) },
): IdiomaVoz = IDIOMAS[codigo] ?: IDIOMA_VOZ_ES.also {
    avisar("idioma de voz desconocido «$codigo»; se usa ${it.codigo}")
}
