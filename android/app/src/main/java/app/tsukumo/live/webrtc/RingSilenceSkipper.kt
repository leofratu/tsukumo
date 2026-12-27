package app.tsukumo.live.webrtc

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Decide que tramas del anillo son silencio prescindible durante el vaciado.
 * Clase pura: no depende de Android ni del reloj, y todas sus decisiones se
 * pueden probar con arrays de PCM.
 *
 * La referencia es el nivel de la voz del dueño al decir la palabra clave:
 * percentil alto de las tramas de los ~1,2 s anteriores a la deteccion, que ya
 * estaban en el anillo antes del cursor (no se envian, solo se miden). El piso
 * de ruido es el percentil bajo de hasta [NOISE_FLOOR_WINDOW_MS] anteriores a
 * la deteccion (lo que haya en el anillo), para que una ventana de 1,2 s llena
 * de voz no se confunda con ruido. Una trama es voz si supera
 * `min(max(piso + 6 dB, referencia - 15 dB), referencia - 10 dB)`: como mucho
 * 10 dB por debajo de la referencia, para no perder una orden dicha varios dB
 * mas bajo que la palabra clave, y a la vez por encima del piso para que un
 * televisor 20 dB por debajo de la voz no cuente como voz. Si referencia y piso
 * no se separan al menos [MIN_SEPARATION_DB], no se salta nada.
 *
 * Alrededor de cada tramo de voz se conservan [KEEP_BEFORE_VOICE_MS] antes y
 * [KEEP_AFTER_VOICE_MS] despues; de cada pausa mas larga se conservan como
 * mucho [MAX_PAUSE_KEPT_MS] en total entre tramos. Ante la duda se conserva:
 * perder una palabra es peor que tardar.
 */
