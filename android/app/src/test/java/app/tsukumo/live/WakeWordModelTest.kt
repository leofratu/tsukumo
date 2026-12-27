package app.tsukumo.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.math.abs

class WakeWordModelTest {
    private class FakeInterpreter(
        private val stride: Int = 3,
        private val outputByte: Byte = 255.toByte(),
        private val inType: WakeWordTensorType = WakeWordTensorType.INT8,
        private val inShape: IntArray = intArrayOf(1, stride, MicroFrontend.FEATURE_SIZE),
        private val inScale: Float = 26f / 255f,
        private val outType: WakeWordTensorType = WakeWordTensorType.UINT8,
        private val outShape: IntArray = intArrayOf(1, 1),
        private val failAllocate: Boolean = false,
    ) : WakeWordInterpreter {
        var runs = 0
        var resets = 0
        var closes = 0
        var failRuns = false
        val fedInputs = mutableListOf<ByteArray>()

        override fun allocateTensors() {
            if (failAllocate) throw IllegalStateException("allocate failed")
        }
        override fun inputShape() = inShape
        override fun inputType() = inType
        override fun inputScale() = inScale
        override fun inputZeroPoint() = -128
        override fun outputShape() = outShape
        override fun outputType() = outType
        override fun outputScale() = 1f / 256f
        override fun outputZeroPoint() = 0

        override fun run(input: ByteBuffer, output: Array<ByteArray>) {
            if (failRuns) throw RuntimeException("interpreter failed")
            runs++
            val bytes = ByteArray(input.remaining())
            input.duplicate().get(bytes)
            fedInputs.add(bytes)
            output[0][0] = outputByte
        }

        override fun reset() {
            resets++
        }

        override fun close() { closes++ }
    }

    private fun faces(value: Float = 0.5f) = FloatArray(MicroFrontend.FEATURE_SIZE) { value }

    @Test
    fun `stride and sample accounting come from the model input shape`() {
        val model = WakeWordModel(FakeInterpreter(), WakeWordDecision(windowSize = 1))
        assertEquals(3, model.stride)
        assertEquals(3 * AudioFramer.SAMPLES_PER_CHUNK, model.samplesPerInference)
        model.close()
    }

    @Test
    fun `one inference covers stride chunks so the refractory lasts two seconds of audio`() {
        val model = WakeWordModel(
            FakeInterpreter(stride = 3),
            WakeWordDecision(windowSize = 1, threshold = 0.9f),
        )
        var detections = 0
        // 100 inferences = 300 frames. The first fires on inference 1; with
        // correct 480-sample accounting the refractory is 67 inferences, so a
        // second detection lands well inside 100. With the old 160-sample
        // accounting the second would need 201 inferences and this fails.
        repeat(300) {
            if (model.accept(faces(0.9f)) != null) detections++
        }
        assertEquals(2, detections)
    }

    @Test
    fun `output byte is dequantized to a probability`() {
        val model = WakeWordModel(
            FakeInterpreter(outputByte = 128.toByte()),
            WakeWordDecision(windowSize = 1, threshold = 0.9f),
        )
        repeat(3) { model.accept(faces(0.0f)) }
        assertEquals(0.5f, model.lastProbability, 0.0001f)
    }

    @Test
    fun `features are quantized and clamped to the input quantization`() {
        val fake = FakeInterpreter(stride = 1)
        val model = WakeWordModel(fake, WakeWordDecision(windowSize = 1, threshold = 2f))
        model.accept(FloatArray(MicroFrontend.FEATURE_SIZE) { -1000f })
        model.accept(faces(0.0f))
        model.accept(faces(1000f))
        assertEquals((-128).toByte(), fake.fedInputs[0][0])
        assertEquals((-128).toByte(), fake.fedInputs[1][0])
        assertEquals(127.toByte(), fake.fedInputs[2][0])
        // 0.5 / (26/255) - 128 = -123.1, rounds to -123.
        model.accept(faces(0.5f))
        assertEquals((-123).toByte(), fake.fedInputs[3][0])
        model.close()
    }

    @Test
    fun `reset clears the pending frame and rebuilds the interpreter state`() {
        val fake = FakeInterpreter(stride = 3)
        val model = WakeWordModel(fake, WakeWordDecision(windowSize = 1, threshold = 0.9f))
        // Three frames score once and clear the buffer. The fourth stays
        // pending, so reset has to drop it or the next two frames would infer.
        repeat(4) { model.accept(faces(0.9f)) }
        assertEquals(1, fake.runs)
        assertTrue(model.lastProbability > 0f)
        model.reset()
        assertEquals(1, fake.resets)
        assertEquals(0f, model.lastProbability, 0f)
        model.accept(faces())
        model.accept(faces())
        assertEquals(1, fake.runs)
        model.accept(faces())
        assertEquals(2, fake.runs)
        model.close()
    }

