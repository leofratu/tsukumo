package app.tsukumo.live.webrtc.dialect

/** Lo que la sesión necesita saber de un proveedor antes de hablar con él. */
internal data class LiveProfile(
    /** Etiqueta del canal de datos que abre la app. */
    val clientChannel: String,
    /** Canal que se adopta del servidor; null si no se adopta ninguno. */
    val serverChannel: String?,
    /** La oferta lleva video. */
    val offersVideo: Boolean,
    /** La orden guardada espera a que el proveedor avise que está listo. */
    val waitsForReady: Boolean,
    /** La app recibe las llamadas a herramientas y las reenvía a Core. */
    val relaysTools: Boolean,
    /**
     * La app lleva la conversación: prueba de la palabra clave y su pista
     * remota, cierre por silencio, despedida, renovación y respuesta local a
     * `terminar_conversacion` y `no_es_para_mi`.
     */
    val appRunsConversation: Boolean,
)

internal interface LiveDialect {
    val id: String
    val profile: LiveProfile

    /** Uno por sesión. */
    fun newCodec(): LiveCodec
}
