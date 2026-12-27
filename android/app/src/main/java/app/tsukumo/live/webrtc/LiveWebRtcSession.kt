package app.tsukumo.live.webrtc

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import app.tsukumo.live.BuildConfig
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.webrtc.dialect.LiveDialects
import app.tsukumo.live.webrtc.dialect.LiveEvent
import app.tsukumo.live.webrtc.dialect.LiveProfile
import app.tsukumo.live.webrtc.idioma.IdiomaVoz
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.MediaConstraints
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpTransceiver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * El resultado de la sesion lleva la copia final del reporte, la misma que
 * `saveReport` guarda y que va al log. Los campos de cierre se escriben en el
 * `finally`, despues de crear el resultado provisional, asi que devolverla es
 * lo unico que evita perderlos.
 */
internal fun finalizeSessionResult(
    result: LiveWebRtcSession.SessionResult,
    finalSnapshot: JSONObject,
): LiveWebRtcSession.SessionResult = result.copy(report = finalSnapshot)

/**
 * Sesion WebRTC de la app real (tarea 1.7), creada exclusivamente en el instante
 * de la palabra clave:
 * - Crea `RTCPeerConnection` al vuelo con transceiver de audio (`sendrecv`, sin
 *   pista hasta conectar), transceiver de video (`sendonly` en Station, listo
 *   para `replaceTrack` en fase 4) y canal de datos `events` con Gemini, o
 *   `oai-events` con el stub y con OpenAI.
 * - Genera oferta SDP + ICE local; exige `m=audio sendrecv`, canal de datos,
 *   `m=video sendonly` cuando corresponde y un candidato ICE. Si falta algo,
 *   regenera la oferta una vez antes de fallar sin llamar al servidor.
 * - Usa el camino de inyeccion PCM de 1.5 (`io.github.webrtc-sdk:android:150.7871.10`:
 *   `AudioBufferCallback` + `setAudioRecordEnabled(false/true)` + pista remota
 *   deshabilitada durante el vaciado del anillo real y los 300 ms siguientes).
 * - Al terminar el vaciado detiene el detector de wake word en el mismo hilo,
 *   abre `VOICE_COMMUNICATION` y, al cerrar la sesion, limpia WebRTC y restaura
 *   el audio para que `WakeWordService` reanude la escucha.
 */
