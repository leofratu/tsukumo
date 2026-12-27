package app.tsukumo.live.webrtc.dialect

internal object GeminiDialect : LiveDialect {
    override val id = "gemini"
    override val profile = LiveProfile(
        clientChannel = "events",
        // Gemini abre su propio canal con la misma etiqueta y manda por ahí
        // todos sus eventos, también `function_call`.
        serverChannel = "events",
        offersVideo = false,
        waitsForReady = true,
        relaysTools = true,
        appRunsConversation = true,
    )

    override fun newCodec(): LiveCodec = GeminiCodec(cancellable = true)
}
