package app.tsukumo.live.webrtc

import app.tsukumo.live.webrtc.dialect.GeminiDialect
import app.tsukumo.live.webrtc.dialect.LiveEvent

/** Las pruebas de políticas escriben el mensaje del canal; aquí se traduce. */
private fun wireEvents(type: String, source: String?, streamId: String?): List<LiveEvent> {
    val fields = listOfNotNull(
        """"event_type":"$type"""",
        source?.let { """"source":"$it"""" },
        streamId?.let { """"stream_id":"$it"""" },
    )
    return GeminiDialect.newCodec().decode(fields.joinToString(",", "{", "}")).events
}

internal fun ConversationIdlePolicy.onEvent(type: String, source: String?, streamId: String?) {
    wireEvents(type, source, streamId).forEach(::onEvent)
}

internal fun ConversationTrialPolicy.onEvent(type: String, source: String?) {
    wireEvents(type, source, streamId = null).forEach(::onEvent)
}
