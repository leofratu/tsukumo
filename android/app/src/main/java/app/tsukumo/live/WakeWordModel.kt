package app.tsukumo.live

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Runs a microWakeWord streaming model (TFLite, int8 features in, uint8
 * probability out) and feeds the probability through [WakeWordDecision].
 *
 * Confined to one thread: the `wake-word` audio loop in production.
 * [accept], [reset] and [close] share the interpreter with no lock. Future
 * callers must post [reset] onto that same thread.
 */
class WakeWordModel(
    private val interpreter: WakeWordInterpreter,
    private val decision: WakeWordDecision,
) : AutoCloseable {
    constructor(modelBytes: ByteBuffer, decision: WakeWordDecision) :
        this(TensorFlowLiteInterpreter(modelBytes), decision)

    private val inputBuffer: ByteBuffer
    private val output = Array(1) { ByteArray(1) }
    private val inputScale: Float
    private val inputZeroPoint: Int
    private val outputScale: Float
    private val outputZeroPoint: Int
    private var enabled = true

    /** Number of feature frames the model consumes per inference (its stride). */
    val stride: Int

    /**
     * Audio samples covered by one inference. The frontend emits one 10 ms
     * frame per chunk and the model consumes [stride] frames per run, so one
     * inference accounts for stride * 160 samples of real audio.
     */
    val samplesPerInference: Int

    /** Probability from the most recent inference, for diagnostics and tests. */
    var lastProbability: Float = 0f
        private set

    /** How many inferences this model has run. Reset does not rewind it. */
    internal var inferenceCount: Int = 0
        private set

    /** Human-readable input/output tensor details, logged when the engine starts. */
    val tensorDescription: String

    init {
        try {
            interpreter.allocateTensors()
            val inputTensor = TensorShape(
                interpreter.inputType(),
                interpreter.inputShape(),
            )
            require(inputTensor.type == WakeWordTensorType.INT8) {
                "model input must be int8, was ${inputTensor.type}"
            }
            require(
                inputTensor.shape.size == 3 &&
                    inputTensor.shape[0] == 1 &&
                    inputTensor.shape[1] > 0 &&
                    inputTensor.shape[2] == MicroFrontend.FEATURE_SIZE,
            ) {
                "unexpected model input shape ${inputTensor.shape.contentToString()}"
            }
            stride = inputTensor.shape[1]
            samplesPerInference = stride * AudioFramer.SAMPLES_PER_CHUNK
            inputBuffer = ByteBuffer.allocateDirect(
                inputTensor.shape[0] * inputTensor.shape[1] * inputTensor.shape[2],
            ).order(ByteOrder.nativeOrder())
            inputScale = interpreter.inputScale()
            inputZeroPoint = interpreter.inputZeroPoint()
            require(inputScale > 0f) {
                "model input scale must be positive, was $inputScale"
            }

            val outputShape = interpreter.outputShape()
            require(interpreter.outputType() == WakeWordTensorType.UINT8) {
                "model output must be uint8, was ${interpreter.outputType()}"
            }
            require(outputShape.size == 2 && outputShape[0] == 1 && outputShape[1] == 1) {
                "unexpected model output shape ${outputShape.contentToString()}"
            }
            outputScale = interpreter.outputScale()
            outputZeroPoint = interpreter.outputZeroPoint()

            // Surfaced so the service can log what the model actually expects.
            tensorDescription = "input ${inputTensor.shape.contentToString()} " +
                "${inputTensor.type} scale=$inputScale zeroPoint=$inputZeroPoint; " +
                "output ${outputShape.contentToString()} ${interpreter.outputType()} " +
                "scale=$outputScale zeroPoint=$outputZeroPoint"
        } catch (t: Throwable) {
            runCatching { interpreter.close() }
            throw t
        }
    }

    /** Returns a detection average when the wake word fires, otherwise null. */
    fun accept(features: FloatArray, samples: Int = samplesPerInference): Float? {
        if (!enabled) return null
        require(features.size == MicroFrontend.FEATURE_SIZE) {
            "expected ${MicroFrontend.FEATURE_SIZE} features, got ${features.size}"
        }
        for (value in features) {
            val quantized = (value / inputScale + inputZeroPoint).roundToInt()
                .coerceIn(-128, 127)
            inputBuffer.put(quantized.toByte())
        }
        if (inputBuffer.position() < inputBuffer.capacity()) return null

        inputBuffer.rewind()
        try {
            interpreter.run(inputBuffer, output)
        } catch (e: RuntimeException) {
            enabled = false
            throw e
        }
        inputBuffer.clear()
        inferenceCount += 1
        val probability =
            ((output[0][0].toInt() and 0xFF) - outputZeroPoint) * outputScale
        lastProbability = probability
        return decision.accept(probability, samples)
    }

    fun reset() {
        inputBuffer.clear()
        // A failed model stays latched off. Rebuilding the interpreter does
        // not fix a permanent failure, and turning the model back on would
        // throw again on the next stride and kill the audio loop. Recovery
        // is a new engine, posted onto the same thread.
        if (enabled) {
            // Streaming state lives in resource variables that
            // resetVariableTensors() does not clear, so rebuild the interpreter.
            interpreter.reset()
        }
        // Drop the previous clip's probability. Callers sample lastProbability
        // between inferences, and a stale saturated score looks like the next
        // clip scored the same.
        lastProbability = 0f
        decision.reset()
    }

    override fun close() = interpreter.close()

    private class TensorShape(val type: WakeWordTensorType, val shape: IntArray)
}
