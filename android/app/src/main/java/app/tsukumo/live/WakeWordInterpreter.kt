package app.tsukumo.live

import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Tensor element type as far as [WakeWordModel] cares. */
enum class WakeWordTensorType { INT8, UINT8, OTHER }

/**
 * The small part of a TFLite interpreter that [WakeWordModel] uses. Keeping it
 * behind an interface lets the stride, quantization and sample accounting be
 * tested on the JVM without loading LiteRT.
 */
interface WakeWordInterpreter : AutoCloseable {
    fun allocateTensors()
    fun inputShape(): IntArray
    fun inputType(): WakeWordTensorType
    fun inputScale(): Float
    fun inputZeroPoint(): Int
    fun outputShape(): IntArray
    fun outputType(): WakeWordTensorType
    fun outputScale(): Float
    fun outputZeroPoint(): Int
    fun run(input: ByteBuffer, output: Array<ByteArray>)

    /**
     * Drops every bit of runtime state so the interpreter behaves like a fresh
     * one: the model is a streaming model whose state lives in resource
     * variables, and [Interpreter.resetVariableTensors] does not clear those,
     * so the production adapter rebuilds the interpreter.
     *
     * Call it on the same thread as [run]. The adapter is not synchronized.
     */
    fun reset()
    override fun close()
}

/** Production adapter over a LiteRT [Interpreter]. */
class TensorFlowLiteInterpreter internal constructor(
    modelBytes: ByteBuffer,
    private val createInterpreter: (ByteBuffer) -> Interpreter,
) : WakeWordInterpreter {
    constructor(modelBytes: ByteBuffer) : this(modelBytes, { view -> Interpreter(view) })

    // One allocation for the life of this adapter. [modelBuffer] is the
    // read-only view; [modelBacking] keeps that allocation reachable.
    // Each interpreter is built from its own read-only view, so reset does
    // not copy the model again.
    private val modelBacking: ByteBuffer
    private val modelBuffer: ByteBuffer
    private var interpreter: Interpreter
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

    override fun allocateTensors() = interpreter.allocateTensors()

    override fun inputShape(): IntArray = interpreter.getInputTensor(0).shape()

    override fun inputType(): WakeWordTensorType = interpreter.getInputTensor(0).dataType().toType()

    override fun inputScale(): Float = interpreter.getInputTensor(0).quantizationParams().scale

    override fun inputZeroPoint(): Int = interpreter.getInputTensor(0).quantizationParams().zeroPoint

    override fun outputShape(): IntArray = interpreter.getOutputTensor(0).shape()

    override fun outputType(): WakeWordTensorType = interpreter.getOutputTensor(0).dataType().toType()

    override fun outputScale(): Float = interpreter.getOutputTensor(0).quantizationParams().scale

    override fun outputZeroPoint(): Int = interpreter.getOutputTensor(0).quantizationParams().zeroPoint

    override fun run(input: ByteBuffer, output: Array<ByteArray>) {
        checkOpen()
        interpreter.run(input, output)
    }

    override fun reset() {
        checkOpen()
        // Allocate the replacement before touching the live interpreter. A
        // failure while building it must leave the current one usable, and a
        // reset after close() must not construct another native instance.
        val next = createInterpreter(modelView())
        try {
            next.allocateTensors()
        } catch (t: Throwable) {
            runCatching { next.close() }
            throw t
        }
        val previous = interpreter
        interpreter = next
        previous.close()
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
        // Touch the allocation so it stays reachable for as long as the views do.
        check(modelBacking.capacity() == modelBuffer.capacity())
        return modelBuffer.asReadOnlyBuffer().order(ByteOrder.nativeOrder()).apply { rewind() }
    }

}

internal fun DataType.toType(): WakeWordTensorType = when (this) {
    DataType.INT8 -> WakeWordTensorType.INT8
    DataType.UINT8 -> WakeWordTensorType.UINT8
    else -> WakeWordTensorType.OTHER
}