class RingSilenceSkipper(
    private val sampleRate: Int = 16_000,
    private val frameMs: Int = 10,
    referencePcm: ByteArray = ByteArray(0),
    noiseFloorPcm: ByteArray = referencePcm,
) {
    val frameBytes: Int = (sampleRate * 2 * frameMs) / 1000

    /** Nivel de referencia de voz en dBFS, o NaN si no se pudo medir. */
    val referenceDb: Double

    /** Piso de ruido en dBFS, o NaN si no se pudo medir. */
    val noiseFloorDb: Double

    /** Umbral de voz en dBFS. Sin referencia util vale +infinito (nunca voz). */
    val thresholdDb: Double

    /** false si no hay referencia y piso distinguibles: el llamador no debe saltar nada. */
    val enabled: Boolean

    private val keepAfterFrames = KEEP_AFTER_VOICE_MS / frameMs
    private val maxPauseFrames = MAX_PAUSE_KEPT_MS / frameMs
    private val lookaheadFrames = LOOKAHEAD_MS / frameMs

    init {
        require(sampleRate > 0 && frameMs > 0) { "sampleRate y frameMs deben ser positivos" }
        require(frameBytes > 0) { "frameBytes invalido" }
        val frameCount = if (frameBytes > 0) referencePcm.size / frameBytes else 0
        if (frameCount >= MIN_REFERENCE_FRAMES) {
            val levels = DoubleArray(frameCount) { i ->
                rmsDb(referencePcm, i * frameBytes, frameBytes)
            }
            levels.sort()
            referenceDb = percentile(levels, REFERENCE_PERCENTILE)
            noiseFloorDb = noiseFloorDb(noiseFloorPcm)
        } else {
            referenceDb = Double.NaN
            noiseFloorDb = Double.NaN
        }
        val separable = !referenceDb.isNaN() &&
            !noiseFloorDb.isNaN() &&
            referenceDb >= MIN_REFERENCE_DBFS &&
            referenceDb - noiseFloorDb >= MIN_SEPARATION_DB
        enabled = separable
        thresholdDb = if (separable) {
            minOf(
                max(noiseFloorDb + VOICE_ABOVE_NOISE_DB, referenceDb - VOICE_BELOW_REFERENCE_DB),
                referenceDb - MIN_VOICE_BELOW_REFERENCE_DB,
            )
        } else {
            Double.POSITIVE_INFINITY
        }
    }

    /** Percentil bajo de hasta [NOISE_FLOOR_WINDOW_MS] previos; NaN si no hay audio. */
    private fun noiseFloorDb(pcm: ByteArray): Double {
        val frameCount = if (frameBytes > 0) pcm.size / frameBytes else 0
        if (frameCount <= 0) return Double.NaN
        val levels = DoubleArray(frameCount) { i -> rmsDb(pcm, i * frameBytes, frameBytes) }
        levels.sort()
        return percentile(levels, NOISE_PERCENTILE)
    }

    /** Nivel RMS de una trama completa en dBFS (sin ganancia). */
    fun rmsDb(frame: ByteArray): Double = rmsDb(frame, 0, frame.size)

    fun newStream(): Stream = Stream()

    /**
     * Estado de una pasada de vaciado. [decide] mira solo las tramas que ya
     * estan en el anillo por delante de la actual; si no alcanzan, el llamador
     * no debe saltar.
     */
    inner class Stream {
        private var framesSinceVoice = Int.MAX_VALUE
        private var pauseKeptFrames = 0

        fun decide(frame: ByteArray, future: List<ByteArray>): Boolean =
            decide(rmsDb(frame), future.size) { i -> rmsDb(future[i]) }

        /**
         * Igual que [decide] pero con el nivel de la trama actual y el de las
         * [aheadCount] tramas siguientes ya calculados, para no medir dos veces
         * la misma trama. [aheadLevelAt] solo se llama hasta [lookaheadFrames].
         */
        fun decide(levelDb: Double, aheadCount: Int, aheadLevelAt: (Int) -> Double): Boolean {
            if (!enabled) return true
            if (levelDb > thresholdDb) {
                framesSinceVoice = 0
                pauseKeptFrames = 0
                return true
            }
            if (framesSinceVoice != Int.MAX_VALUE) framesSinceVoice++
            if (framesSinceVoice <= keepAfterFrames) return true
            val lookahead = minOf(aheadCount, lookaheadFrames)
            for (i in 0 until lookahead) {
                if (aheadLevelAt(i) > thresholdDb) return true
            }
            if (pauseKeptFrames < maxPauseFrames) {
                pauseKeptFrames++
                return true
            }
            return false
        }

        /**
         * Actualiza el estado con una trama que igual se conserva porque no hay
         * suficiente audio por delante para decidir. No salta: solo mantiene la
         * memoria de voz/pausa al dia para cuando llegue el siguiente bloque.
         */
        fun observe(frame: ByteArray) = observe(rmsDb(frame))

        fun observe(levelDb: Double) {
            if (!enabled) return
            if (levelDb > thresholdDb) {
                framesSinceVoice = 0
                pauseKeptFrames = 0
                return
            }
            if (framesSinceVoice != Int.MAX_VALUE) framesSinceVoice++
            if (framesSinceVoice <= keepAfterFrames) return
            if (pauseKeptFrames < maxPauseFrames) pauseKeptFrames++
        }
    }

    private fun rmsDb(pcm: ByteArray, offset: Int, length: Int): Double {
        val samples = length / 2
        if (samples <= 0) return MIN_DBFS
        var sumSq = 0.0
        for (i in 0 until samples) {
            val lo = pcm[offset + i * 2].toInt() and 0xFF
            val hi = pcm[offset + i * 2 + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort().toDouble()
            sumSq += sample * sample
        }
        val rms = sqrt(sumSq / samples)
        if (rms <= 0.0) return MIN_DBFS
        return (20.0 * log10(rms / 32768.0)).coerceAtLeast(MIN_DBFS)
    }

    companion object {
        const val REFERENCE_WINDOW_MS = 1_200
        const val NOISE_FLOOR_WINDOW_MS = 4_000
        const val REFERENCE_PERCENTILE = 0.90
        const val NOISE_PERCENTILE = 0.10
        const val VOICE_ABOVE_NOISE_DB = 6.0
        const val VOICE_BELOW_REFERENCE_DB = 15.0
        const val MIN_VOICE_BELOW_REFERENCE_DB = 10.0
        const val MIN_SEPARATION_DB = 12.0
        const val MIN_REFERENCE_DBFS = -60.0
        const val MIN_REFERENCE_FRAMES = 10
        const val KEEP_BEFORE_VOICE_MS = 200
        const val KEEP_AFTER_VOICE_MS = 400
        const val MAX_PAUSE_KEPT_MS = 300
        const val LOOKAHEAD_MS = KEEP_BEFORE_VOICE_MS
        const val MIN_DBFS = -120.0

        /** Bytes de la ventana de referencia a 16 kHz PCM16. */
        fun referenceWindowBytes(sampleRate: Int = 16_000): Int =
            (sampleRate * 2 * REFERENCE_WINDOW_MS) / 1000

        /** Bytes de la ventana del piso de ruido a 16 kHz PCM16. */
        fun noiseFloorWindowBytes(sampleRate: Int = 16_000): Int =
            (sampleRate * 2 * NOISE_FLOOR_WINDOW_MS) / 1000

        private fun percentile(sorted: DoubleArray, p: Double): Double {
            if (sorted.isEmpty()) return Double.NaN
            if (sorted.size == 1) return sorted[0]
            val position = p * (sorted.size - 1)
            val low = floor(position).toInt()
            val high = ceil(position).toInt()
            return if (low == high) {
                sorted[low]
            } else {
                sorted[low] + (position - low) * (sorted[high] - sorted[low])
            }
        }
    }
}
