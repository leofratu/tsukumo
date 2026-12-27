package app.tsukumo.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordConfirmModelTest {
    private class FakeInterpreter(
        initialInputSize: Int = 0,
        initialOutputSize: Int = 0,
    ) : WakeWordConfirmInterpreter {
        val resized = mutableListOf<IntArray>()
        var allocations = 0
        var closes = 0
        val inputs = mutableListOf<FloatArray>()
        var invocations = 0
        var outputProvider: () -> FloatArray = { FloatArray(0) }
        var expectedOutputSize: Int = initialOutputSize
        private var inputSize = initialInputSize
        private var outputSize = initialOutputSize
        private var allocated = false
        private var closed = false

        override fun resizeInput(shape: IntArray) {
            checkOpen()
            resized += shape.copyOf()
            inputSize = shape.fold(1, Int::times)
            allocated = false
        }

        override fun allocateTensors() {
            checkOpen()
            allocations++
            allocated = true
            outputSize = expectedOutputSize
        }

        override fun setInput(values: FloatArray) {
            checkOpen()
            check(allocated) { "allocateTensors() required before setInput" }
            require(values.size == inputSize) {
                "expected $inputSize input values, got ${values.size}"
            }
            inputs += values.copyOf()
        }

        override fun invoke() {
            checkOpen()
            check(allocated) { "allocateTensors() required before invoke" }
            invocations++
        }

        override fun output(): FloatArray {
            checkOpen()
            check(allocated) { "allocateTensors() required before output" }
            val values = outputProvider()
            require(values.size == outputSize) {
                "expected $outputSize output values, got ${values.size}"
            }
            return values
        }

        override fun close() {
            if (closed) return
            closed = true
            closes++
        }

        private fun checkOpen() {
            check(!closed) { "interpreter is closed" }
        }
    }

    private fun pcm(samples: Int): ByteArray {
        val bytes = ByteArray(samples * 2)
        for (index in 0 until samples) {
            val value = ((index * 37) % 65536 - 32768).toShort()
            bytes[index * 2] = (value.toInt() and 0xFF).toByte()
            bytes[index * 2 + 1] = ((value.toInt() shr 8) and 0xFF).toByte()
        }
        return bytes
    }

    private fun melOutput(frames: Int): FloatArray =
        FloatArray(frames * WakeWordConfirmModel.MEL_BINS) { index ->
            val frame = index / WakeWordConfirmModel.MEL_BINS
            val bin = index % WakeWordConfirmModel.MEL_BINS
            frame + bin * 0.1f
        }

    private inner class Harness(
        val cutoff: Float = 0.5f,
        melFrames: Int = 197,
    ) {
        val mel = FakeInterpreter()
        val embedding = FakeInterpreter(
            WakeWordConfirmModel.WINDOW_FRAMES * WakeWordConfirmModel.MEL_BINS,
            WakeWordConfirmModel.EMBEDDING_SIZE,
        )
        val classifier = FakeInterpreter(WakeWordConfirmModel.EMBEDDING_SIZE, 1)
        var scores = ArrayDeque<Float>()
        val model: WakeWordConfirmModel

        init {
            melOutputs(melFrames)
            embedding.outputProvider = { FloatArray(WakeWordConfirmModel.EMBEDDING_SIZE) { 1f } }
            classifier.outputProvider = { floatArrayOf(scores.removeFirstOrNull() ?: 0f) }
            model = WakeWordConfirmModel(mel, embedding, classifier, cutoff)
        }

        fun melOutputs(frames: Int) {
            mel.expectedOutputSize = frames * WakeWordConfirmModel.MEL_BINS
            mel.outputProvider = { melOutput(frames) }
        }
    }

    @Test
    fun `pipeline feeds raw samples, transforms mel and slides 76 frame windows every 8`() {
        val h = Harness()
        repeat(16) { h.scores.addLast(it / 100f) }
        val input = pcm(WakeWordConfirmModel.WINDOW_SAMPLES)

        assertEquals(1, h.mel.allocations)
        assertEquals(1, h.embedding.allocations)
        assertEquals(1, h.classifier.allocations)
        assertEquals(0.15f, h.model.score(input)!!, 0.0001f)

        assertEquals(1, h.mel.resized.size)
        assertEquals(listOf(1, WakeWordConfirmModel.WINDOW_SAMPLES), h.mel.resized.single().toList())
        assertEquals(1, h.mel.allocations)
        assertEquals(-32768f, h.mel.inputs.single()[0], 0f)
        val second = ((37 % 65536) - 32768).toShort().toFloat()
        assertEquals(second, h.mel.inputs.single()[1], 0f)

        // 197 frames allow starts 0, 8, ..., 120: 16 windows of 76x32.
        assertEquals(16, h.embedding.inputs.size)
        val window = h.embedding.inputs.first()
        assertEquals(76 * 32, window.size)
        // Frame 0, bin 0: raw 0 -> 0/10 + 2 = 2.
        assertEquals(2f, window[0], 0.0001f)
        // Frame 75, bin 31: raw 75 + 3.1 -> (78.1)/10 + 2 = 9.81.
        assertEquals(9.81f, window[75 * 32 + 31], 0.0001f)
        // Second window starts at frame 8: raw frame 8 -> 8/10 + 2 = 2.8.
        assertEquals(2.8f, h.embedding.inputs[1][0], 0.0001f)

        // A second 2 s score reuses the reserved buffers and shape.
        repeat(16) { h.scores.addLast(0.2f) }
        h.model.score(input)
        assertEquals(1, h.mel.resized.size)
        assertEquals(1, h.mel.allocations)
        assertEquals(1, h.embedding.allocations)
        assertEquals(1, h.classifier.allocations)
        assertEquals(32, h.embedding.inputs.size)
    }

    @Test
    fun `score is the maximum window probability and cutoff accepts at the edge`() {
        val h = Harness(cutoff = 0.5f, melFrames = 93) // starts 0, 8, 16 -> 3 windows
        h.scores.addAll(listOf(0.2f, 0.7f, 0.3f))

        val score = h.model.score(pcm(WakeWordConfirmModel.WINDOW_SAMPLES))!!
        assertEquals(0.7f, score, 0.0001f)
        assertEquals(3, h.embedding.inputs.size)
        assertTrue(h.model.accepts(0.5f))
        assertTrue(h.model.accepts(0.7f))
        assertFalse(h.model.accepts(0.4999f))
    }

    @Test
    fun `audio too short for a window returns null and accepts`() {
        val h = Harness(melFrames = 75)
        assertNull(h.model.score(ByteArray(200)))
        assertTrue(h.mel.inputs.isEmpty())

        assertNull(h.model.score(pcm(12_000)))
        assertTrue(h.mel.inputs.isNotEmpty())
        assertTrue(h.embedding.inputs.isEmpty())

        // Enough for exactly one 76-frame window is scored.
        h.melOutputs(76)
        h.scores.addLast(0.9f)
        assertEquals(0.9f, h.model.score(pcm(12_800))!!, 0.0001f)
        assertEquals(1, h.embedding.inputs.size)
    }

    @Test
    fun `odd pcm length is rejected`() {
        val h = Harness()
        assertThrows(IllegalArgumentException::class.java) {
            h.model.score(ByteArray(3))
        }
    }

    @Test
    fun `score after close throws even for audio that would be too short`() {
        val h = Harness()
        h.model.close()
        assertThrows(IllegalStateException::class.java) {
            h.model.score(ByteArray(200))
        }
        assertThrows(IllegalStateException::class.java) {
            h.model.score(ByteArray(3))
        }
    }

    @Test
    fun `interpreter failure propagates and close frees all three once`() {
        val h = Harness(melFrames = 76)
        h.classifier.outputProvider = { throw IllegalStateException("classifier failed") }
        h.scores.addLast(0f)
        assertThrows(IllegalStateException::class.java) {
            h.model.score(pcm(12_800))
        }
        h.model.close()
        h.model.close()
        assertEquals(1, h.mel.closes)
        assertEquals(1, h.embedding.closes)
        assertEquals(1, h.classifier.closes)
    }

    @Test
    fun `failed construction closes every interpreter`() {
        for (failing in listOf("mel", "embedding", "classifier")) {
            val mel = FakeInterpreter()
            val embedding = FakeInterpreter(
                WakeWordConfirmModel.WINDOW_FRAMES * WakeWordConfirmModel.MEL_BINS,
                WakeWordConfirmModel.EMBEDDING_SIZE,
            )
            val classifier = FakeInterpreter(WakeWordConfirmModel.EMBEDDING_SIZE, 1)
            mel.expectedOutputSize = 197 * WakeWordConfirmModel.MEL_BINS
            val failingMel = if (failing == "mel") {
                object : WakeWordConfirmInterpreter by mel {
                    override fun allocateTensors() = throw IllegalStateException("mel alloc failed")
                }
            } else {
                mel
            }
            val failingEmbedding = if (failing == "embedding") {
                object : WakeWordConfirmInterpreter by embedding {
                    override fun allocateTensors() =
                        throw IllegalStateException("embedding alloc failed")
                }
            } else {
                embedding
            }
            val failingClassifier = if (failing == "classifier") {
                object : WakeWordConfirmInterpreter by classifier {
                    override fun allocateTensors() =
                        throw IllegalStateException("classifier alloc failed")
                }
            } else {
                classifier
            }
            assertThrows(IllegalStateException::class.java) {
                WakeWordConfirmModel(failingMel, failingEmbedding, failingClassifier, 0.5f)
            }
            assertEquals("$failing mel closes", 1, mel.closes)
            assertEquals("$failing embedding closes", 1, embedding.closes)
            assertEquals("$failing classifier closes", 1, classifier.closes)
        }
    }

    @Test
    fun `invalid cutoff closes every interpreter without allocating`() {
        for (cutoff in listOf(0f, 1f, Float.NaN)) {
            val mel = FakeInterpreter()
            val embedding = FakeInterpreter(
                WakeWordConfirmModel.WINDOW_FRAMES * WakeWordConfirmModel.MEL_BINS,
                WakeWordConfirmModel.EMBEDDING_SIZE,
            )
            val classifier = FakeInterpreter(WakeWordConfirmModel.EMBEDDING_SIZE, 1)
            assertThrows(IllegalArgumentException::class.java) {
                WakeWordConfirmModel(mel, embedding, classifier, cutoff)
            }
            assertEquals("$cutoff mel closes", 1, mel.closes)
            assertEquals("$cutoff embedding closes", 1, embedding.closes)
            assertEquals("$cutoff classifier closes", 1, classifier.closes)
            assertEquals("$cutoff mel allocations", 0, mel.allocations)
            assertTrue(embedding.closes == 1 && classifier.closes == 1)
        }
    }

    @Test
    fun `loader closes already opened interpreters when a later asset fails`() {
        val opened = mutableListOf<FakeInterpreter>()
        assertThrows(IllegalStateException::class.java) {
            WakeWordConfirmModel.load(
                melAsset = "mel",
                embeddingAsset = "emb",
                classifierAsset = "clf",
                cutoff = 0.5f,
                open = { name ->
                    if (name == "clf") throw IllegalStateException("missing $name")
                    FakeInterpreter().also { opened += it }
                },
            )
        }
        assertEquals(2, opened.size)
        assertTrue(opened.all { it.closes == 1 })
    }

    private fun probeFakes(
        melFrames: Int = 197,
        classifierOutput: () -> FloatArray = { floatArrayOf(0.25f) },
    ): Triple<FakeInterpreter, FakeInterpreter, FakeInterpreter> {
        val mel = FakeInterpreter().apply {
            expectedOutputSize = melFrames * WakeWordConfirmModel.MEL_BINS
            outputProvider = { melOutput(melFrames) }
        }
        val embedding = FakeInterpreter(
            WakeWordConfirmModel.WINDOW_FRAMES * WakeWordConfirmModel.MEL_BINS,
            WakeWordConfirmModel.EMBEDDING_SIZE,
        ).apply {
            outputProvider = { FloatArray(WakeWordConfirmModel.EMBEDDING_SIZE) { 1f } }
        }
        val classifier = FakeInterpreter(WakeWordConfirmModel.EMBEDDING_SIZE, 1).apply {
            outputProvider = classifierOutput
        }
        return Triple(mel, embedding, classifier)
    }

    @Test
    fun `loader scores two seconds of silence once after building the model`() {
        val (mel, embedding, classifier) = probeFakes()
        val opened = mapOf("mel" to mel, "emb" to embedding, "clf" to classifier)
        val model = WakeWordConfirmModel.load(
            melAsset = "mel",
            embeddingAsset = "emb",
            classifierAsset = "clf",
            cutoff = 0.5f,
            open = { opened.getValue(it) },
        )
        assertEquals(1, mel.inputs.size)
        assertEquals(WakeWordConfirmModel.WINDOW_SAMPLES, mel.inputs.single().size)
        assertTrue(mel.inputs.single().all { it == 0f })
        assertEquals(1, mel.allocations)
        assertEquals(1, embedding.allocations)
        assertEquals(1, classifier.allocations)
        assertEquals(16, embedding.invocations)
        assertEquals(16, classifier.invocations)
        model.close()
        assertEquals(1, mel.closes)
        assertEquals(1, embedding.closes)
        assertEquals(1, classifier.closes)
    }

    @Test
    fun `loader fails and closes all interpreters when the silence probe throws`() {
        val (mel, embedding, classifier) = probeFakes(
            classifierOutput = { throw IllegalStateException("probe failed") },
        )
        val opened = mapOf("mel" to mel, "emb" to embedding, "clf" to classifier)
        assertThrows(IllegalStateException::class.java) {
            WakeWordConfirmModel.load(
                melAsset = "mel",
                embeddingAsset = "emb",
                classifierAsset = "clf",
                cutoff = 0.5f,
                open = { opened.getValue(it) },
            )
        }
        assertEquals(1, mel.closes)
        assertEquals(1, embedding.closes)
        assertEquals(1, classifier.closes)
    }

    @Test
    fun `loader fails and closes all interpreters when the silence probe is not finite`() {
        val (mel, embedding, classifier) = probeFakes(
            classifierOutput = { floatArrayOf(Float.POSITIVE_INFINITY) },
        )
        val opened = mapOf("mel" to mel, "emb" to embedding, "clf" to classifier)
        val error = assertThrows(IllegalStateException::class.java) {
            WakeWordConfirmModel.load(
                melAsset = "mel",
                embeddingAsset = "emb",
                classifierAsset = "clf",
                cutoff = 0.5f,
                open = { opened.getValue(it) },
            )
        }
        assertTrue(error.message.orEmpty().contains("non-finite"))
        assertEquals(1, mel.closes)
        assertEquals(1, embedding.closes)
        assertEquals(1, classifier.closes)
    }

    @Test
    fun `loader fails and closes all interpreters when the silence probe returns no score`() {
        val (mel, embedding, classifier) = probeFakes(melFrames = 75)
        val opened = mapOf("mel" to mel, "emb" to embedding, "clf" to classifier)
        assertThrows(IllegalStateException::class.java) {
            WakeWordConfirmModel.load(
                melAsset = "mel",
                embeddingAsset = "emb",
                classifierAsset = "clf",
                cutoff = 0.5f,
                open = { opened.getValue(it) },
            )
        }
        assertEquals(1, mel.closes)
        assertEquals(1, embedding.closes)
        assertEquals(1, classifier.closes)
    }
}
