package app.tsukumo.live.webrtc

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport
import kotlin.math.sqrt

/**
 * Maquina de estados del vaciado de PCM y traspaso al `AudioRecord` de
 * conversacion sobre `JavaAudioDeviceModule.AudioBufferCallback` (webrtc-sdk M150).
 *
 * 1. El vaciado manda el anillo real a [ringDrainSpeed] veces tiempo real
 *    (1,5x por defecto: una trama de 10 ms cada ~6,7 ms), medido contra el
 *    reloj monotono desde el inicio del vaciado para no acumular deriva. Solo
 *    con [ringPacing] encendido (Core + Gemini, donde tambien se espera
 *    `interaction.connected`) salta los silencios con [RingSilenceSkipper]
 *    conservando 200/400 ms alrededor de la voz; por defecto el feeder no
 *    pacea ni salta, asi que con el stub se envia todo, aunque su fuente
 *    traiga la ventana de referencia. Con ritmo, el silencio saltado no gasta
 *    el tope y nunca se descarta el principio: si aun sobra audio, se conserva
 *    lo que sigue a la palabra clave y se descarta lo posterior al llegar a
 *    [ringDrainCapMs] (21 s = 31,5 s a 1,5x). Sin ritmo (stub) se mantiene el
 *    recorte por [maxRingDelayMs] (30 s, verificado contra
 *    [RingFrameSource.capacityBytes]).
 *    Con [awaitInteractionConnected] el vaciado espera `interaction.connected`
 *    (o [interactionWaitTimeoutMs] desde [notePeerConnected]) y, mientras
 *    tanto, solo escribe silencio: el detector sigue llenando el anillo.
 *    Con [ringGainDb] a 0.0 (por defecto) el audio del anillo y del residual
 *    sale identico bit a bit; la sesion de voz pasa [RingAudioGain.FIXED_GAIN_DB].
 *    El vivo nunca lleva ganancia. Los digests miden lo capturado, sin ganancia.
 * 2. Al alcanzar el anillo, detiene el detector ([onStopDetector]) y, en esa
 *    misma llamada, habilita el `AudioRecord` de conversacion. Mide el tiempo
 *    de parada y los bytes que queden, incluida la lectura en vuelo
 *    ([detectorReadChunkBytes], hasta ~80 ms). Esos bytes salen en los
 *    callbacks siguientes mientras `bytesRead` es 0, solapados con la
 *    apertura: tramas completas y la ultima parcial rellenada con ceros.
 *    Si el audio en vivo llega con residual pendiente, se encola detras
 *    (FIFO de [maxOverlapQueueMs], por defecto 200 ms) y se emite en orden,
 *    sin mezclarlo ni descartarlo. Si la cola se llena, se descarta lo mas
 *    viejo del residual ([HandoverStats.residualBytesDropped]). Si siguen
 *    llegando lecturas vacias sin nada que enviar, a las
 *    [MAX_HANDOVER_ZERO_FRAMES] falla.
 * 3. La pista remota queda deshabilitada durante el vaciado y durante
 *    [speakerUnmuteDelayMs] tras la primera trama en vivo (trama 31 para 300 ms).
 * 4. En `FAILED` y `COMPLETED`, si `bytesRead <= 0` (`useAudioRecord == false`),
 *    se hace pacing de 10 ms para no saturar CPU en el hilo de WebRTC.
 * 5. Si [liveDurationMs] es `null`, la fase `LIVE` sigue abierta hasta llamar a
 *    [finish].
 */
