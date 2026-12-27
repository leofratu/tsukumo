package app.tsukumo.live

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.any
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.Tensor
import java.nio.ByteBuffer
import java.nio.ByteOrder

class TensorFlowLiteConfirmInterpreterTest {
    private fun tensor(shape: IntArray): Tensor {
        val tensor = mock(Tensor::class.java)
        `when`(tensor.shape()).thenReturn(shape)
        return tensor
    }

    private fun adapter(
        native: Interpreter,
        inputShape: IntArray = intArrayOf(1, 2, 3),
        outputShape: IntArray = intArrayOf(1, 4),
    ): TensorFlowLiteConfirmInterpreter {
        val inputTensor = tensor(inputShape)
        val outputTensor = tensor(outputShape)
        `when`(native.getInputTensor(0)).thenReturn(inputTensor)
        `when`(native.getOutputTensor(0)).thenReturn(outputTensor)
        return TensorFlowLiteConfirmInterpreter(ByteBuffer.allocateDirect(8)) { native }
    }

    @Test
    fun `resize allocate set input invoke and output delegate to the native interpreter`() {
        val native = mock(Interpreter::class.java)
        var seenInput = FloatArray(0)
        doAnswer { invocation ->
            val input = invocation.getArgument<ByteBuffer>(0)
            val floats = input.asFloatBuffer()
            seenInput = FloatArray(floats.remaining()).also { floats.get(it) }
            val output = invocation.getArgument<ByteBuffer>(1)
            output.asFloatBuffer().put(floatArrayOf(0.1f, 0.2f, 0.3f, 0.4f))
            null
        }.`when`(native).run(any(), any())
        val adapter = adapter(native)

        adapter.resizeInput(intArrayOf(1, 2, 3))
        verify(native).resizeInput(0, intArrayOf(1, 2, 3))
        adapter.allocateTensors()
        verify(native).allocateTensors()
        adapter.setInput(floatArrayOf(1f, 2f, 3f, 4f, 5f, 6f))
        adapter.invoke()
        assertArrayEquals(floatArrayOf(1f, 2f, 3f, 4f, 5f, 6f), seenInput, 0f)
        assertArrayEquals(floatArrayOf(0.1f, 0.2f, 0.3f, 0.4f), adapter.output(), 0f)
        adapter.close()
        verify(native).close()
    }

    @Test
    fun `set input rejects the wrong number of values before allocating`() {
        val native = mock(Interpreter::class.java)
        val adapter = adapter(native)
        assertThrows(IllegalArgumentException::class.java) {
            adapter.setInput(FloatArray(6))
        }
        adapter.allocateTensors()
        assertThrows(IllegalArgumentException::class.java) {
            adapter.setInput(FloatArray(5))
        }
        verify(native, never()).run(any(), any())
    }

    @Test
    fun `close is idempotent and every method rejects a closed adapter`() {
        val native = mock(Interpreter::class.java)
        val adapter = adapter(native)
        adapter.allocateTensors()
        adapter.close()
        adapter.close()
        verify(native, times(1)).close()
        assertThrows(IllegalStateException::class.java) {
            adapter.resizeInput(intArrayOf(1, 2, 3))
        }
        assertThrows(IllegalStateException::class.java) { adapter.allocateTensors() }
        assertThrows(IllegalStateException::class.java) { adapter.setInput(FloatArray(6)) }
        assertThrows(IllegalStateException::class.java) { adapter.invoke() }
        assertThrows(IllegalStateException::class.java) { adapter.output() }
    }

    @Test
    fun `the public constructor builds the default native interpreter adapter`() {
        val construction = mockConstruction(Interpreter::class.java)
        try {
            val model = ByteBuffer.allocateDirect(16)
            val adapter = TensorFlowLiteConfirmInterpreter(model)
            val native = construction.constructed().single()
            adapter.close()
            verify(native).close()
            assertEquals(1, construction.constructed().size)
        } finally {
            construction.close()
        }
    }

    @Test
    fun `the model bytes are copied into a direct buffer before creating the interpreter`() {
        val native = mock(Interpreter::class.java)
        val model = ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4)).order(ByteOrder.LITTLE_ENDIAN)
        var seen: ByteBuffer? = null
        val adapter = TensorFlowLiteConfirmInterpreter(model) { view ->
            seen = view
            native
        }
        assertTrue(seen!!.isDirect)
        assertTrue(seen!!.isReadOnly)
        assertEquals(4, seen!!.remaining())
        val copy = ByteArray(4)
        seen!!.duplicate().get(copy)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), copy)
        adapter.close()
        verify(native).close()
    }
}
