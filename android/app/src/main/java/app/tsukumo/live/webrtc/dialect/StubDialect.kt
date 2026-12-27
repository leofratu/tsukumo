package app.tsukumo.live.webrtc.dialect

import app.tsukumo.live.webrtc.LiveWebRtcSession

/** Servidor de prueba local. No está en el registro: Core no lo confirma. */
internal object StubDialect : LiveDialect {
    override val id = "stub"
    override val profile = LiveProfile(
        clientChannel = LiveWebRtcSession.DATA_CHANNEL_LABEL,
        serverChannel = null,
        // La sesión no lo lee: el video lo decide el proveedor guardado.
        offersVideo = true,
        waitsForReady = false,
        relaysTools = false,
        appRunsConversation = false,
    )

    override fun newCodec(): LiveCodec = GeminiCodec(cancellable = false)
}
