package app.tsukumo.live.webrtc.dialect

internal object LiveDialects {
    /** Proveedores que Core puede confirmar. */
    val all: List<LiveDialect> = listOf(GeminiDialect, OpenAiDialect)

    /** Con un proveedor desconocido no se espera, no se adopta ni se habilita nada. */
    private val unknown = LiveProfile(
        clientChannel = "events",
        serverChannel = null,
        offersVideo = false,
        waitsForReady = false,
        relaysTools = false,
        appRunsConversation = false,
    )

    fun find(id: String): LiveDialect? = all.firstOrNull { it.id == id }

    /** Sin Core la sesión habla con el servidor de prueba. */
    fun profile(usesCoreCap: Boolean, provider: String): LiveProfile {
        if (!usesCoreCap) return StubDialect.profile
        return find(provider)?.profile ?: unknown
    }

    /** Con Gemini la oferta no lleva video. OpenAI sí. */
    fun includeVideoForProvider(provider: String): Boolean =
        profile(usesCoreCap = true, provider = provider).offersVideo

    /** Sin Core o con un proveedor desconocido no se cancela por el canal. */
    fun newCodec(usesCoreCap: Boolean, provider: String): LiveCodec {
        val dialect = if (usesCoreCap) find(provider) else null
        return (dialect ?: StubDialect).newCodec()
    }
}
