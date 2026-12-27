package app.tsukumo.live

import android.content.res.AssetManager
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Scores a PCM16 window with the C2 pipeline: raw 16-bit samples as float,
 * 32-band mel, `x / 10 + 2`, 76-frame windows every 8 frames through the
 * embedding encoder, classifier and maximum probability.
 *
 * Confined to the audio thread like [WakeWordModel]. Buffers are reserved
 * once for the normal 2 s input; shorter clips resize only when their length
 * differs from the previous one.
 */
class WakeWordConfirmModel(
    private val mel: WakeWordConfirmInterpreter,
    private val embedding: WakeWordConfirmInterpreter,
    private val classifier: WakeWordConfirmInterpreter,
    override val cutoff: Float,
) : WakeWordConfirmation {
    private var melSamples = 0
    private var melInput = FloatArray(0)
    private var melScratch = FloatArray(0)
    private val window = FloatArray(WINDOW_FRAMES * MEL_BINS)
    private var closed = false

    init {
        try {
            require(cutoff > 0f && cutoff < 1f) { "cutoff must be between 0 and 1, was $cutoff" }
            resizeMel(FULL_SAMPLES)
            embedding.allocateTensors()
            classifier.allocateTensors()
        } catch (t: Throwable) {
            closed = true
            closeAll()
            throw t
        }
    }

    override fun score(pcm: ByteArray): Float? {
        check(!closed) { "confirmation model is closed" }
        require(pcm.size % BYTES_PER_SAMPLE == 0) {
            "PCM length must be a whole number of 16-bit samples, was ${pcm.size}"
        }
        val samples = pcm.size / BYTES_PER_SAMPLE
        if (samples < MIN_MEL_SAMPLES) return null
        if (samples != melSamples) resizeMel(samples)
        for (index in 0 until samples) {
            val low = pcm[index * 2].toInt() and 0xFF
            val high = pcm[index * 2 + 1].toInt()
            melInput[index] = ((high shl 8) or low).toShort().toFloat()
        }
        mel.setInput(melInput)
        mel.invoke()
        val raw = mel.output()
        require(raw.size % MEL_BINS == 0) {
            "mel output size ${raw.size} is not a multiple of $MEL_BINS"
        }
        val frames = raw.size / MEL_BINS
        if (frames < WINDOW_FRAMES) return null
        if (melScratch.size != raw.size) melScratch = FloatArray(raw.size)
        for (index in raw.indices) melScratch[index] = raw[index] / MEL_SCALE + MEL_OFFSET

        var best = Float.NEGATIVE_INFINITY
        val lastStart = frames - WINDOW_FRAMES
        var start = 0
        while (start <= lastStart) {
            copyWindow(start)
            embedding.setInput(window)
            embedding.invoke()
            val encoded = embedding.output()
            require(encoded.size == EMBEDDING_SIZE) {
                "embedding output size ${encoded.size}, expected $EMBEDDING_SIZE"
            }
            classifier.setInput(encoded)
            classifier.invoke()
            val probabilities = classifier.output()
            require(probabilities.isNotEmpty()) { "classifier returned no probability" }
            val score = probabilities[0]
            if (score > best) best = score
            start += HOP_FRAMES
        }
        return best
    }

    override fun close() {
        if (closed) return
        closed = true
        closeAll()
    }

    private fun resizeMel(samples: Int) {
        mel.resizeInput(intArrayOf(1, samples))
        mel.allocateTensors()
        melSamples = samples
        if (melInput.size != samples) melInput = FloatArray(samples)
    }

    private fun copyWindow(start: Int) {
        var source = start * MEL_BINS
        var target = 0
        repeat(WINDOW_FRAMES) {
            System.arraycopy(melScratch, source, window, target, MEL_BINS)
            source += MEL_BINS
            target += MEL_BINS
        }
    }

    private fun closeAll() {
        runCatching { mel.close() }
        runCatching { embedding.close() }
        runCatching { classifier.close() }
    }

    companion object {
        const val WINDOW_SECONDS = 2
        const val WINDOW_SAMPLES = WINDOW_SECONDS * 16_000
        const val WINDOW_BYTES = WINDOW_SAMPLES * 2
        const val WINDOW_FRAMES = 76
        const val HOP_FRAMES = 8
        const val MEL_BINS = 32
        const val EMBEDDING_SIZE = 96
        private const val FULL_SAMPLES = WINDOW_SAMPLES
        private const val BYTES_PER_SAMPLE = 2
        private const val MEL_SCALE = 10f
        private const val MEL_OFFSET = 2f
        private const val MIN_MEL_SAMPLES = 560
        private const val ASSET_DIR = "wakewords/"

        fun load(
            assetManager: AssetManager,
            melAsset: String,
            embeddingAsset: String,
            classifierAsset: String,
            cutoff: Float,
        ): WakeWordConfirmModel = load(
            melAsset = melAsset,
            embeddingAsset = embeddingAsset,
            classifierAsset = classifierAsset,
            cutoff = cutoff,
            open = { name -> openAsset(assetManager, ASSET_DIR + name) },
        )

        internal fun load(
            melAsset: String,
            embeddingAsset: String,
            classifierAsset: String,
            cutoff: Float,
            open: (String) -> WakeWordConfirmInterpreter,
        ): WakeWordConfirmModel {
            val mel = open(melAsset)
            val embedding = try {
                open(embeddingAsset)
            } catch (t: Throwable) {
                runCatching { mel.close() }
                throw t
            }
            val classifier = try {
                open(classifierAsset)
            } catch (t: Throwable) {
                runCatching { embedding.close() }
                runCatching { mel.close() }
                throw t
            }
            val model = WakeWordConfirmModel(mel, embedding, classifier, cutoff)
            try {
                val probe = model.score(ByteArray(WINDOW_BYTES))
                check(probe != null && probe.isFinite()) {
                    "confirmation model returned a non-finite score on silence: $probe"
                }
            } catch (t: Throwable) {
                model.close()
                throw t
            }
            return model
        }

        private fun openAsset(assetManager: AssetManager, name: String): WakeWordConfirmInterpreter {
            val bytes = assetManager.open(name).use { it.readBytes() }
            val buffer = ByteBuffer.allocateDirect(bytes.size)
                .order(ByteOrder.nativeOrder())
                .put(bytes)
                .apply { flip() }
            return TensorFlowLiteConfirmInterpreter(buffer)
        }
    }
}