    @Test
    fun `a runtime failure stays latched off through reset`() {
        val fake = FakeInterpreter(stride = 1)
        val model = WakeWordModel(fake, WakeWordDecision(windowSize = 1, threshold = 2f))
        model.accept(faces(0.9f))
        assertEquals(1, fake.runs)
        fake.failRuns = true
        assertThrows(RuntimeException::class.java) {
            model.accept(faces(0.9f))
        }
        assertEquals(1, fake.runs)
        model.reset()
        assertEquals(0, fake.resets)
        assertEquals(0f, model.lastProbability, 0f)
        assertNull(model.accept(faces(0.9f)))
        assertEquals(1, fake.runs)
        model.close()
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a non 40 feature frame is rejected`() {
        WakeWordModel(FakeInterpreter(), WakeWordDecision(windowSize = 1)).accept(FloatArray(39))
    }

    @Test
    fun `float quantization stays within one step of the integer feature scaling`() {
        // The frontend publishes uint16 features. Training divided those by 25.6
        // (into about 0..26) and the int8 model uses scale 26/255, zero point -128.
        // The integer form of that same scaling is (raw * 256 + 333) / 666 - 128.
        val fake = FakeInterpreter(stride = 1)
        val model = WakeWordModel(fake, WakeWordDecision(windowSize = 1, threshold = 2f))
        for (raw in intArrayOf(0, 1, 50, 200, 400, 600, 663, 670, 800, 2000)) {
            val asFloat = raw / 25.6f
            model.accept(FloatArray(MicroFrontend.FEATURE_SIZE) { asFloat })
            val expected = (((raw * 256) + 333) / 666 - 128).coerceIn(-128, 127)
            val actual = fake.fedInputs.last()[0].toInt()
            assertTrue(
                "raw=$raw quantized to $actual, integer scaling is $expected",
                abs(actual - expected) <= 1,
            )
        }
        model.close()
    }

    @Test
    fun `constructor validates every input and output tensor contract`() {
        val cases = listOf(
            FakeInterpreter(inType = WakeWordTensorType.UINT8),
            FakeInterpreter(inShape = intArrayOf(MicroFrontend.FEATURE_SIZE)),
            FakeInterpreter(inShape = intArrayOf(2, 3, MicroFrontend.FEATURE_SIZE)),
            FakeInterpreter(inShape = intArrayOf(1, 0, MicroFrontend.FEATURE_SIZE)),
            FakeInterpreter(inShape = intArrayOf(1, 3, MicroFrontend.FEATURE_SIZE + 1)),
            FakeInterpreter(inScale = 0f),
            FakeInterpreter(outType = WakeWordTensorType.INT8),
            FakeInterpreter(outShape = intArrayOf(1)),
            FakeInterpreter(outShape = intArrayOf(2, 1)),
            FakeInterpreter(outShape = intArrayOf(1, 2)),
        )
        for (fake in cases) {
            assertThrows(IllegalArgumentException::class.java) {
                WakeWordModel(fake, WakeWordDecision(windowSize = 1))
            }
            assertEquals("closed after failed construction", 1, fake.closes)
        }
        val allocateFail = FakeInterpreter(failAllocate = true)
        assertThrows(IllegalStateException::class.java) {
            WakeWordModel(allocateFail, WakeWordDecision(windowSize = 1))
        }
        assertEquals(1, allocateFail.closes)
    }

    @Test
    fun `model exposes tensor diagnostics stride and inference count`() {
        val fake = FakeInterpreter(stride = 1)
        val model = WakeWordModel(fake, WakeWordDecision(windowSize = 1, threshold = 2f))
        assertEquals(1, model.stride)
        assertEquals(AudioFramer.SAMPLES_PER_CHUNK, model.samplesPerInference)
        assertTrue(model.tensorDescription.contains("input [1, 1, 40]"))
        assertTrue(model.tensorDescription.contains("scale="))
        assertEquals(0, model.inferenceCount)
        model.accept(faces(0.1f))
        assertEquals(1, model.inferenceCount)
        assertTrue(faces(0.1f).size > 0)
        model.close()
        assertEquals(1, fake.closes)
    }

    @Test
    fun `interpreter adapter fails fast when the native model cannot load`() {
        assertThrows(Throwable::class.java) {
            TensorFlowLiteInterpreter(ByteBuffer.allocateDirect(4))
        }
    }
}