class LiveWebRtcSession(
    private val context: Context,
    private val config: Config,
    private val frameSource: HandoverFeeder.RingFrameSource,
    private val signalingClient: SdpSignalingClient,
    private val stateMachine: LiveSessionStateMachine,
    private val onStopDetector: () -> Unit,
    private val onStatus: (String) -> Unit = {},
) {
    data class Config(
        val sampleRate: Int = HandoverFeeder.DEFAULT_SAMPLE_RATE,
        val enableAec: Boolean = true,
        val includeVideoTransceiver: Boolean = true,
        val maxRingDelayMs: Int = HandoverFeeder.DEFAULT_MAX_RING_DELAY_MS,
        val speakerUnmuteDelayMs: Int = HandoverFeeder.DEFAULT_SPEAKER_UNMUTE_DELAY_MS,
        /**
         * Duracion acotada en vivo para verificacion contra el stub local
         * (por defecto 3 s para que `/complete` verifique el vaciado y el traspaso).
         * Con `null`, queda abierto hasta llamar a [close].
         */
        val liveDurationMs: Int? = DEFAULT_STUB_LIVE_DURATION_MS,
        val detectorReadChunkBytes: Int = 0,
        val iceGatherTimeoutMs: Long = 3_000L,
        val connectTimeoutMs: Long = 30_000L,
        val preRollMs: Int = 1500,
        /** La respuesta de Core se oye. */
        val playResponseAudio: Boolean = true,
        /** Proveedor que Core debe confirmar. El stub local no lo usa. */
        val liveProvider: String = "gemini",
        /** Cómo hablarle a ese proveedor; null si se llama como él. */
        val liveDialect: String? = null,
        /** Idioma de la voz: qué se interpreta de lo oído y qué se le contesta al modelo. */
        val idioma: IdiomaVoz,
        /**
         * Solo la palabra clave abre una conversación a prueba: una sesión de
         * pantalla o una reconexión ya confirmada no se cierran por silencio
         * de no dirigidos. Sin defecto: cada llamador declara de dónde sale la
         * sesión, para que una ruta nueva no herede la prueba por accidente.
         */
        val sessionOrigin: SessionOrigin,
        /** Plazos de la prueba; los tests de dispositivo los acortan. */
        val trialMs: Long = 15_000L,
        val trialExtensionMs: Long = 5_000L,
        val trialRecentTranscriptMs: Long = 3_000L,
        val trialHardCapMs: Long = 25_000L,
        /** Silencio sin actividad antes de cerrar una conversacion Gemini. */
        val idleMs: Long = ConversationIdlePolicy.DEFAULT_IDLE_MS,
        /** Nivel de API de la plataforma; inyectable solo para pruebas. */
        val platformSdkInt: Int = Build.VERSION.SDK_INT,
        /** El test cierra el canal local para simular el CLOSED remoto. */
        val onDataChannel: ((DataChannel) -> Unit)? = null,
        /** Corre cuando el PeerConnection, el audio y el wakelock ya se soltaron. */
        val onLocalResourcesReleased: (() -> Unit)? = null,
    )

    data class SessionResult(
        val ok: Boolean,
        val sessionId: String?,
        val detectorStopped: Boolean,
        val error: String?,
        val report: JSONObject,
    )

    private val closed = AtomicBoolean(false)
    private val serverEnded = AtomicBoolean(false)
    private val closeFailure = AtomicReference<String?>(null)
    private val sessionDoneLatch = CountDownLatch(1)
    private val sessionIdRef = AtomicReference<String?>(null)
    private val dataChannelGuard = DataChannelGuard()
    private val eventStats = SessionEventStats()
    private val coreClose = SingleClose()
    private val dialect = config.liveDialect ?: config.liveProvider
    private val codec = LiveDialects.newCodec(signalingClient.usesCoreCap, dialect)
    private val closeReasonRef = AtomicReference<String?>(null)
    /** Transcripción de depuración; null en release (no se crea la carpeta). */
    @Volatile private var transcript: SessionTranscript? = null

    fun sessionId(): String? = sessionIdRef.get()

    private val pendingCloseId = AtomicReference<String?>(null)
    private val sessionIdLock = Any()
    private val waitLock = Any()
    private val waits = mutableListOf<CountDownLatch>()

    private class SessionEnded(message: String) : Exception(message)

    private val sdpExchange = SdpExchange(config, closed, ::track) { SessionEnded("sesion cerrada") }

    /** Guarda un cierre SSE llegado antes de conocer el `session_id`. */
    fun notePendingClose(sessionId: String) {
        val id = sessionId.trim()
        val current = synchronized(sessionIdLock) {
            pendingCloseId.set(id)
            sessionIdRef.get()
        }
        if (current != null && current == id) close("cierre pendiente")
    }

    private val feederRef = AtomicReference<HandoverFeeder?>(null)
    private val interactionConnectedAtNs = AtomicLong(0L)
    private val renewalRef = AtomicReference<SessionRenewal?>(null)
    private val wakeLockGate = Any()
    private var sessionWakeLock: PowerManager.WakeLock? = null

    /** Solicita el cierre de la sesion en curso (seguro desde cualquier hilo). */
    fun close(reason: String = "cierre solicitado") {
        closeReasonRef.compareAndSet(null, classifyCloseReason(reason))
        if (!closed.compareAndSet(false, true)) return
        renewalRef.get()?.onClosed()
        releaseSessionClose(
            cancel = {
                if (shouldSendInteractionCancel(serverEnded.get())) {
                    codec.cancel()?.let { sendDataChannelText(it) }
                }
            },
            finishFeeder = { feederRef.get()?.finish() },
            countDownLatch = {
                sessionDoneLatch.countDown()
                synchronized(waitLock) {
                    waits.forEach { it.countDown() }
                }
            },
            releaseWakeLock = { releaseSessionWakeLock() },
        )
        runCatching { stateMachine.beginClosing(reason) }
    }

    private fun sendDataChannelText(payload: String, onResult: (Boolean) -> Unit = {}) {
        val sentResult = codec.sentResult(payload)
        if (sentResult != null) {
            transcript?.functionResult(sentResult.name, sentResult.isError, sentResult.result)
        }
        dataChannelGuard.send(payload, onResult)
    }

    private fun track(latch: CountDownLatch): CountDownLatch {
        synchronized(waitLock) {
            if (closed.get()) latch.countDown() else waits.add(latch)
        }
        return latch
    }

    /** Un fallo de ICE o del feeder gana. Un cierre pedido es fin normal. */
    private fun ensureStillRunning(attempt: Attempt) {
        attempt.iceFailure.get()?.let { error(it) }
        attempt.feederFailure.get()?.let { error(it) }
        if (closed.get()) throw SessionEnded("sesion cerrada")
    }

    private fun closeWith(wire: String, message: String) {
        closeReasonRef.compareAndSet(null, wire)
        close(message)
    }

    private fun rememberSessionId(id: String) {
        val pending = synchronized(sessionIdLock) {
            sessionIdRef.set(id)
            pendingCloseId.get()
        }
        if (pending != null && pending == id) close("cierre pendiente")
    }

    fun run(): SessionResult {
        val attempt = newAttempt()
        val outcome = try {
            converse(attempt)
            sessionResult(attempt, thrown = null)
        } catch (t: Throwable) {
            sessionResult(attempt, thrown = t)
        } finally {
            cleanUp(attempt)
        }
        return finalizeSessionResult(outcome, attempt.finalSnapshot ?: attempt.report.snapshot())
    }

    /**
     * Lo que un [run] va llenando. La limpieza y el resultado leen de aquí,
     * haya llegado la sesión hasta donde haya llegado.
     */
    private class Attempt(
        val triggerNs: Long,
        val startedAtMs: Long,
        val communicationAudio: CommunicationAudio,
        val remoteTrackRef: AtomicReference<MediaStreamTrack?>,
        val resources: LiveResources,
    ) {
        val report = SessionReport()
        val detectorStopped = AtomicBoolean(false)
        val dataChannelOpened = AtomicBoolean(false)
        val serverDataChannelOpened = AtomicBoolean(false)
        val feederStats = AtomicReference<HandoverStats?>(null)
        val feederFailure = AtomicReference<String?>(null)
        val iceFailure = AtomicReference<String?>(null)
        var sessionId: String? = null
        var trialGate: TrialAudioGate? = null
        var finalSnapshot: JSONObject? = null
    }

    /** Lo que se arma en el disparo, antes de tener conexión. */
    private class Voice(
        val scheduler: ScheduledExecutorService,
        val endController: LiveSessionEndController,
        val profile: LiveProfile,
        val trialGate: TrialAudioGate?,
        val trialPlayout: TrialAudioPlayout,
        val trialPolicy: ConversationTrialPolicy?,
        val feeder: HandoverFeeder,
        val factory: PeerConnectionFactory,
    )

    /** La conexión abierta y lo que escucha sus mensajes. */
    private class Link(
        val pc: PeerConnection,
        val observer: SessionConnectionObserver,
        val connectedLatch: CountDownLatch,
        val audioTransceiver: RtpTransceiver,
        val idlePolicy: ConversationIdlePolicy?,
        val trialWiring: TrialAudioWiring?,
    )

    /** Lo que respondió el servidor y el tope que corre desde ahí. */
    private class Terms(
        val exchange: OfferExchangeResult,
        val capSeconds: Long,
        val renewable: Boolean,
    )

    private fun newAttempt(): Attempt {
        val startedAtMs = System.currentTimeMillis()
        val triggerNs = System.nanoTime()
        val communicationAudio = CommunicationAudio(context, config.platformSdkInt)
        val remoteTrackRef = AtomicReference<MediaStreamTrack?>(null)
        val attempt = Attempt(
            triggerNs = triggerNs,
            startedAtMs = startedAtMs,
            communicationAudio = communicationAudio,
            remoteTrackRef = remoteTrackRef,
            resources = LiveResources(dataChannelGuard, communicationAudio, remoteTrackRef),
        )

        attempt.report.apply {
            put("started_at_ms", startedAtMs)
            put("sample_rate", config.sampleRate)
            put("enable_aec", config.enableAec)
            put("include_video_transceiver", config.includeVideoTransceiver)
            put("max_ring_delay_ms", config.maxRingDelayMs)
            put("pre_roll_ms", config.preRollMs)
            put("device_model", Build.MODEL)
            put("android_sdk", Build.VERSION.SDK_INT)
        }

        // Solo depuracion: en release el escritor queda apagado y no se crea
        // siquiera la carpeta. Almacenamiento protegido por dispositivo, que
        // tambien existe antes del primer desbloqueo tras un reinicio.
        transcript = if (BuildConfig.DEBUG) {
            SessionTranscript(
                dir = File(Settings.deviceProtectedFilesDir(context), TRANSCRIPTS_DIR),
                startedAtMs = startedAtMs,
                clock = { SystemClock.elapsedRealtime() },
            )
        } else {
            null
        }
        return attempt
    }

    /**
     * Los pasos de una conversación, todos en el hilo de [run]. Un fallo o un
     * cierre salen por excepción.
     */
    private fun converse(attempt: Attempt) {
        // Antes de abrir la conexión y de pedir sesión a Core, que ya gasta.
        if (signalingClient.usesCoreCap) {
            unknownDialect(config.liveProvider, dialect, context.textoPantalla())?.let { message -> error(message) }
        }
        acquireSessionWakeLock()
        val voice = prepareVoice(attempt)
        val link = openConnection(attempt, voice)
        val offerSdp = createOffer(attempt, link)
        val terms = exchangeSdp(attempt, voice.profile, offerSdp)
        scheduleWatchers(attempt, voice, link, terms)
        connect(attempt, voice, link, terms.exchange)
        attachMicrophone(attempt, voice.factory, link.audioTransceiver)
        val finished = awaitSessionEnd(voice.endController, terms)
        checkEnding(attempt, voice, finished)
        completeSession(attempt, voice.feeder, terms.exchange.sessionId)
    }

    /** Reloj de fin, políticas, feeder y fábrica de WebRTC. */
    private fun prepareVoice(attempt: Attempt): Voice {
        val report = attempt.report
        val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "webrtc-end").apply { isDaemon = true }
        }
        attempt.resources.endScheduler = scheduler
        val endController = LiveSessionEndController(
            graceMs = DISCONNECT_GRACE_MS,
            scheduler = scheduler,
            isAudioCompleted = {
                feederRef.get()?.phase == HandoverFeeder.Phase.COMPLETED
            },
            isUserClosed = { closed.get() },
            onSessionEnd = { sessionDoneLatch.countDown() },
        )
        status("Inicializando WebRTC en el disparo...")
        ensureWebRtcInitialized(context.applicationContext)

        val hwAecSupported = JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported()
        val hwNsSupported = JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported()
        report.put("hw_aec_supported", hwAecSupported)
        report.put("hw_ns_supported", hwNsSupported)

        val admRef = AtomicReference<JavaAudioDeviceModule?>(null)

        // Gemini avisa `interaction.connected` por el canal antes de
        // aceptar la orden; con GPT-Live/stub no hay espera. Ese mismo
        // camino real (Core + Gemini) es el unico con ritmo y saltos;
        // con el stub se sigue enviando todo.
        val asksInteractionConnected = awaitsInteractionConnected(
            usesCoreCap = signalingClient.usesCoreCap,
            liveProvider = dialect,
        )
        val profile = LiveDialects.profile(signalingClient.usesCoreCap, dialect)
        // Compuerta de la pista remota durante la prueba: empieza cerrada
        // y solo suena cuando Gemini demuestra que le hablaron a Tsukumo.
        val trialGate = if (trialApplies(config.sessionOrigin, profile.appRunsConversation)) {
            TrialAudioGate(clockMs = { SystemClock.elapsedRealtime() }, idioma = config.idioma)
        } else {
            null
        }
        attempt.trialGate = trialGate
        // Punto único y serializado: relee compuerta y pedido al aplicar,
        // así un valor viejo no pisa al nuevo entre `onAddTrack` y el feeder.
        val trialPlayout = TrialAudioPlayout(isOpen = { trialGate?.isOpen() ?: true })
        attempt.resources.trialPlayout = trialPlayout
        trialPlayout.setTarget { enabled -> attempt.remoteTrackRef.get()?.setEnabled(enabled) }

        // Prueba de la palabra clave: si nadie le habló a Tsukumo, la
        // sesión se cierra en silencio tras vaciarse el audio guardado.
        val trialPolicy = if (trialApplies(config.sessionOrigin, profile.appRunsConversation)) {
            ConversationTrialPolicy(
                clockMs = { SystemClock.elapsedRealtime() },
                trialMs = config.trialMs,
                extensionMs = config.trialExtensionMs,
                recentTranscriptMs = config.trialRecentTranscriptMs,
                hardCapMs = config.trialHardCapMs,
            )
        } else {
            null
        }
        val feeder = createFeeder(attempt, admRef, asksInteractionConnected, trialPlayout, trialPolicy)
        feederRef.set(feeder)
        val adm = createAudioDeviceModule(attempt, admRef, feeder, hwAecSupported, hwNsSupported)
        return Voice(
            scheduler = scheduler,
            endController = endController,
            profile = profile,
            trialGate = trialGate,
            trialPlayout = trialPlayout,
            trialPolicy = trialPolicy,
            feeder = feeder,
            factory = createFactory(attempt, adm),
        )
    }

    private fun createFeeder(
        attempt: Attempt,
        admRef: AtomicReference<JavaAudioDeviceModule?>,
        asksInteractionConnected: Boolean,
        trialPlayout: TrialAudioPlayout,
        trialPolicy: ConversationTrialPolicy?,
    ) = HandoverFeeder(
        sampleRate = config.sampleRate,
        liveDurationMs = config.liveDurationMs,
        speakerUnmuteDelayMs = config.speakerUnmuteDelayMs,
        ring = frameSource,
        maxRingDelayMs = config.maxRingDelayMs,
        ringPacing = asksInteractionConnected,
        awaitInteractionConnected = asksInteractionConnected,
        // La sesion de voz real compensa la captura del detector; el
        // defecto del feeder es sin ganancia.
        ringGainDb = RingAudioGain.FIXED_GAIN_DB,
        detectorReadChunkBytes = config.detectorReadChunkBytes,
        onStopDetector = {
            if (attempt.detectorStopped.compareAndSet(false, true)) {
                onStopDetector()
            }
        },
        playResponseAudio = config.playResponseAudio,
        texto = context.textoPantalla(),
        setAudioRecordEnabled = { enabled ->
            Log.i(TAG, "adm.setAudioRecordEnabled($enabled)")
            admRef.get()?.setAudioRecordEnabled(enabled)
        },
        setSpeakerMute = { muted ->
            Log.i(TAG, "adm.setSpeakerMute($muted)")
            admRef.get()?.setSpeakerMute(muted)
        },
        setRemotePlayoutEnabled = { enabled -> trialPlayout.setWanted(enabled) },
        onPhaseChanged = { phase ->
            Log.i(TAG, "feeder phase -> $phase")
            // El audio guardado terminó de vaciarse: desde aquí corre
            // el plazo de la prueba, sin gastarlo durante el vaciado.
            if (phase == HandoverFeeder.Phase.HANDOVER_PENDING) {
                trialPolicy?.onDrained()
            }
            stateMachine.onFeederPhase(phase)
            status("Fase audio: $phase")
        },
        onFinished = { stats ->
            attempt.feederStats.set(stats)
            sessionDoneLatch.countDown()
        },
        onFailed = { reason ->
            if (attempt.feederFailure.compareAndSet(null, reason)) {
                stateMachine.fail(reason)
                sessionDoneLatch.countDown()
            }
        },
    )

    private fun createAudioDeviceModule(
        attempt: Attempt,
        admRef: AtomicReference<JavaAudioDeviceModule?>,
        feeder: HandoverFeeder,
        hwAecSupported: Boolean,
        hwNsSupported: Boolean,
    ): JavaAudioDeviceModule {
        val createdAdm = JavaAudioDeviceModule.builder(context.applicationContext)
            .setInputSampleRate(config.sampleRate)
            .setOutputSampleRate(config.sampleRate)
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setUseHardwareAcousticEchoCanceler(config.enableAec && hwAecSupported)
            .setUseHardwareNoiseSuppressor(config.enableAec && hwNsSupported)
            .setAudioBufferCallback { buffer, audioFormat, channelCount, sr, bytesRead, captureTimeNs ->
                feeder.onBuffer(buffer, audioFormat, channelCount, sr, bytesRead, captureTimeNs)
            }
            .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                override fun onWebRtcAudioRecordInitError(msg: String?) {
                    Log.e(TAG, "AudioRecordInitError: $msg")
                    feeder.fail("AudioRecord init: ${msg ?: "sin detalle"}")
                }

                override fun onWebRtcAudioRecordStartError(
                    code: JavaAudioDeviceModule.AudioRecordStartErrorCode?,
                    msg: String?,
                ) {
                    Log.e(TAG, "AudioRecordStartError($code): $msg")
                    feeder.fail("AudioRecord start ($code): ${msg ?: "sin detalle"}")
                }

                override fun onWebRtcAudioRecordError(msg: String?) {
                    Log.e(TAG, "AudioRecordError: $msg")
                    feeder.fail("AudioRecord: ${msg ?: "sin detalle"}")
                }
            })
            .createAudioDeviceModule()
        attempt.resources.adm = createdAdm
        admRef.set(createdAdm)

        // Sin AudioRecord de conversacion y pista remota deshabilitada al inicio.
        // El parlante sigue mudo solo durante el vaciado; despues suena la respuesta.
        createdAdm.setAudioRecordEnabled(false)
        if (RemotePlayback.speakerMuted(config.playResponseAudio, 0, config.speakerUnmuteDelayMs)) {
            createdAdm.setSpeakerMute(true)
        }
        return createdAdm
    }

    private fun createFactory(attempt: Attempt, adm: JavaAudioDeviceModule): PeerConnectionFactory {
        val factoryBuilder = PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
        if (config.includeVideoTransceiver) {
            factoryBuilder.setVideoEncoderFactory(
                DefaultVideoEncoderFactory(
                    /* eglContext = */ null,
                    /* enableIntelVp8Encoder = */ true,
                    /* enableH264HighProfile = */ true,
                ),
            )
        }
        val factory = factoryBuilder.createPeerConnectionFactory()
        attempt.resources.factory = factory
        return factory
    }

    /** Herramientas, políticas de conversación, PeerConnection, canal y transceivers. */
    private fun openConnection(attempt: Attempt, voice: Voice): Link {
        val profile = voice.profile
        val scheduler = voice.scheduler
        val trialPlayout = voice.trialPlayout
        val trialPolicy = voice.trialPolicy
        val connectedLatch = track(CountDownLatch(1))

        if (profile.relaysTools) {
            // Varias herramientas a la vez (otro aparato o `luz` mientras
            // uno responde), pero el relay conserva el orden por aparato.
            attempt.resources.toolExecutor = Executors.newFixedThreadPool(TOOL_POOL_SIZE) { runnable ->
                Thread(runnable, "gemini-tool").apply { isDaemon = true }
            }
        }
        val toolRelay = attempt.resources.toolExecutor?.let { executor ->
            ToolRelay(executor, codec, idioma = config.idioma) { callId, name, arguments, userSpoke ->
                val id = sessionIdRef.get()
                if (id.isNullOrBlank()) {
                    LiveToolOutcome(isError = true, result = config.idioma.errorHerramienta, httpStatus = null)
                } else {
                    signalingClient.submitTool(id, callId, name, arguments, userSpoke)
                }
            }
        }.also { attempt.resources.toolRelay = it }
        val channelLabel = profile.clientChannel
        attempt.report.put("data_channel", channelLabel)

        // Silencio y despedida: solo en la conversación Gemini de Core, que
        // declara `terminar_conversacion` y puede quedarse hablando.
        val idlePolicy = if (profile.appRunsConversation) {
            ConversationIdlePolicy(
                clockMs = { SystemClock.elapsedRealtime() },
                idleMs = config.idleMs,
            )
        } else {
            null
        }

        // Cableado de la compuerta (rutas, plazo, playout y vigilante) en una
        // clase pequeña que se prueba en JVM. Una respuesta en duda o muda
        // solo entra en la política de silencio cuando la compuerta queda
        // abierta de forma definitiva, una sola vez, también con id nulo.
        val trialWiring = voice.trialGate?.let { gate ->
            TrialAudioWiring(
                gate = gate,
                playout = trialPlayout,
                schedule = { delayMs, task ->
                    runCatching {
                        scheduler.schedule({ task() }, delayMs, TimeUnit.MILLISECONDS)
                    }
                },
                clockMs = { SystemClock.elapsedRealtime() },
                isClosed = { closed.get() },
                onIdleStart = { streamId ->
                    idlePolicy?.onEvent(LiveEvent.AudioStart(streamId))
                },
                onIdleStop = { streamId ->
                    idlePolicy?.onEvent(LiveEvent.AudioStop(streamId))
                },
                onDiscard = { streamId -> idlePolicy?.onDiscardedAudio(streamId) },
                onAddressedAudio = { trialPolicy?.onAddressedAudio() },
            )
        }

        val dispatcher = LiveEventDispatcher(
            codec = codec,
            profile = profile,
            scheduler = scheduler,
            feeder = voice.feeder,
            trialPolicy = trialPolicy,
            idlePolicy = idlePolicy,
            trialWiring = trialWiring,
            toolRelay = toolRelay,
            eventStats = eventStats,
            report = attempt.report,
            transcript = { transcript },
            closed = closed,
            sessionDone = sessionDoneLatch,
            serverEnded = serverEnded,
            closeFailure = closeFailure,
            interactionConnectedAtNs = interactionConnectedAtNs,
            sendDataChannelText = ::sendDataChannelText,
            closeWith = ::closeWith,
            idioma = config.idioma,
        )

        val observer = SessionConnectionObserver(
            usesCoreCap = signalingClient.usesCoreCap,
            liveProvider = dialect,
            channelLabel = channelLabel,
            endController = voice.endController,
            connectedLatch = connectedLatch,
            iceFailRef = attempt.iceFailure,
            remoteTrackRef = attempt.remoteTrackRef,
            trialPlayout = trialPlayout,
            dataChannelGuard = dataChannelGuard,
            dispatcher = dispatcher,
            serverEnded = serverEnded,
            dataChannelOpened = attempt.dataChannelOpened,
            serverDataChannelOpened = attempt.serverDataChannelOpened,
            close = { reason -> close(reason) },
        )
        val pc = voice.factory.createPeerConnection(stationRtcConfiguration(), observer)
            ?: error("No se pudo crear PeerConnection")
        attempt.resources.peerConnection = pc

        // Canal de datos, transceiver de audio (sin pista) y video sendonly (Station).
        val dataChannel = pc.createDataChannel(channelLabel, DataChannel.Init()).also { dc ->
            observer.attachClientChannel(dc)
        }
        config.onDataChannel?.invoke(dataChannel)

        val audioTransceiver = pc.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV),
        )
        if (config.includeVideoTransceiver) {
            pc.addTransceiver(
                MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY),
            )
        }
        return Link(
            pc = pc,
            observer = observer,
            connectedLatch = connectedLatch,
            audioTransceiver = audioTransceiver,
            idlePolicy = idlePolicy,
            trialWiring = trialWiring,
        )
    }

    /** Generar oferta + ICE local; si no hay candidatos, reintentar una vez. */
    private fun createOffer(attempt: Attempt, link: Link): String {
        val report = attempt.report
        val (fullOfferSdp, inspection) = sdpExchange.createOfferWithSingleRetry(
            link.pc,
            link.observer.gatherGate,
            link.observer.gatheredCandidates,
        )
        val offerReadyMs = (System.nanoTime() - attempt.triggerNs) / 1_000_000.0
        report.put("offer_ready_ms", offerReadyMs)
        report.put("offer_has_audio", inspection.hasAudio)
        report.put("offer_audio_sendrecv", inspection.audioSendRecv)
        report.put("offer_has_video", inspection.hasVideo)
        report.put("offer_video_sendonly", inspection.videoSendOnly)
        report.put("offer_has_datachannel", inspection.hasDataChannel)
        report.put("offer_ice_candidates", inspection.usableCandidateCount)
        ensureStillRunning(attempt)
        val offerGaps = inspection.requirementGaps(config.includeVideoTransceiver)
        check(offerGaps.isEmpty()) {
            "La oferta SDP no cumple: ${offerGaps.joinToString(", ")}"
        }
        return fullOfferSdp
    }

    private fun exchangeSdp(attempt: Attempt, profile: LiveProfile, offerSdp: String): Terms {
        stateMachine.onOfferCreated()
        status("Intercambiando SDP...")
        val exchange = signalingClient.exchangeOffer(
            offerSdp = offerSdp,
            metadata = OfferMetadata(
                mode = "station",
                codec = "opus",
                sampleRate = config.sampleRate,
                includeVideo = config.includeVideoTransceiver,
                preRollMs = config.preRollMs,
                maxRingDelayMs = config.maxRingDelayMs,
                liveDurationMs = config.liveDurationMs,
            ),
        )
        attempt.sessionId = exchange.sessionId
        rememberSessionId(exchange.sessionId)
        if (signalingClient.usesCoreCap) {
            val mismatch = providerMismatch(config.liveProvider, exchange.provider, context.textoPantalla())
                ?: dialectMismatch(config.liveProvider, dialect, exchange.dialect, context.textoPantalla())
            mismatch?.let { message -> error(message) }
        }
        val capSeconds = SessionCap.limitSeconds(signalingClient.usesCoreCap, exchange.maxSeconds)
        val renewable = profile.appRunsConversation && exchange.renewable
        attempt.report.put("session_id", exchange.sessionId)
        attempt.report.put("max_seconds", capSeconds)
        attempt.report.put("renewable", renewable)
        return Terms(exchange, capSeconds, renewable)
    }

    /** Renovación o vencimiento, silencio y prueba de la palabra clave, todo en el reloj de fin. */
    private fun scheduleWatchers(attempt: Attempt, voice: Voice, link: Link, terms: Terms) {
        val report = attempt.report
        val scheduler = voice.scheduler
        val exchange = terms.exchange
        val capSeconds = terms.capSeconds
        val idlePolicy = link.idlePolicy
        val trialWiring = link.trialWiring
        val trialPolicy = voice.trialPolicy
        if (terms.renewable) {
            attempt.resources.renewExecutor = Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "live-renew").apply { isDaemon = true }
            }
            val renew = SessionRenewal(
                renewable = true,
                initialCapSeconds = capSeconds,
                clockMs = { SystemClock.elapsedRealtime() },
                schedule = { delayMs, task ->
                    runCatching { scheduler.schedule(task, delayMs, TimeUnit.MILLISECONDS) }
                },
                dispatchNetwork = { task -> runCatching { attempt.resources.renewExecutor?.execute(task) } },
                renew = { signalingClient.renewSession(exchange.sessionId) },
                onExtended = { maxSeconds ->
                    report.put("max_seconds", maxSeconds)
                    report.incrementInt("renewal_count")
                    status("Sesion renovada hasta $maxSeconds s")
                    refreshSessionWakeLock()
                },
                onExpired = { wire -> closeWith(wire, "vencimiento de la sesion ($wire)") },
            )
            renewalRef.set(renew)
            renew.start()
        } else if (signalingClient.usesCoreCap) {
            scheduler.schedule({
                if (!closed.get()) closeWith(ConversationCloseReason.EXPIRED.wire, "max_seconds=$capSeconds")
            }, capSeconds, TimeUnit.SECONDS)
        }
        if (idlePolicy != null) {
            scheduler.scheduleAtFixedRate({
                if (closed.get()) return@scheduleAtFixedRate
                val reason = idlePolicy.idleCloseReason() ?: return@scheduleAtFixedRate
                closeWith(reason.wire, "silencio de ${config.idleMs / 1000} s")
            }, IDLE_POLL_MS, IDLE_POLL_MS, TimeUnit.MILLISECONDS)
        }
        if (trialPolicy != null) {
            scheduler.scheduleWithFixedDelay({
                if (closed.get()) return@scheduleWithFixedDelay
                // Ni mientras Tsukumo habla, ni con una respuesta en duda,
                // ni entre el stop que superó la prueba y su aviso a la
                // política: una orden real no puede cerrarse por no dirigida.
                if (trialWiring?.mustHoldTrialClose() == true) return@scheduleWithFixedDelay
                val reason = trialPolicy.closeReason() ?: return@scheduleWithFixedDelay
                closeWith(reason.wire, "palabra clave sin respuesta dirigida")
            }, TRIAL_POLL_MS, TRIAL_POLL_MS, TimeUnit.MILLISECONDS)
        }
        if (trialWiring != null) {
            // Vigilante: resuelve una duda vencida y reaplica el playout.
            scheduler.scheduleAtFixedRate({
                if (closed.get()) return@scheduleAtFixedRate
                trialWiring.watchdog()
            }, TRIAL_WATCHDOG_MS, TRIAL_WATCHDOG_MS, TimeUnit.MILLISECONDS)
        }
    }

    /** Aplica la respuesta, espera ICE/DTLS y pasa el audio del sistema a conversación. */
    private fun connect(attempt: Attempt, voice: Voice, link: Link, exchange: OfferExchangeResult) {
        stateMachine.onAnswerReceived(exchange.sessionId)
        ensureStillRunning(attempt)

        sdpExchange.setRemoteDescriptionBlocking(
            link.pc,
            SessionDescription(SessionDescription.Type.ANSWER, exchange.answerSdp),
        )
        ensureStillRunning(attempt)

        status("Esperando conexion ICE/DTLS...")
        val connected = link.connectedLatch.await(config.connectTimeoutMs, TimeUnit.MILLISECONDS)
        ensureStillRunning(attempt)
        if (!connected) {
            error(peerConnectTimeout(context.textoPantalla()))
        }
        val iceConnectMs = (System.nanoTime() - attempt.triggerNs) / 1_000_000.0
        attempt.report.put("ice_connect_ms", iceConnectMs)
        stateMachine.onConnected()
        // Desde CONNECTED corre el plazo para esperar `interaction.connected`.
        voice.feeder.notePeerConnected()
        // El silencio cuenta desde que la conversación está conectada.
        link.idlePolicy?.onConnected()

        ensureStillRunning(attempt)
        attempt.communicationAudio.enter(attempt.report)
        ensureStillRunning(attempt)
    }

    /**
     * Adjuntar la pista dispara initRecording + startRecording con
     * useAudioRecord=false y arranca el vaciado del anillo real del detector.
     */
    private fun attachMicrophone(
        attempt: Attempt,
        factory: PeerConnectionFactory,
        audioTransceiver: RtpTransceiver,
    ) {
        val constraints = buildAudioConstraints(config.enableAec)
        val audioSource = factory.createAudioSource(constraints)
        attempt.resources.audioSource = audioSource
        val audioTrack = factory.createAudioTrack("assistant-audio", audioSource)
        attempt.resources.audioTrack = audioTrack
        audioTrack.setEnabled(true)
        check(audioTransceiver.sender.setTrack(audioTrack, false)) {
            "No se pudo adjuntar AudioTrack al transceiver"
        }
    }

    /** Devuelve `false` si venció el tope de espera sin que la sesión terminara. */
    private fun awaitSessionEnd(endController: LiveSessionEndController, terms: Terms): Boolean {
        // Con renovación la conversación dura lo que haga falta: el cierre
        // llega por silencio, despedida, botón o vencimiento. Sin ella se
        // conserva el tope local de siempre.
        var finished = false
        if (terms.renewable) {
            while (!closed.get() && !sessionDoneLatch.await(1, TimeUnit.SECONDS)) {
                // Sigue la conversación.
            }
            finished = sessionDoneLatch.count == 0L
        } else {
            val waitTimeoutSec = if (signalingClient.usesCoreCap) {
                terms.capSeconds + 20
            } else {
                config.liveDurationMs?.let { (it / 1000L) + (config.maxRingDelayMs / 1000L) + 15L }
                    ?: DEFAULT_MAX_SESSION_SECONDS
            }
            finished = sessionDoneLatch.await(waitTimeoutSec, TimeUnit.SECONDS)
        }
        endController.cancelPending()
        return finished
    }

    /** Lanza si la sesión terminó por un fallo o con el audio a medias sin que nadie la cerrara. */
    private fun checkEnding(attempt: Attempt, voice: Voice, finished: Boolean) {
        val report = attempt.report
        val feeder = voice.feeder
        attempt.feederFailure.get()?.let { error(it) }
        attempt.iceFailure.get()?.let { error(it) }
        val phaseAtEnd = feeder.phase
        val audioCompleted = phaseAtEnd == HandoverFeeder.Phase.COMPLETED
        if (!audioCompleted && phaseAtEnd != HandoverFeeder.Phase.FAILED) {
            feeder.finish()
        }
        if (!closed.get() && !audioCompleted && phaseAtEnd != HandoverFeeder.Phase.FAILED) {
            val stats = attempt.feederStats.get() ?: feeder.snapshotStats()
            report.put("feeder", statsToJson(stats))
            report.put("truncated", true)
            report.put("feeder_phase_at_end", phaseAtEnd.name)
            val why = voice.endController.truncationReason()
                ?: if (!finished) {
                    "sesion truncada: timeout esperando el fin del audio"
                } else {
                    "sesion truncada en fase $phaseAtEnd"
                }
            error(why)
        }
    }

    /** Reporta las estadísticas del feeder; el stub local devuelve su verificación. */
    private fun completeSession(attempt: Attempt, feeder: HandoverFeeder, sessionId: String) {
        val report = attempt.report
        // Deja salir los ultimos paquetes RTP en vuelo antes de cerrar.
        Thread.sleep(250)

        val stats = attempt.feederStats.get() ?: feeder.snapshotStats()
        val statsJson = statsToJson(stats)
        report.put("feeder", statsJson)
        report.put("data_channel_opened", attempt.dataChannelOpened.get())
        report.put("detector_stopped_during_handover", attempt.detectorStopped.get())

        val stubSummary = runCatching {
            signalingClient.completeSession(sessionId, statsJson)
        }.getOrElse { err ->
            Log.w(TAG, "completeSession fallo: ${err.message}")
            JSONObject().put("error", err.message ?: "error")
        }
        if (stubSummary != null) {
            report.put("stub", stubSummary)
        }
    }

    /**
     * El único sitio donde se decide cómo terminó la sesión: sin [thrown]
     * llegó al final, con [SessionEnded] la cerraron y lo demás es un fallo.
     */
    private fun sessionResult(attempt: Attempt, thrown: Throwable?): SessionResult {
        val report = attempt.report
        val ended = thrown as? SessionEnded
        val crash = thrown?.takeIf { it !is SessionEnded }
        val failure = if (crash == null) {
            closeFailure.get()
        } else {
            "${crash.javaClass.simpleName}: ${crash.message}".also { msg ->
                Log.e(TAG, "Error en sesion WebRTC", crash)
                stateMachine.fail(msg)
            }
        }
        report.put("ok", failure == null)
        if (ended != null) report.put("ended", ended.message ?: "sesion cerrada")
        if (failure != null) report.put("error", failure)
        status(
            when {
                crash != null -> "Error WebRTC: ${crash.message}"
                ended != null -> "Sesion WebRTC cerrada"
                failure == null -> "Sesion WebRTC completada (session=${attempt.sessionId})"
                else -> "Sesion WebRTC cerrada por error.code=$failure"
            },
        )
        return SessionResult(
            ok = failure == null,
            sessionId = attempt.sessionId,
            detectorStopped = attempt.detectorStopped.get(),
            error = failure,
            report = report.snapshot(),
        )
    }

    /** Cierre en orden fijo, haya llegado la sesión hasta donde haya llegado. */
    private fun cleanUp(attempt: Attempt) {
        try {
            stateMachine.beginClosing("limpieza")
            runCatching { renewalRef.getAndSet(null)?.onClosed() }
            // Los contadores RTP hacen JNI y esperan: se recogen fuera del
            // candado del reporte y solo el resultado entra en él.
            val rtpCounters = runCatching { collectRtpAudioCounters(attempt.resources.peerConnection) }.getOrNull()
            runCatching { reportClosing(attempt, rtpCounters) }
            attempt.resources.release()
            releaseSessionWakeLock()
            runCatching { config.onLocalResourcesReleased?.invoke() }
            val id = attempt.sessionId
            if (id != null && signalingClient.usesCoreCap) closeInCore(id)
            // El reporte recien queda completo tras la limpieza: se toma la
            // copia final aqui y el resultado la devuelve tal cual, igual que
            // saveReport y el log.
            val snapshot = attempt.report.snapshot()
            attempt.finalSnapshot = snapshot
            saveReport(snapshot)
            Log.i(TAG, "WEBRTC_SESSION_REPORT=$snapshot")
        } finally {
            // La transcripcion de depuracion termina con el motivo de
            // cierre y su escritor se apaga; un fallo nunca bloquea el cierre.
            runCatching {
                transcript?.close(closeReasonRef.get() ?: ConversationCloseReason.OTHER.wire)
            }
            transcript = null
            // Pase lo que pase con cualquier paso de la limpieza, la sesión no queda en CLOSING.
            stateMachine.resetToIdle("sesion cerrada")
        }
    }

    /** Lo que solo se sabe al terminar: contadores, motivo de cierre y tiempos. */
    private fun reportClosing(attempt: Attempt, rtpCounters: RtpAudioCounters?) {
        val report = attempt.report
        val triggerNs = attempt.triggerNs
        if (rtpCounters != null) {
            report.put("rtp_audio_packets_sent", rtpCounters.packetsSent)
            report.put("rtp_audio_bytes_sent", rtpCounters.bytesSent)
            report.put("rtp_audio_packets_received", rtpCounters.packetsReceived)
            report.put("rtp_audio_bytes_received", rtpCounters.bytesReceived)
        }
        report.put("data_channel_opened", attempt.dataChannelOpened.get())
        report.put("server_data_channel_opened", attempt.serverDataChannelOpened.get())
        report.put("close_reason", closeReasonRef.get() ?: ConversationCloseReason.OTHER.wire)
        report.put(
            "events_by_type",
            JSONObject().apply { eventStats.counts().forEach { (type, value) -> put(type, value) } },
        )
        report.put("function_call_received", eventStats.functionCallsReceived())
        report.put("function_result_sent", eventStats.functionResultsSent())
        report.put("not_addressed_tool_received", eventStats.notAddressedToolsReceived())
        attempt.trialGate?.let { gate ->
            report.put("trial_audio_discarded", gate.discardedResponses())
            report.put("trial_audio_opened_by_call", gate.openedByCall())
            report.put("trial_audio_opened_by_doubt", gate.openedByDoubt())
        }
        val interactionNs = interactionConnectedAtNs.get()
        if (interactionNs > 0L) {
            report.put(
                "interaction_connected_ms",
                (interactionNs - triggerNs) / 1_000_000.0,
            )
        }
        val feederAtEnd = feederRef.get()
        val drainNs = feederAtEnd?.drainStartedAtNs ?: 0L
        if (drainNs > 0L) {
            report.put(
                "ring_drain_started_ms",
                (drainNs - triggerNs) / 1_000_000.0,
            )
        }
        feederAtEnd?.drainGateReason?.let { report.put("ring_drain_started_by", it) }
    }

    private fun closeInCore(sessionId: String) {
        Thread({
            coreClose.run {
                runCatching { signalingClient.closeLiveSession(sessionId) }
                    .onFailure { err -> Log.w(TAG, "cierre Core no reintentado: ${err.message}") }
            }
        }, "core-close").apply {
            isDaemon = true
            start()
        }
    }

    private fun buildAudioConstraints(enableAec: Boolean): MediaConstraints {
        val v = if (enableAec) "true" else "false"
        return MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", v))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", v))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", v))
            mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", v))
            mandatory.add(MediaConstraints.KeyValuePair("googTypingNoiseDetection", "false"))
        }
    }

    private fun saveReport(report: JSONObject) {
        // Igual que la transcripcion (ver [newAttempt]): el reporte es material
        // de depuracion y no se escribe en almacenamiento protegido por
        // dispositivo en builds release.
        if (!BuildConfig.DEBUG) return
        runCatching {
            val out = File(Settings.deviceProtectedFilesDir(context), REPORT_FILE_NAME)
            out.writeText(report.toString(2), StandardCharsets.UTF_8)
        }
    }

    private fun status(msg: String) {
        Log.i(TAG, msg)
        onStatus(msg)
    }

    private fun acquireSessionWakeLock() {
        if (closed.get()) return
        try {
            val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            val lock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, SESSION_WAKE_LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire(SESSION_WAKE_LOCK_TIMEOUT_MS)
            }
            val discard = synchronized(wakeLockGate) {
                if (closed.get()) {
                    true
                } else {
                    sessionWakeLock = lock
                    false
                }
            }
            if (discard) runCatching { lock.release() }
        } catch (t: RuntimeException) {
            Log.w(TAG, "no se pudo tomar el wakelock de la sesion", t)
        }
    }

    /** Una conversación renovada puede pasar el tope de 15 min del wakelock. */
    private fun refreshSessionWakeLock() {
        synchronized(wakeLockGate) {
            // Después de cerrar no se vuelve a tomar: el cierre ya lo soltó.
            if (closed.get()) return
            val current = sessionWakeLock
            sessionWakeLock = null
            current?.let {
                runCatching { if (it.isHeld) it.release() }
            }
            acquireSessionWakeLock()
        }
    }

    private fun releaseSessionWakeLock() {
        val lock = synchronized(wakeLockGate) {
            val current = sessionWakeLock
            sessionWakeLock = null
            current
        } ?: return
        runCatching {
            if (lock.isHeld) lock.release()
        }
    }

    companion object {
        const val TAG = "WebRtc"
        const val DATA_CHANNEL_LABEL = "oai-events"
        const val REPORT_FILE_NAME = "webrtc-session-report.json"
        /** Carpeta de transcripciones de depuracion, dentro de `filesDir`. */
        const val TRANSCRIPTS_DIR = "transcripts"
        const val DEFAULT_STUB_LIVE_DURATION_MS = 3_000
        private const val DEFAULT_MAX_SESSION_SECONDS = 900L

        /** Un DISCONNECTED de ICE suele recuperarse; pasado este plazo la sesion queda truncada. */
        private const val DISCONNECT_GRACE_MS = 5_000L

        /** Herramientas en paralelo: acotado, con orden por aparato en el relay. */
        private const val TOOL_POOL_SIZE = 4

        /** Vigilante de silencio: revisar cada segundo es suficiente y barato. */
        private const val IDLE_POLL_MS = 1_000L
        private const val TRIAL_POLL_MS = 250L
        private const val TRIAL_WATCHDOG_MS = 250L

        /** Tope del PARTIAL_WAKE_LOCK de la sesion. El cierre normal lo suelta antes. */
        private const val SESSION_WAKE_LOCK_TIMEOUT_MS = 15L * 60L * 1000L
        private const val SESSION_WAKE_LOCK_TAG = "webrtc:session"

        internal fun stationRtcConfiguration(): PeerConnection.RTCConfiguration =
            PeerConnection.RTCConfiguration(emptyList()).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                // Un solo transporte. La oferta no hace trickle y el servidor
                // BUNDLE lee los candidatos en la primera sección m=.
                bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            }

        private val webrtcInitialized = AtomicBoolean(false)

        private fun ensureWebRtcInitialized(appContext: Context) {
            if (webrtcInitialized.compareAndSet(false, true)) {
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(appContext)
                        .setEnableInternalTracer(false)
                        .createInitializationOptions(),
                )
            }
        }
    }
}
