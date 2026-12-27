package app.tsukumo.live.webrtc.dialect

import app.tsukumo.live.core.JsonMini
import app.tsukumo.live.webrtc.LiveToolCall
import app.tsukumo.live.webrtc.LiveToolOutcome
import app.tsukumo.live.webrtc.SentFunctionResult
import app.tsukumo.live.webrtc.TranscriptSources
import app.tsukumo.live.webrtc.functionResultEvent
import app.tsukumo.live.webrtc.interactionCancelEvent
import app.tsukumo.live.webrtc.isTranscribedLiveEvent
import app.tsukumo.live.webrtc.liveEventDisposition
import app.tsukumo.live.webrtc.liveEventType
import app.tsukumo.live.webrtc.liveTranscriptText
import app.tsukumo.live.webrtc.parseGeminiFunctionCall
import app.tsukumo.live.webrtc.parseSentFunctionResult

/**
 * Eventos de Gemini. La app lee igual los de cualquier canal; solo
 * [cancellable] cambia entre dialectos.
 */
internal class GeminiCodec(private val cancellable: Boolean) : LiveCodec {
    private val transcriptSources = TranscriptSources()

    override fun decode(text: String): LiveMessage {
        val type = liveEventType(text)
        val transcriptId = JsonMini.stringValue(text, "transcript_id")
        // Se observa en todo mensaje: los deltas heredan la fuente del `start`.
        val source = transcriptSources.observe(transcriptId, JsonMini.stringValue(text, "source"))
        val streamId = JsonMini.stringValue(text, "stream_id")
        val event = when {
            type == "interaction.connected" -> LiveEvent.Ready
            type == "output.audio.start" -> LiveEvent.AudioStart(streamId)
            type == "output.audio.stop" -> LiveEvent.AudioStop(streamId)
            type.startsWith(TRANSCRIPT_PREFIX) -> LiveEvent.Transcript(
                speaker = speakerOf(source),
                phase = phaseOf(type),
                id = transcriptId,
                text = liveTranscriptText(type, text),
            )
            type == "interaction.requires_reconnection" -> LiveEvent.ReconnectRequired
            else -> endOrToolCall(text)
        }
        return LiveMessage(
            wireType = type,
            events = listOfNotNull(event),
            record = if (isTranscribedLiveEvent(type)) LiveRecord(source, streamId) else null,
        )
    }

    private fun endOrToolCall(text: String): LiveEvent? {
        val disposition = liveEventDisposition(text)
        if (disposition.terminal) return LiveEvent.Ended(disposition.failed, disposition.errorCode)
        return parseGeminiFunctionCall(text)?.let { LiveEvent.ToolCall(it) }
    }

    private fun speakerOf(source: String?): Speaker = when (source) {
        "user" -> Speaker.USER
        null -> Speaker.UNKNOWN
        else -> Speaker.ASSISTANT
    }

    private fun phaseOf(type: String): Phase = when {
        type.endsWith(".start") -> Phase.START
        type.endsWith(".delta") -> Phase.DELTA
        type.endsWith(".stop") -> Phase.STOP
        else -> Phase.OTHER
    }

    override fun toolResult(call: LiveToolCall, outcome: LiveToolOutcome): List<String> =
        listOf(functionResultEvent(call.callId, call.name, outcome.isError, outcome.result))

    override fun sentResult(payload: String): SentFunctionResult? = parseSentFunctionResult(payload)

    override fun cancel(): String? = if (cancellable) interactionCancelEvent() else null

    private companion object {
        const val TRANSCRIPT_PREFIX = "output.transcript."
    }
}