class HandoverFeeder(
    private val sampleRate: Int = DEFAULT_SAMPLE_RATE,
    private val liveDurationMs: Int? = DEFAULT_LIVE_DURATION_MS,
    private val speakerUnmuteDelayMs: Int = DEFAULT_SPEAKER_UNMUTE_DELAY_MS,
    private val setAudioRecordEnabled: (Boolean) -> Unit,
    private val setSpeakerMute: (Boolean) -> Unit,
    private val nanoClock: () -> Long = System::nanoTime,
    private val sleeper: (Long) -> Unit = { nanos ->
        if (nanos > 0L) LockSupport.parkNanos(nanos)
    },
    private val onPhaseChanged: (Phase) -> Unit = {},
    private val onFinished: (HandoverStats) -> Unit = {},
    private val onFailed: (String) -> Unit = {},
    private val ring: RingFrameSource,
    private val maxRingDelayMs: Int = DEFAULT_MAX_RING_DELAY_MS,
    private val ringPacing: Boolean = false,
    private val awaitInteractionConnected: Boolean = false,
    private val interactionWaitTimeoutMs: Int = DEFAULT_INTERACTION_WAIT_TIMEOUT_MS,
    private val ringGainDb: Double = 0.0,
    private val setRemotePlayoutEnabled: (Boolean) -> Unit = {},
    private val onStopDetector: () -> Unit = {},
    private val detectorReadChunkBytes: Int = 0,
    private val maxOverlapQueueMs: Int = DEFAULT_OVERLAP_QUEUE_MS,
    private val playResponseAudio: Boolean = true,
    private val ringDrainSpeed: Double = DEFAULT_RING_DRAIN_SPEED,
    private val ringDrainCapMs: Int = DEFAULT_RING_DRAIN_CAP_MS,
    private val texto: TextoPantalla = textoSinRecursos,
) {
    enum class Phase {
        DRAINING_RING,
        HANDOVER_PENDING,
        LIVE,
        COMPLETED,
        FAILED,
    }

    enum class FrameKind {
        RING,
        HANDOVER_SILENCE,
        LIVE,
        OTHER,
    }

    interface RingFrameSource {
        /** Capacidad total del anillo en bytes; debe ser al menos el tope de vaciado. */
        val capacityBytes: Int
        fun bufferedBytes(): Int
        fun overrunBytes(): Long

        /**
         * Bytes que el escritor descarto para no pisar la ventana protegida
         * desde la palabra clave. Las fuentes sin esa proteccion devuelven 0.
         */
        fun writerDroppedBytes(): Long = 0L

        fun dropOldest(bytes: Int): Int
        fun poll(dest: ByteArray): Boolean

        /**
         * Copia como maximo [maxBytes] bytes pares (tope [dest.size]) y avanza
         * el cursor. Devuelve los bytes copiados, o 0 si no habia una muestra.
         */
        fun pollUpTo(dest: ByteArray, maxBytes: Int): Int

        /**
         * PCM de los ~1,2 s anteriores al cursor (la voz del dueño al decir la
         * palabra clave), desde el mas antiguo al mas nuevo. No se envia: solo
         * se usa para medir la referencia. Vacio (por defecto) deja al feeder
         * sin referencia; el ritmo, de todos modos, solo se enciende con
         * [ringPacing].
         */
        val referencePcm: ByteArray
            get() = ByteArray(0)

        /**
         * PCM de hasta [RingSilenceSkipper.NOISE_FLOOR_WINDOW_MS] anteriores al
         * cursor (lo que haya en el anillo), desde el mas antiguo al mas nuevo.
         * No se envia: solo se usa para medir el piso de ruido. Vacio (por
         * defecto) hace que se mida sobre [referencePcm].
         */
        val noiseFloorPcm: ByteArray
            get() = ByteArray(0)
    }

    val frameBytes: Int = (sampleRate / 100) * 2
    val targetLiveFrames: Int? = liveDurationMs?.let { it / 10 }
    val maxRingDelayBytes: Int = (maxRingDelayMs / 10) * frameBytes
    private val maxOverlapFrames: Int = maxOverlapQueueMs / 10

    /**
     * Solo con [ringPacing] (Core + Gemini, donde tambien se espera
     * `interaction.connected`) el vaciado lleva ritmo propio y salta
     * silencios. Por defecto esta apagado: con el stub se envia todo, sin
     * ritmo, aunque su fuente traiga [RingFrameSource.referencePcm].
     */
    private val pacedRingDrain: Boolean = ringPacing
    private val ringDrainFrameNs: Double =
        if (ringDrainSpeed > 0.0) FRAME_NS / ringDrainSpeed else FRAME_NS.toDouble()
    private val ringSkipper: RingSilenceSkipper? =
        if (pacedRingDrain) {
            val reference = ring.referencePcm
            val noiseFloor = ring.noiseFloorPcm.takeIf { it.isNotEmpty() } ?: reference
            RingSilenceSkipper(sampleRate, 10, reference, noiseFloor)
        } else {
            null
        }
    private val pendingRingFrames = ArrayDeque<RingPendingFrame>()

    @Volatile
    var phase: Phase = Phase.DRAINING_RING
        private set

    @Volatile
    var lastFrameKind: FrameKind = FrameKind.OTHER
        private set

    @Volatile
    var failureReason: String? = null
        private set

    /** Instante (reloj de [nanoClock]) en que el vaciado del anillo empezo de verdad. */
    @Volatile
    var drainStartedAtNs: Long = 0L
        private set

    /** `event` o `timeout` si se espero `interaction.connected`; null si no se espera. */
    @Volatile
    var drainGateReason: String? = null
        private set

    private val stateLock = Any()
    private val ringDigest = MessageDigest.getInstance("SHA-256")
    private val liveDigest = MessageDigest.getInstance("SHA-256")
    private val livePrefixDigest = MessageDigest.getInstance("SHA-256")
    private val combinedDigest = MessageDigest.getInstance("SHA-256")
    private val scratchFrame = ByteArray(frameBytes)
    private val gainedFrame = ByteArray(frameBytes)
    private val silenceFrame = ByteArray(frameBytes)

    @Volatile
    private var interactionConnected = false

    @Volatile
    private var interactionWaitStartNs = 0L

    @Volatile
    private var drainGateOpened = false

    private val peerConnectedMarked = AtomicBoolean(false)

    private var ringFramesSent = 0
    private var ringBytesDropped = 0
    private var ringBytesDroppedStart = 0
    private var ringBytesDroppedEnd = 0
    private var ringSilenceSkippedBytes = 0
    private var ringDrainCapped = false
    private var ringSkipStream: RingSilenceSkipper.Stream? = null
    private var ringPaceStartNs = 0L
    private var ringPaceFrames = 0L
    private var ringResidualBytes = 0
    private var ringBytesAddedDuringStop = 0
    private var residualBytesSent = 0
    private var residualBytesDropped = 0
    private var liveBytesQueued = 0
    private var liveBytesDropped = 0
    private val overlapQueue = ArrayDeque<OverlapFrame>()
    private var liveIndex = 0
    private var nextDeadlineNs = 0L
    private var drainStartNs = 0L
    private var drainEndNs = 0L
    private var handoverRequestedNs = 0L
    private var detectorStopDurationNs = 0L
    private var firstLiveFrameNs = 0L
    private var speakerUnmutedNs = 0L
    private var speakerUnmutedAtFrame = -1
    private var liveEndNs = 0L
    private var unexpectedLiveReadsDuringDrain = 0
    private var handoverZeroReadFrames = 0
    private var livePeakRms = 0.0
    private var finishedNotified = false
    private var startedPhaseReported = false
    private var handoverStarted = false
    private var audioRecordEnabled = false
    private var pendingFailureNotify: String? = null
    private var pendingSpeakerUnmute = false

    init {
        require(sampleRate > 0 && sampleRate % 100 == 0) {
            "sampleRate debe ser multiplo positivo de 100"
        }
        require(frameBytes > 0) { "frameBytes invalido" }
        require(speakerUnmuteDelayMs >= 0 && speakerUnmuteDelayMs % 10 == 0) {
            "speakerUnmuteDelayMs debe ser multiplo no negativo de 10"
        }
        if (liveDurationMs != null) {
            require(liveDurationMs > 0 && liveDurationMs % 10 == 0) {
                "liveDurationMs debe ser multiplo positivo de 10"
            }
            require(speakerUnmuteDelayMs < liveDurationMs) {
                "speakerUnmuteDelayMs ($speakerUnmuteDelayMs) tiene que ser menor que " +
                    "liveDurationMs ($liveDurationMs); si no, el desilenciado no ocurre"
            }
        }
        require(maxRingDelayMs >= 10 && maxRingDelayMs % 10 == 0) {
            "maxRingDelayMs debe ser multiplo de 10 y al menos 10"
        }
        require(detectorReadChunkBytes >= 0) { "detectorReadChunkBytes debe ser >= 0" }
        require(maxOverlapQueueMs >= 10 && maxOverlapQueueMs % 10 == 0) {
            "maxOverlapQueueMs debe ser multiplo de 10 y al menos 10"
        }
        require(interactionWaitTimeoutMs >= 0 && interactionWaitTimeoutMs % 10 == 0) {
            "interactionWaitTimeoutMs debe ser multiplo no negativo de 10"
        }
        require(ringGainDb >= 0.0) { "ringGainDb debe ser no negativo" }
        require(ringDrainSpeed > 0.0) { "ringDrainSpeed debe ser positivo" }
        require(ringDrainCapMs >= 10 && ringDrainCapMs % 10 == 0) {
            "ringDrainCapMs debe ser multiplo de 10 y al menos 10"
        }
        require(ring.capacityBytes >= maxRingDelayBytes) {
            "la capacidad del anillo (${ring.capacityBytes} bytes) es menor que el tope " +
                "maxRingDelayMs=$maxRingDelayMs ms ($maxRingDelayBytes bytes)"
        }
        setSpeakerMute(true)
        setRemotePlayoutEnabled(false)
    }

    /** Marca la sesion como fallida desde un error externo (por ejemplo, AudioRecordErrorCallback). */
    fun fail(reason: String) {
        val notify = synchronized(stateLock) {
            failLocked(reason)
            takePendingNotify()
        }
        if (notify != null) onFailed(notify)
    }

    /**
     * El `PeerConnection` quedo CONNECTED: desde aqui corre el plazo de
     * [interactionWaitTimeoutMs] para esperar `interaction.connected`. Reinicia
     * el inicio del plazo aunque un callback de audio lo haya cubierto antes;
     * las llamadas repetidas no alargan el plazo. No hace nada si el modo no
     * espera el evento o si la puerta ya se abrio.
     */
    fun notePeerConnected() {
        if (drainGateOpened) return
        if (!peerConnectedMarked.compareAndSet(false, true)) return
        interactionWaitStartNs = nanoClock()
    }

    /**
     * Llego `interaction.connected` por el canal de datos. Seguro desde
     * cualquier hilo y sin candado: el hilo de senalizacion no espera al
     * callback de audio, que puede estar durmiendo con [stateLock]. El
     * siguiente callback ya puede vaciar el anillo.
     */
    fun noteInteractionConnected() {
        interactionConnected = true
    }

    /** Cierra una sesion en vivo (util cuando [liveDurationMs] es `null` o al cerrar antes). */
    fun finish(): HandoverStats {
        val stats: HandoverStats
        val shouldNotify: Boolean
        synchronized(stateLock) {
            if (phase != Phase.FAILED && phase != Phase.COMPLETED) {
                if (phase == Phase.DRAINING_RING) dropPendingRingFrames()
                if (liveEndNs == 0L && firstLiveFrameNs > 0L) {
                    liveEndNs = nanoClock()
                }
                transitionTo(Phase.COMPLETED)
            }
            stats = buildStatsLocked()
            shouldNotify = !finishedNotified && phase == Phase.COMPLETED
            if (shouldNotify) {
                finishedNotified = true
            }
        }
        if (shouldNotify) onFinished(stats)
        return stats
    }

    /** Instantanea consistente de las estadisticas sin reiniciar los digests. */
    fun snapshotStats(): HandoverStats = synchronized(stateLock) {
        buildStatsLocked()
    }

    /**
     * Firma identica a `JavaAudioDeviceModule.AudioBufferCallback.onBuffer`.
     * Un formato inesperado no lanza: se anota el error y se escribe silencio.
     */
    fun onBuffer(
        buffer: ByteBuffer,
        audioFormat: Int,
        channelCount: Int,
        callbackSampleRate: Int,
        bytesRead: Int,
        captureTimeNs: Long,
    ): Long {
        val timestamp = synchronized(stateLock) {
            if (!startedPhaseReported) {
                startedPhaseReported = true
                onPhaseChanged(phase)
            }
            if (phase == Phase.FAILED) {
                lastFrameKind = FrameKind.OTHER
                writeSilence(buffer)
                return@synchronized paceIfNoAudioRecord(bytesRead, captureTimeNs)
            }
            val formatError = formatProblem(buffer, channelCount, callbackSampleRate, audioFormat)
            if (formatError != null) {
                failLocked(formatError)
                lastFrameKind = FrameKind.OTHER
                writeSilence(buffer)
                return@synchronized paceIfNoAudioRecord(bytesRead, captureTimeNs)
            }
            when (phase) {
                Phase.DRAINING_RING -> handleDrainingRing(buffer, bytesRead, captureTimeNs)
                Phase.HANDOVER_PENDING -> handleHandoverPending(buffer, bytesRead, captureTimeNs)
                Phase.LIVE -> handleLive(buffer, bytesRead, captureTimeNs)
                Phase.COMPLETED -> handleCompleted(buffer, bytesRead, captureTimeNs)
                Phase.FAILED -> paceIfNoAudioRecord(bytesRead, captureTimeNs)
            }
        }
        val notify: String?
        val unmute: Boolean
        synchronized(stateLock) {
            notify = takePendingNotify()
            unmute = pendingSpeakerUnmute
            pendingSpeakerUnmute = false
        }
        if (notify != null) onFailed(notify)
        if (unmute) {
            // Fuera de [stateLock]: ninguno de los dos puede esperar al hilo de
            // señalización con el candado tomado.
            setSpeakerMute(false)
            setRemotePlayoutEnabled(true)
        }
        return timestamp
    }

    private fun paceIfNoAudioRecord(bytesRead: Int, captureTimeNs: Long): Long =
        if (bytesRead > 0) {
            if (captureTimeNs > 0L) captureTimeNs else nanoClock()
        } else {
            paceSyntheticFrame()
        }

    private fun formatProblem(
        buffer: ByteBuffer,
        channelCount: Int,
        callbackSampleRate: Int,
        audioFormat: Int,
    ): String? {
        if (channelCount == 1 && callbackSampleRate == sampleRate && buffer.capacity() == frameBytes) {
            return null
        }
        return "Formato de AudioBufferCallback no coincide: capacity=${buffer.capacity()} " +
            "frameBytes=$frameBytes channels=$channelCount rate=$callbackSampleRate format=$audioFormat " +
            "(esperado mono $sampleRate Hz, $frameBytes bytes). Se escribe silencio."
    }

    private fun paceSyntheticFrame(): Long {
        val now = nanoClock()
        if (nextDeadlineNs == 0L) {
            nextDeadlineNs = now + FRAME_NS
            return now
        }
        val waitNs = nextDeadlineNs - now
        if (waitNs > 0L) {
            sleeper(waitNs)
        }
        val actual = nanoClock()
        nextDeadlineNs += FRAME_NS
        if (actual - nextDeadlineNs > MAX_CATCHUP_NS) {
            nextDeadlineNs = actual + FRAME_NS
        }
        return actual
    }

    private fun handleDrainingRing(
        buffer: ByteBuffer,
        bytesRead: Int,
        captureTimeNs: Long,
    ): Long {
        if (!drainGateOpen(nanoClock())) {
            // Se espera `interaction.connected`: el detector sigue llenando el
            // anillo y no se manda audio. El callback se pacea a 10 ms.
            if (bytesRead > 0) unexpectedLiveReadsDuringDrain++
            lastFrameKind = FrameKind.HANDOVER_SILENCE
            val ts = paceIfNoAudioRecord(bytesRead, captureTimeNs)
            writeFrame(buffer, silenceFrame, 0, frameBytes)
            return ts
        }
        if (bytesRead > 0) unexpectedLiveReadsDuringDrain++
        if (drainStartedAtNs == 0L) {
            drainStartedAtNs = nanoClock()
            if (pacedRingDrain) ringSkipStream = ringSkipper?.newStream()
        }
        if (drainStartNs == 0L) drainStartNs = drainStartedAtNs
        if (handoverStarted) {
            return handleHandoverPending(buffer, bytesRead, captureTimeNs)
        }
        val frame = nextRingFrameToSend(ring)
        if (frame == null) {
            beginHandover()
            if (phase == Phase.FAILED || phase == Phase.COMPLETED) {
                lastFrameKind = FrameKind.OTHER
                writeSilence(buffer)
                return paceIfNoAudioRecord(bytesRead, captureTimeNs)
            }
            return handleHandoverPending(buffer, bytesRead, captureTimeNs)
        }
        paceRingDrainFrame()
        frame.copyInto(scratchFrame)
        recordRingFrame(buffer)
        if (pendingRingFrames.isEmpty() && ring.bufferedBytes() < frameBytes) {
            beginHandover()
        }
        return ringBacklogTimestamp(ring)
    }

    /**
     * Devuelve la proxima trama que debe salir, saltando silencio cuando hay
     * suficiente audio por delante en el anillo, o null cuando ya no queda
     * audio que vaciar (es el momento del traspaso).
     */
    private fun nextRingFrameToSend(source: RingFrameSource): ByteArray? {
        if (!pacedRingDrain) {
            // Sin ritmo (stub): una trama por callback.
            trimRingBacklog(source)
            if (!source.poll(scratchFrame)) return null
            return scratchFrame.copyOf()
        }
        while (true) {
            // El silencio se salta primero y el tope se decide despues: nunca
            // se recorta el principio del anillo (ver ringDrainCapMs).
            fillPendingRing(source)
            if (pendingRingFrames.isEmpty()) return null
            val pending = pendingRingFrames.removeFirst()
            val frame = pending.pcm
            val readableAhead = pendingRingFrames.size + source.bufferedBytes() / frameBytes
            if (readableAhead < RING_SILENCE_LOOKAHEAD_FRAMES) {
                // Quedan menos de 200 ms por leer: no se salta y se termina
                // el vaciado como hoy, pero se mantiene al dia la memoria de
                // voz del Stream para el siguiente bloque que llegue.
                ringSkipStream?.observe(pending.levelDb)
                return frame
            }
            val stream = ringSkipStream
            val keep = stream == null || stream.decide(
                pending.levelDb,
                pendingRingFrames.size,
            ) { i -> pendingRingFrames[i].levelDb }
            if (keep) {
                if (!ringDrainCapped &&
                    drainStartedAtNs > 0L &&
                    nanoClock() - drainStartedAtNs >= ringDrainCapMs * 1_000_000L
                ) {
                    // El silencio ya se salto gratis para llegar hasta aqui:
                    // solo la voz/audio conservado gasta el tope. Si aun sobra,
                    // se descarta esta trama y todo lo posterior, nunca el
                    // principio.
                    ringDrainCapped = true
                    dropRingEnd(frameBytes)
                    discardRemainingRing(source)
                    return null
                }
                return frame
            }
            ringSilenceSkippedBytes += frameBytes
        }
    }

    /**
     * Mantiene a raya el retraso de un vaciado sin ritmo, que no lee por
     * delante. Descarta lo mas viejo del anillo y siempre tramas enteras: un
     * recorte parcial dejaria el cursor a mitad de trama.
     */
    private fun trimRingBacklog(source: RingFrameSource) {
        val excess = source.bufferedBytes() - maxRingDelayBytes
        val whole = (excess / frameBytes) * frameBytes
        if (whole > 0) dropRingStart(source.dropOldest(whole))
    }

    /**
     * Lee por delante solo lo que ya hay en el anillo. Mide el nivel de cada
     * trama una sola vez, al encolarla, para que el salto de silencios no lo
     * recalcule en cada decision.
     */
    private fun fillPendingRing(source: RingFrameSource) {
        while (pendingRingFrames.size < RING_LOOKAHEAD_QUEUE_FRAMES) {
            val next = ByteArray(frameBytes)
            if (!source.poll(next)) break
            val levelDb = ringSkipper?.rmsDb(next) ?: 0.0
            pendingRingFrames.addLast(RingPendingFrame(next, levelDb))
        }
    }

    private fun discardRemainingRing(source: RingFrameSource) {
        dropPendingRingFrames()
        val buffered = source.bufferedBytes()
        if (buffered > 0) {
            dropRingEnd(source.dropOldest(buffered))
        }
    }

    private fun dropPendingRingFrames() {
        while (pendingRingFrames.isNotEmpty()) {
            pendingRingFrames.removeFirst()
            dropRingEnd(frameBytes)
        }
    }

    private fun dropRingStart(bytes: Int) {
        if (bytes <= 0) return
        ringBytesDroppedStart += bytes
        ringBytesDropped += bytes
    }

    private fun dropRingEnd(bytes: Int) {
        if (bytes <= 0) return
        ringBytesDroppedEnd += bytes
        ringBytesDropped += bytes
    }

    /**
     * Ritmo del vaciado real: una trama de 10 ms cada ~6,7 ms (1,5x tiempo
     * real). El plazo se mide contra el reloj monotono y se calcula desde el
     * inicio del vaciado para no acumular deriva.
     */
    private fun paceRingDrainFrame() {
        if (!pacedRingDrain) return
        val now = nanoClock()
        if (ringPaceStartNs == 0L) ringPaceStartNs = now
        var target = ringPaceStartNs + (ringPaceFrames * ringDrainFrameNs).toLong()
        if (now - target > MAX_RING_PACE_LAG_NS) {
            // El reloj se atraso (pausa larga): rebasa la referencia para no
            // soltar todas las tramas atrasadas sin pausa y volver a la rafaga.
            ringPaceStartNs = now - (ringPaceFrames * ringDrainFrameNs).toLong()
            target = now
        }
        val waitNs = target - now
        if (waitNs > 0L) sleeper(waitNs)
        ringPaceFrames++
    }

    /**
     * Con [awaitInteractionConnected], el vaciado no arranca hasta que llega
     * `interaction.connected` o vence el plazo desde [notePeerConnected]. El
     * plazo se cubre con el primer callback si la sesion no lo marco.
     */
    private fun drainGateOpen(nowNs: Long): Boolean {
        if (!awaitInteractionConnected || drainGateOpened) return true
        if (interactionConnected) {
            drainGateOpened = true
            drainGateReason = GATE_EVENT
            return true
        }
        if (interactionWaitStartNs == 0L) interactionWaitStartNs = nowNs
        val waitedNs = nowNs - interactionWaitStartNs
        if (waitedNs >= interactionWaitTimeoutMs * 1_000_000L) {
            drainGateOpened = true
            drainGateReason = GATE_TIMEOUT
            return true
        }
        return false
    }

    private fun beginHandover() {
        if (handoverStarted || phase == Phase.FAILED || phase == Phase.COMPLETED) return
        handoverStarted = true
        val now = nanoClock()
        if (drainEndNs == 0L) drainEndNs = now
        handoverRequestedNs = now
        val residualBeforeStop = ring.bufferedBytes()
        val stopStartNs = nanoClock()
        onStopDetector()
        val stopEndNs = nanoClock()
        detectorStopDurationNs = (stopEndNs - stopStartNs).coerceAtLeast(0L)
        val residualAfterStop = ring.bufferedBytes()
        ringBytesAddedDuringStop = (residualAfterStop - residualBeforeStop).coerceAtLeast(0)
        ringResidualBytes = residualAfterStop
        takeResidualIntoQueue()
        enableLiveCapture()
    }

    /**
     * Copia el residual medido al parar el detector a la cola de solape.
     * La ultima trama parcial se rellena con ceros. Un byte suelto no es una
     * muestra: se descarta y se cuenta.
     */
    private fun takeResidualIntoQueue() {
        val source = ring
        while (source.bufferedBytes() >= frameBytes) {
            if (!source.poll(scratchFrame)) {
                failLocked(ringResidualMessage(texto))
                return
            }
            enqueueResidual(scratchFrame.copyOf(), frameBytes)
        }
        val tail = source.bufferedBytes()
        if (tail <= 0) return
        val even = tail and 1.inv()
        if (even <= 0) {
            source.dropOldest(tail)
            residualBytesDropped += tail
            return
        }
        scratchFrame.fill(0)
        val copied = source.pollUpTo(scratchFrame, even)
        if (copied <= 0) {
            val oddTail = source.bufferedBytes()
            if (oddTail > 0) {
                source.dropOldest(oddTail)
                residualBytesDropped += oddTail
            }
            return
        }
        enqueueResidual(scratchFrame.copyOf(), copied)
        val oddTail = source.bufferedBytes()
        if (oddTail > 0) {
            source.dropOldest(oddTail)
            residualBytesDropped += oddTail
        }
    }

    private fun enqueueResidual(pcm: ByteArray, payloadBytes: Int) {
        overlapQueue.addLast(OverlapFrame(pcm, OverlapOrigin.RESIDUAL, payloadBytes))
        while (overlapQueue.size > maxOverlapFrames) {
            val dropped = overlapQueue.removeAt(0)
            countDropped(dropped)
        }
    }

    /**
     * El vivo que llega con la cola ocupada entra detras del residual.
     * Si no hay sitio, sale lo mas viejo del residual; si ya no queda residual,
     * sale el vivo mas viejo.
     */
    private fun enqueueLiveBehindResidual(buffer: ByteBuffer) {
        val pcm = ByteArray(frameBytes)
        readFrameCopy(buffer, pcm)
        if (overlapQueue.size >= maxOverlapFrames) {
            val dropped = overlapQueue.removeAt(0)
            countDropped(dropped)
        }
        overlapQueue.addLast(OverlapFrame(pcm, OverlapOrigin.LIVE, frameBytes))
        liveBytesQueued += frameBytes
    }

    private fun countDropped(frame: OverlapFrame) {
        when (frame.origin) {
            OverlapOrigin.RESIDUAL -> residualBytesDropped += frame.payloadBytes
            OverlapOrigin.LIVE -> liveBytesDropped += frame.payloadBytes
        }
    }

    private fun emitQueuedFrame(
        buffer: ByteBuffer,
        bytesRead: Int,
        captureTimeNs: Long,
    ): Long {
        val queued = overlapQueue.removeAt(0)
        val timestamp = if (bytesRead > 0) {
            if (captureTimeNs > 0L) captureTimeNs else nanoClock()
        } else {
            paceSyntheticFrame()
        }
        when (queued.origin) {
            OverlapOrigin.RESIDUAL -> {
                queued.pcm.copyInto(scratchFrame)
                recordRingFrame(buffer)
                residualBytesSent += queued.payloadBytes
            }
            OverlapOrigin.LIVE -> {
                writeFrame(buffer, queued.pcm, 0, frameBytes)
                noteLiveFrameEmitted(queued.pcm)
            }
        }
        return timestamp
    }

    private fun recordRingFrame(buffer: ByteBuffer) {
        lastFrameKind = FrameKind.RING
        // El digest y los contadores siguen midiendo lo capturado, no la
        // version con ganancia: la verificacion de que no se pierde audio no
        // cambia.
        ringDigest.update(scratchFrame)
        combinedDigest.update(scratchFrame)
        RingAudioGain.applyGain(scratchFrame, gainedFrame, ringGainDb)
        writeFrame(buffer, gainedFrame, 0, frameBytes)
        ringFramesSent++
    }

    private fun ringBacklogTimestamp(source: RingFrameSource): Long {
        val backlogFrames = pendingRingFrames.size + source.bufferedBytes() / frameBytes
        return nanoClock() - backlogFrames * FRAME_NS
    }

    private fun enableLiveCapture() {
        if (audioRecordEnabled || phase == Phase.FAILED || phase == Phase.COMPLETED) return
        audioRecordEnabled = true
        transitionTo(Phase.HANDOVER_PENDING)
        setAudioRecordEnabled(true)
    }

    private fun handleHandoverPending(
        buffer: ByteBuffer,
        bytesRead: Int,
        captureTimeNs: Long,
    ): Long {
        if (phase == Phase.FAILED || phase == Phase.COMPLETED) {
            lastFrameKind = FrameKind.OTHER
            writeSilence(buffer)
            return paceIfNoAudioRecord(bytesRead, captureTimeNs)
        }
        stampFirstLiveRead(bytesRead)
        if (bytesRead > 0 && overlapQueue.isNotEmpty()) {
            enqueueLiveBehindResidual(buffer)
        }
        if (overlapQueue.isNotEmpty()) {
            return emitQueuedFrame(buffer, bytesRead, captureTimeNs)
        }
        if (bytesRead <= 0) {
            handoverZeroReadFrames++
            lastFrameKind = FrameKind.HANDOVER_SILENCE
            val ts = paceSyntheticFrame()
            writeFrame(buffer, silenceFrame, 0, frameBytes)
            if (handoverZeroReadFrames >= MAX_HANDOVER_ZERO_FRAMES) {
                failLocked(
                    "AudioRecord no entrego muestras tras $handoverZeroReadFrames tramas " +
                        "en HANDOVER_PENDING (init o start fallo, o useAudioRecord volvio a false)",
                )
            }
            return ts
        }
        transitionTo(Phase.LIVE)
        return handleLive(buffer, bytesRead, captureTimeNs)
    }

    private fun handleLive(
        buffer: ByteBuffer,
        bytesRead: Int,
        captureTimeNs: Long,
    ): Long {
        stampFirstLiveRead(bytesRead)
        if (bytesRead > 0 && overlapQueue.isNotEmpty()) {
            enqueueLiveBehindResidual(buffer)
        }
        if (overlapQueue.isNotEmpty()) {
            return emitQueuedFrame(buffer, bytesRead, captureTimeNs)
        }
        readFrameCopy(buffer, scratchFrame)
        noteLiveFrameEmitted(scratchFrame)
        return if (captureTimeNs > 0L) captureTimeNs else nanoClock()
    }

    private fun stampFirstLiveRead(bytesRead: Int) {
        if (bytesRead > 0 && firstLiveFrameNs == 0L) {
            firstLiveFrameNs = nanoClock()
        }
    }

    private fun noteLiveFrameEmitted(pcm: ByteArray) {
        if (firstLiveFrameNs == 0L) {
            firstLiveFrameNs = nanoClock()
        }
        if (phase == Phase.HANDOVER_PENDING) {
            transitionTo(Phase.LIVE)
        }
        lastFrameKind = FrameKind.LIVE
        liveDigest.update(pcm)
        combinedDigest.update(pcm)
        if (liveIndex < LIVE_PREFIX_FRAMES) {
            livePrefixDigest.update(pcm)
        }
        val rms = computeRms(pcm)
        if (rms > livePeakRms) livePeakRms = rms
        liveIndex++

        if (speakerUnmutedAtFrame < 0 &&
            !RemotePlayback.speakerMuted(playResponseAudio, liveIndex, speakerUnmuteDelayMs)
        ) {
            speakerUnmutedAtFrame = liveIndex
            speakerUnmutedNs = nanoClock()
            // Se aplican fuera de [stateLock] al volver de onBuffer: el
            // setEnabled de la pista espera al hilo de señalización y no puede
            // hacerlo con el candado tomado.
            pendingSpeakerUnmute = true
        }

        val target = targetLiveFrames
        if (target != null && liveIndex >= target && phase != Phase.FAILED && phase != Phase.COMPLETED) {
            liveEndNs = nanoClock()
            transitionTo(Phase.COMPLETED)
            if (!finishedNotified) {
                finishedNotified = true
                onFinished(buildStatsLocked())
            }
        }
    }

    private fun handleCompleted(
        buffer: ByteBuffer,
        bytesRead: Int,
        captureTimeNs: Long,
    ): Long {
        lastFrameKind = FrameKind.OTHER
        writeFrame(buffer, silenceFrame, 0, frameBytes)
        return paceIfNoAudioRecord(bytesRead, captureTimeNs)
    }

    private fun transitionTo(next: Phase) {
        phase = next
        onPhaseChanged(next)
    }

    /** @return true si esta llamada es la que entra en FAILED. */
    private fun failLocked(reason: String): Boolean {
        if (phase == Phase.FAILED || phase == Phase.COMPLETED) return false
        if (phase == Phase.DRAINING_RING) dropPendingRingFrames()
        failureReason = reason
        phase = Phase.FAILED
        pendingFailureNotify = reason
        onPhaseChanged(Phase.FAILED)
        return true
    }

    private fun takePendingNotify(): String? {
        val reason = pendingFailureNotify
        pendingFailureNotify = null
        return reason
    }

    private fun writeFrame(buffer: ByteBuffer, src: ByteArray, offset: Int, length: Int) {
        buffer.clear()
        buffer.put(src, offset, length)
        buffer.rewind()
    }

    private fun writeSilence(buffer: ByteBuffer) {
        val n = buffer.capacity()
        if (n <= 0) return
        buffer.clear()
        if (n == silenceFrame.size) {
            buffer.put(silenceFrame)
        } else {
            buffer.put(ByteArray(n))
        }
        buffer.rewind()
    }

    private fun readFrameCopy(buffer: ByteBuffer, dst: ByteArray) {
        val dup = buffer.duplicate()
        dup.clear()
        dup.get(dst, 0, dst.size)
    }

    private fun computeRms(frame: ByteArray): Double {
        var sumSq = 0.0
        val samples = frame.size / 2
        for (i in 0 until samples) {
            val lo = frame[i * 2].toInt() and 0xFF
            val hi = frame[i * 2 + 1].toInt()
            val s = ((hi shl 8) or lo).toShort().toDouble()
            sumSq += s * s
        }
        return sqrt(sumSq / samples)
    }

    private fun buildStatsLocked(): HandoverStats {
        val prefixFrames = minOf(liveIndex, LIVE_PREFIX_FRAMES)
        val samplesPerFrame = frameBytes / 2
        val handoverMs = if (firstLiveFrameNs > 0L && handoverRequestedNs > 0L) {
            (firstLiveFrameNs - handoverRequestedNs) / 1_000_000.0
        } else {
            0.0
        }
        val liveMs = if (liveEndNs >= firstLiveFrameNs && firstLiveFrameNs > 0L) {
            (liveEndNs - firstLiveFrameNs) / 1_000_000.0
        } else {
            0.0
        }
        val bytesPerMs = (sampleRate * 2) / 1000.0
        val drainMs = if (drainEndNs >= drainStartNs && drainStartNs > 0L) {
            (drainEndNs - drainStartNs) / 1_000_000.0
        } else {
            0.0
        }
        val sentAudioMs = ringFramesSent * 10.0
        val drainSpeed = if (drainMs > 0.0) sentAudioMs / drainMs else 0.0
        return HandoverStats(
            sampleRate = sampleRate,
            // Los campos del clip de prueba ya no cambian; siguen en el reporte.
            warmupFramesSent = 0,
            drainFramesSent = 0,
            drainSamplesSent = 0,
            drainBytesSent = 0,
            drainSha256 = EMPTY_SHA256,
            drainDurationMs = if (drainEndNs >= drainStartNs && drainStartNs > 0L) {
                (drainEndNs - drainStartNs) / 1_000_000.0
            } else {
                0.0
            },
            maxDrainPacingJitterMs = 0.0,
            unexpectedLiveReadsDuringDrain = unexpectedLiveReadsDuringDrain,
            handoverZeroReadFrames = handoverZeroReadFrames,
            handoverDurationMs = handoverMs,
            detectorStopDurationMs = detectorStopDurationNs / 1_000_000.0,
            detectorReadChunkBytes = detectorReadChunkBytes,
            liveFramesSent = liveIndex,
            liveSamplesSent = liveIndex * samplesPerFrame,
            liveBytesSent = liveIndex * frameBytes,
            liveSha256 = cloneDigestToHex(liveDigest),
            livePrefixSha256 = cloneDigestToHex(livePrefixDigest),
            livePrefixSamples = prefixFrames * samplesPerFrame,
            liveDurationMs = liveMs,
            livePeakRms = livePeakRms,
            speakerUnmutedAtLiveFrame = speakerUnmutedAtFrame,
            speakerUnmuteDelayActualMs = if (speakerUnmutedNs > 0L && firstLiveFrameNs > 0L) {
                (speakerUnmutedNs - firstLiveFrameNs) / 1_000_000.0
            } else {
                -1.0
            },
            combinedSha256 = cloneDigestToHex(combinedDigest),
            drainMode = DRAIN_MODE,
            ringFramesSent = ringFramesSent,
            ringBytesSent = ringFramesSent * frameBytes,
            ringSha256 = cloneDigestToHex(ringDigest),
            ringBytesDropped = ringBytesDropped,
            ringBytesDroppedStart = ringBytesDroppedStart,
            ringBytesDroppedEnd = ringBytesDroppedEnd,
            ringWriterDroppedBytes = ring.writerDroppedBytes(),
            ringOverrunBytes = ring.overrunBytes(),
            ringResidualBytes = ringResidualBytes,
            ringBytesAddedDuringStop = ringBytesAddedDuringStop,
            residualBytesSent = residualBytesSent,
            residualBytesDropped = residualBytesDropped,
            liveBytesQueued = liveBytesQueued,
            liveBytesDropped = liveBytesDropped,
            ringSilenceSkippedBytes = ringSilenceSkippedBytes,
            ringSilenceSkippedMs = if (bytesPerMs > 0.0) ringSilenceSkippedBytes / bytesPerMs else 0.0,
            ringDrainSpeed = drainSpeed,
            ringDrainCapped = ringDrainCapped,
            ringVoiceReferenceDb = ringSkipper?.referenceDb ?: Double.NaN,
            ringNoiseFloorDb = ringSkipper?.noiseFloorDb ?: Double.NaN,
            failureReason = failureReason,
        )
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE = 16_000

        /** Unico modo de vaciado; el reporte y el stub lo siguen leyendo. */
        const val DRAIN_MODE = "RING"
        const val FRAME_NS = 10_000_000L
        const val MAX_CATCHUP_NS = 50_000_000L
        const val MAX_HANDOVER_ZERO_FRAMES = 50
        const val DEFAULT_LIVE_DURATION_MS = 10_000
        const val DEFAULT_SPEAKER_UNMUTE_DELAY_MS = 300
        const val DEFAULT_MAX_RING_DELAY_MS = 30_000
        const val DEFAULT_OVERLAP_QUEUE_MS = 200
        const val DEFAULT_INTERACTION_WAIT_TIMEOUT_MS = 30_000
        const val LIVE_PREFIX_FRAMES = 50
        const val GATE_EVENT = "event"
        const val GATE_TIMEOUT = "timeout"
        const val DEFAULT_RING_DRAIN_SPEED = 1.5
        const val DEFAULT_RING_DRAIN_CAP_MS = 21_000
        const val MAX_RING_PACE_LAG_NS = 20_000_000L
        const val RING_SILENCE_LOOKAHEAD_FRAMES =
            RingSilenceSkipper.LOOKAHEAD_MS / 10

        /**
         * La cola guarda una trama mas que la mirada adelante: al sacar la
         * trama actual quedan [RING_SILENCE_LOOKAHEAD_FRAMES] por delante.
         */
        const val RING_LOOKAHEAD_QUEUE_FRAMES = RING_SILENCE_LOOKAHEAD_FRAMES + 1

        private enum class OverlapOrigin { RESIDUAL, LIVE }

        private class RingPendingFrame(
            val pcm: ByteArray,
            val levelDb: Double,
        )

        private class OverlapFrame(
            val pcm: ByteArray,
            val origin: OverlapOrigin,
            val payloadBytes: Int,
        )

        private fun cloneDigestToHex(digest: MessageDigest): String {
            val copy = digest.clone() as MessageDigest
            val bytes = copy.digest()
            val hex = StringBuilder(bytes.size * 2)
            for (b in bytes) {
                hex.append(String.format("%02x", b))
            }
            return hex.toString()
        }

        private val EMPTY_SHA256 = cloneDigestToHex(MessageDigest.getInstance("SHA-256"))
    }
}
