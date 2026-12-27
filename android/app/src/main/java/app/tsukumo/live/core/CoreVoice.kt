package app.tsukumo.live.core

/** Quién sirve la voz, con qué dialecto se le habla y en qué idioma, según Core. */
data class CoreVoice(val provider: String, val dialect: String, val idioma: String = IDIOMA_POR_DEFECTO) {
    companion object {
        /** Un Core que no informa idioma habla español. */
        const val IDIOMA_POR_DEFECTO = "es"

        /** Un Core que no informa proveedor es de antes: Gemini. */
        val LEGACY = CoreVoice("gemini", "gemini")

        /** Sin `dialect` vale el nombre del proveedor. Null si no hay proveedor. */
        fun from(body: String): CoreVoice? {
            val provider = JsonMini.stringField(body, "provider")?.trim().orEmpty()
            if (provider.isEmpty()) return null
            val dialect = JsonMini.stringField(body, "dialect")?.trim()?.ifEmpty { null }
            val idioma = JsonMini.stringField(body, "idioma")?.trim()?.ifEmpty { null }
            return CoreVoice(provider, dialect ?: provider, idioma ?: IDIOMA_POR_DEFECTO)
        }
    }
}
