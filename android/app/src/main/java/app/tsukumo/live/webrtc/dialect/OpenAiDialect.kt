package app.tsukumo.live.webrtc.dialect

internal object OpenAiDialect : LiveDialect {
    override val id = "openai"
    override val profile = LiveProfile(
        clientChannel = "oai-events",
        serverChannel = null,
        offersVideo = true,
        waitsForReady = false,
        relaysTools = false,
        appRunsConversation = false,
    )

    override fun newCodec(): LiveCodec = GeminiCodec(cancellable = false)
}
