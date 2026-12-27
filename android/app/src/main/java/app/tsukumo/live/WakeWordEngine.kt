package app.tsukumo.live

import android.content.res.AssetManager
import android.util.Log
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Wires PCM framing, the native audio frontend and the wake-word model together.
 *
 * Not thread-safe. The service keeps this object on the `wake-word`
 * audio loop, which is the only thread that calls [processPcm], [reset] and
 * [close]. A future session reset has to be posted onto that thread: [reset]
 * closes the native interpreter, so a call from elsewhere during [processPcm]
 * is a use-after-free.
 */
class WakeWordEngine(
    assetManager: AssetManager,
    private val decision: WakeWordDecision,
    modelAsset: String = MODEL_ASSET,
) : Closeable {
    private val framer = AudioFramer()
    private val frontend: MicroFrontend
    private val model: WakeWordModel
    /** Optional second stage, loaded with the model; null without `confirm`. */
    val confirmation: WakeWordConfirmation?
    private val stats = ListeningStats().also { accumulator ->
        accumulator.listener = ListeningStats.SecondListener { peak, average, rmsDb, featureMax ->
            Log.i(WakeWordService.TAG, ListeningStats.formatLine(peak, average, rmsDb, featureMax))
        }
    }
    private val chunkScratch = ByteArray(AudioFramer.CHUNK_BYTES * SCRATCH_CHUNKS)
    private val chunkBuffer = ByteBuffer.allocateDirect(AudioFramer.CHUNK_BYTES)
        .order(ByteOrder.nativeOrder())

    /** Probability of the most recent model inference. Zero after [reset]. */
    val lastScore: Float get() = model.lastProbability

    /** Inferences performed since this engine was created. Visible to tests. */
    internal val inferenceCount: Int get() = model.inferenceCount

    init {
        val createdFrontend = MicroFrontend()
        var createdModel: WakeWordModel? = null
        var createdConfirmation: WakeWordConfirmation? = null
        try {
            val bytes = assetManager.open(modelAsset).use { it.readBytes() }
            val modelBuffer = ByteBuffer.allocateDirect(bytes.size)
                .order(ByteOrder.nativeOrder())
                .put(bytes)
                .apply { flip() }
            createdModel = WakeWordModel(modelBuffer, decision)
            if (BuildConfig.WAKE_CONFIRM) {
                createdConfirmation = WakeWordConfirmModel.load(
                    assetManager = assetManager,
                    melAsset = BuildConfig.WAKE_CONFIRM_MEL,
                    embeddingAsset = BuildConfig.WAKE_CONFIRM_EMBEDDING,
                    classifierAsset = BuildConfig.WAKE_CONFIRM_CLASSIFIER,
                    cutoff = BuildConfig.WAKE_CONFIRM_CUTOFF,
                )
            }
        } catch (t: Throwable) {
            runCatching { createdConfirmation?.close() }
            runCatching { createdModel?.close() }
            runCatching { createdFrontend.close() }
            throw t
        }
        frontend = createdFrontend
        val readyModel = checkNotNull(createdModel)
        model = readyModel
        confirmation = createdConfirmation
        Log.i(WakeWordService.TAG, "model ${readyModel.tensorDescription}")
        if (confirmation != null) {
            Log.i(
                WakeWordService.TAG,
                "confirmation cutoff=${BuildConfig.WAKE_CONFIRM_CUTOFF}",
            )
        }
    }

    /**
     * Feeds mono 16-bit little-endian PCM at 16 kHz. Returns the detection
     * average in [0,1] on the call where the wake word fires, otherwise null.
     */
    fun processPcm(pcm: ByteArray, length: Int): Float? = processPcm(pcm, 0, length)

    fun processPcm(pcm: ByteArray, offset: Int, length: Int): Float? {
        require(offset >= 0) { "offset must not be negative: $offset" }
        require(length >= 0) { "length must not be negative: $length" }
        require(offset <= pcm.size - length) {
            "range [$offset, ${offset + length}) does not fit in ${pcm.size} bytes"
        }
        var detection: Float? = null
        var processed = 0
        // AudioFramer writes whole chunks into the fixed chunkScratch; slicing
        // the input bounds the number of chunks per append to SCRATCH_CHUNKS.
        while (processed < length) {
            val step = minOf(length - processed, MAX_APPEND_BYTES)
            val chunks = framer.append(pcm, offset + processed, step, chunkScratch)
            processed += step
            for (index in 0 until chunks) {
                chunkBuffer.clear()
                chunkBuffer.put(
                    chunkScratch,
                    index * AudioFramer.CHUNK_BYTES,
                    AudioFramer.CHUNK_BYTES,
                )
                chunkBuffer.rewind()
                val output = frontend.process(chunkBuffer)
                if (output.features.isEmpty()) continue
                val features = output.features
                for (value in features) stats.noteFeature(value)
                val inferences = model.inferenceCount
                val result = model.accept(features)
                if (model.inferenceCount != inferences) {
                    stats.noteProbability(model.lastProbability)
                    if (decision.lastAverageValid) stats.noteWindowAverage(decision.lastAverage)
                }
                if (result != null) detection = result
            }
            stats.addPcm(pcm, offset + processed - step, step)
        }
        return detection
    }

    /** Clears framing, frontend and model state. Only from the [processPcm] thread. */
    fun reset() {
        framer.reset()
        frontend.reset()
        model.reset()
        stats.reset()
    }

    override fun close() {
        try {
            confirmation?.close()
        } finally {
            try {
                model.close()
            } finally {
                frontend.close()
            }
        }
    }

    companion object {
        const val MODEL_ASSET = "wakewords/${BuildConfig.WAKE_MODEL}.tflite"
        private const val SCRATCH_CHUNKS = 16

        /**
         * Largest single framer append that can emit at most [SCRATCH_CHUNKS]
         * chunks: a partial chunk of up to CHUNK_BYTES - 1 bytes may be pending.
         */
        private const val MAX_APPEND_BYTES =
            AudioFramer.CHUNK_BYTES * SCRATCH_CHUNKS - (AudioFramer.CHUNK_BYTES - 1)
    }
}
