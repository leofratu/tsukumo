package app.tsukumo.live.webrtc

import android.os.SystemClock
import android.util.Log
import app.tsukumo.live.core.JsonMini
import app.tsukumo.live.webrtc.dialect.LiveCodec
import app.tsukumo.live.webrtc.dialect.LiveEvent
import app.tsukumo.live.webrtc.dialect.LiveProfile
import app.tsukumo.live.webrtc.dialect.Phase
import app.tsukumo.live.webrtc.dialect.Speaker
import app.tsukumo.live.webrtc.idioma.IDIOMA_VOZ_ES
import app.tsukumo.live.webrtc.idioma.IdiomaVoz
import java.text.Normalizer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Lleva cada mensaje del canal de datos a las políticas, la transcripción, las
 * herramientas y el cierre. Uno por sesión y sin hilos ni candados propios:
 * corre en el hilo que llama a [onMessage].
 */
internal class LiveEventDispatcher(
    private val codec: LiveCodec,
    private val profile: LiveProfile,
    private val scheduler: ScheduledExecutorService,
    private val feeder: HandoverFeeder,
    private val trialPolicy: ConversationTrialPolicy?,
    private val idlePolicy: ConversationIdlePolicy?,
    private val trialWiring: TrialAudioWiring?,
    private val toolRelay: ToolRelay?,
    private val eventStats: SessionEventStats,
    private val report: SessionReport,
    private val transcript: () -> SessionTranscript?,
    private val closed: AtomicBoolean,
    private val sessionDone: CountDownLatch,
    private val serverEnded: AtomicBoolean,
    private val closeFailure: AtomicReference<String?>,
    private val interactionConnectedAtNs: AtomicLong,
    private val sendDataChannelText: (String, (Boolean) -> Unit) -> Unit,
    private val closeWith: (wire: String, message: String) -> Unit,
    private val idioma: IdiomaVoz = IDIOMA_VOZ_ES,
) {
    private val channelLabel = profile.clientChannel
    private val goodbyeStarted = AtomicBoolean(false)

    /** Textos de la persona que han llegado, y cuántos había en la última llamada de cada orden. */
    private var userTexts = 0
    private val textsAtLastCall = HashMap<String, Int>()

    fun onMessage(text: String) {
        val message = codec.decode(text)
        val type = message.wireType
        if (type.isNotEmpty()) {
            eventStats.onEvent(type)
            Log.i(LiveWebRtcSession.TAG, "$channelLabel event type=$type")
        }
        if (LiveEvent.Ready in message.events) {
            // El proveedor ya acepta la orden: se puede vaciar el
            // anillo y, con el vaciado, arranca la prueba.
            interactionConnectedAtNs.compareAndSet(0L, System.nanoTime())
            feeder.noteInteractionConnected()
            trialPolicy?.onConnected()
        }
        message.record?.let { record ->
            // La transcripcion de depuracion guarda el
            // evento completo: el campo de texto no esta
            // verificado contra la API real.
            transcript()?.event(
                type = type,
                source = record.source,
                streamId = record.streamId,
                raw = text,
            )
        }
        message.events.forEach { event ->
            when (event) {
                LiveEvent.Ready -> Unit
                is LiveEvent.AudioStart -> onTrialAudioStart(event.streamId)
                is LiveEvent.AudioStop -> onTrialAudioStop(event.streamId)
                is LiveEvent.Transcript -> {
                    trialPolicy?.onEvent(event)
                    idlePolicy?.onEvent(event)
                    onTrialUserTranscript(event)
                    noteUserText(event)
                }
                LiveEvent.ReconnectRequired -> {
                    // Todavía no hay reconexión: se registra y se cierra ordenado.
                    report.put("requires_reconnection", true)
                    closeWith(ConversationCloseReason.RECONNECTION.wire, type)
                }
                is LiveEvent.Ended -> {
                    if (event.failed) {
                        if (closeFailure.compareAndSet(null, event.code ?: "error")) {
                            Log.i(LiveWebRtcSession.TAG, liveErrorLogLine(event.code))
                        }
                    }
                    serverEnded.set(true)
                    // El código es texto del servidor: no se clasifica.
                    closeWith(
                        ConversationCloseReason.OTHER.wire,
                        event.code ?: type.ifEmpty { "evento terminal" },
                    )
                }
                is LiveEvent.ToolCall -> onToolCall(event.call)
            }
        }
    }

    private fun onTrialAudioStart(streamId: String?) {
        val wiring = trialWiring
        if (wiring != null) {
            wiring.onAudioStart(streamId)
            return
        }
        trialPolicy?.onEvent(LiveEvent.AudioStart(streamId))
        idlePolicy?.onEvent(LiveEvent.AudioStart(streamId))
    }

    private fun onTrialAudioStop(streamId: String?) {
        val wiring = trialWiring
        if (wiring != null) {
            wiring.onAudioStop(streamId)
            return
        }
        idlePolicy?.onEvent(LiveEvent.AudioStop(streamId))
    }

    private fun onTrialUserTranscript(event: LiveEvent.Transcript) {
        val wiring = trialWiring ?: return
        if (event.speaker != Speaker.USER) return
        when {
            event.phase == Phase.DELTA && !event.text.isNullOrEmpty() ->
                wiring.onUserTranscript(event.id, event.text)
            event.phase == Phase.STOP -> wiring.onUserTranscriptClose(event.id)
        }
    }

    private fun noteUserText(event: LiveEvent.Transcript) {
        if (event.speaker == Speaker.USER && event.phase == Phase.DELTA && !event.text.isNullOrBlank()) {
            userTexts++
        }
    }

    /**
     * La orden tal como Core compara lo que dejó pendiente: aparato, acción y
     * valor sin tildes, mayúsculas ni espacios de más. Nunca más fina que la
     * suya: una orden que la app no reconociera iría sin señal.
     */
    private fun orderKey(call: LiveToolCall): String {
        val action = JsonMini.stringValue(call.argumentsJson, "accion").orEmpty()
        val value = JsonMini.stringValue(call.argumentsJson, "valor").orEmpty()
        val plain = Normalizer.normalize(value, Normalizer.Form.NFKD)
            .replace(COMBINING_MARKS, "")
            .lowercase()
            // U+0085 es espacio para Core y no para `isWhitespace`.
            .map { if (it.isWhitespace() || it == '\u0085') ' ' else it }
            .joinToString("")
            .split(' ')
            .filter { it.isNotEmpty() }
            .joinToString(" ")
        return listOf(toolKey(call), action, plain).joinToString("\u0000")
    }

    private fun onTrialNotAddressed() {
        trialWiring?.onNotAddressed()
    }

    private fun onTrialRealFunction() {
        trialWiring?.onRealFunction()
    }

    /**
     * El cierre ya está decidido: la app lo pidió o la sesión terminó por la
     * conexión o el audio. La despedida no cuenta: la sesión sigue viva y una
     * orden que llega mientras Tsukumo se despide se ejecuta.
     */
    private fun closing(): Boolean = closed.get() || sessionDone.count == 0L

    private fun scheduleGoodbyeClose() {
        val startedMs = SystemClock.elapsedRealtime()
        val gate = GoodbyeAudioGate()
        fun poll() {
            if (closed.get()) return
            val decision = gate.decide(
                nowMs = SystemClock.elapsedRealtime(),
                startedAtMs = startedMs,
                audioStreaming = idlePolicy?.audioStreaming() == true,
            )
            if (decision == GoodbyeDecision.CLOSE) {
                closeWith(ConversationCloseReason.GOODBYE.wire, "despedida")
                return
            }
            runCatching {
                scheduler.schedule({ poll() }, GOODBYE_AUDIO_POLL_MS, TimeUnit.MILLISECONDS)
            }
        }
        poll()
    }

    private fun answerLocalTool(call: LiveToolCall, result: String) {
        val outcome = LiveToolOutcome(isError = false, result = result, httpStatus = null)
        codec.toolResult(call, outcome).forEach(::sendToolResult)
    }

    private fun sendToolResult(payload: String) {
        sendDataChannelText(payload) { sent -> if (sent) eventStats.onFunctionResultSent() }
    }

    private fun onToolCall(call: LiveToolCall) {
        val route = if (profile.appRunsConversation) {
            geminiToolRoute(call.name)
        } else {
            GeminiLocalTool.RELAY
        }
        transcript()?.functionCall(call.name, call.argumentsJson)
        eventStats.onFunctionCallReceived()
        when (route) {
            GeminiLocalTool.NOT_ADDRESSED -> {
                // Lo oído no iba dirigido: no prueba
                // que le hablaran y no mueve la casa.
                trialPolicy?.onNotAddressed()
                idlePolicy?.onNotAddressed()
                onTrialNotAddressed()
                eventStats.onNotAddressedToolReceived()
                if (sendNotAddressedResult()) {
                    answerLocalTool(call, idioma.entendido)
                }
            }
            GeminiLocalTool.GOODBYE -> {
                // Una herramienta pedida prueba que
                // la orden iba dirigida a Tsukumo.
                trialPolicy?.onFunctionCall()
                onTrialRealFunction()
                // La app la ejecuta: nunca va a `/tool`. Repetida, no se
                // vuelve a contestar.
                if (goodbyeStarted.compareAndSet(false, true)) {
                    answerLocalTool(call, idioma.despedida)
                    scheduleGoodbyeClose()
                }
            }
            GeminiLocalTool.RELAY -> {
                if (closing()) {
                    toolRelay?.reject(call, ::sendToolResult)
                    return
                }
                trialPolicy?.onFunctionCall()
                onTrialRealFunction()
                // onToolCall se registra solo si el relay
                // acepta la orden: un duplicado en vuelo no
                // saca al original de pendingTools.
                // Core pregunta antes de ciertas acciones y necesita saber si
                // la persona habló desde entonces. Sin llamada anterior al
                // misma orden, o sin ninguna transcripción en la sesión, no se sabe
                // y no se manda. La transcripción puede llegar después de la
                // llamada: entonces cuenta para la siguiente.
                val order = if (call.name == DISPOSITIVO_TOOL) orderKey(call) else null
                val userSpoke = order?.let(textsAtLastCall::get)
                    ?.takeIf { userTexts > 0 }
                    ?.let { userTexts > it }
                toolRelay?.handle(
                    call = call.copy(userSpoke = userSpoke),
                    onAccepted = {
                        if (order != null) textsAtLastCall[order] = userTexts
                        idlePolicy?.onToolCall(call.callId)
                    },
                ) { payload ->
                    try {
                        sendToolResult(payload)
                    } finally {
                        idlePolicy?.onToolResult(call.callId)
                    }
                }
            }
        }
    }

    private companion object {
        /** La despedida revisa cada tanto si ya hay audio y si terminó. */
        const val GOODBYE_AUDIO_POLL_MS = 100L

        val COMBINING_MARKS = Regex("\\p{M}+")
    }
}
