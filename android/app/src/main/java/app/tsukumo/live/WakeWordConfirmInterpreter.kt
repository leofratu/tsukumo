package app.tsukumo.live

import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Small float-tensor interpreter used by [WakeWordConfirmModel]. Keeping it
 * behind an interface lets the confirmation pipeline run on the JVM with a
 * fake interpreter instead of LiteRT.
 */
interface WakeWordConfirmInterpreter : AutoCloseable {
    fun resizeInput(shape: IntArray)
    fun allocateTensors()
    fun setInput(values: FloatArray)
    fun invoke()
    fun output(): FloatArray
    override fun close()
}

/** Production adapter over a LiteRT [Interpreter] with float32 tensors. */
class TensorFlowLiteConfirmInterpreter internal constructor(
    modelBytes: ByteBuffer,
    private val createInterpreter: (ByteBuffer) -> Interpreter,
) : WakeWordConfirmInterpreter {
    constructor(modelBytes: ByteBuffer) : this(modelBytes, { view -> Interpreter(view) })

    private val modelBacking: ByteBuffer
    private val modelBuffer: ByteBuffer
    private val interpreter: Interpreter
    private var inputBuffer: ByteBuffer = ByteBuffer.allocateDirect(0)
    private var outputBuffer: ByteBuffer = ByteBuffer.allocateDirect(0)
    private var inputValues: FloatArray = FloatArray(0)
    private var outputValues: FloatArray = FloatArray(0)
    private var closed = false

    init {
        val source = modelBytes.duplicate().apply { rewind() }
        modelBacking = ByteBuffer.allocateDirect(source.remaining())
            .order(ByteOrder.nativeOrder())
            .put(source)
            .apply { rewind() }
        modelBuffer = modelBacking.asReadOnlyBuffer().order(ByteOrder.nativeOrder())
        interpreter = createInterpreter(modelView())
    }

    override fun resizeInput(shape: IntArray) {
        checkOpen()
        interpreter.resizeInput(0, shape)
    }

    override fun allocateTensors() {
        checkOpen()
        interpreter.allocateTensors()
        val inputCount = interpreter.getInputTensor(0).shape().fold(1, Int::times)
        val outputCount = interpreter.getOutputTensor(0).shape().fold(1, Int::times)
        inputBuffer = ByteBuffer.allocateDirect(inputCount * FLOAT_BYTES)
            .order(ByteOrder.nativeOrder())
        outputBuffer = ByteBuffer.allocateDirect(outputCount * FLOAT_BYTES)
            .order(ByteOrder.nativeOrder())
        inputValues = FloatArray(inputCount)
        outputValues = FloatArray(outputCount)
    }

    override fun setInput(values: FloatArray) {
        checkOpen()
        require(values.size == inputValues.size) {
            "expected ${inputValues.size} input values, got ${values.size}"
        }
        values.copyInto(inputValues)
        inputBuffer.clear()
        inputBuffer.asFloatBuffer().put(inputValues)
    }

    override fun invoke() {
        checkOpen()
        inputBuffer.rewind()
        outputBuffer.clear()
        interpreter.run(inputBuffer, outputBuffer)
    }

    override fun output(): FloatArray {
        checkOpen()
        outputBuffer.rewind()
        outputBuffer.asFloatBuffer().get(outputValues)
        return outputValues
    }

    override fun close() {
        if (closed) return
        closed = true
        interpreter.close()
    }

    private fun checkOpen() {
        if (closed) throw IllegalStateException("interpreter is closed")
    }

    private fun modelView(): ByteBuffer {
        check(modelBacking.capacity() == modelBuffer.capacity())
        return modelBuffer.asReadOnlyBuffer().order(ByteOrder.nativeOrder()).apply { rewind() }
    }

    private companion object {
        const val FLOAT_BYTES = 4
    }
}
