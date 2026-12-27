package app.tsukumo.live

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.Tensor
import java.nio.ByteBuffer

class TensorFlowLiteInterpreterDelegateTest {
    private fun tensor(
        shape: IntArray,
        type: DataType,
        scale: Float,
        zeroPoint: Int,
    ): Tensor {
        val tensor = mock(Tensor::class.java)
        `when`(tensor.shape()).thenReturn(shape)
        `when`(tensor.dataType()).thenReturn(type)
        `when`(tensor.quantizationParams()).thenReturn(Tensor.QuantizationParams(scale, zeroPoint))
        return tensor
    }

    @Test
    fun `tensor metadata delegates to the input and output tensors`() {
        val input = tensor(intArrayOf(1, 6, 40), DataType.INT8, 0.1f, -128)
        val output = tensor(intArrayOf(1, 1), DataType.UINT8, 0.5f, 0)
        val native = mock(Interpreter::class.java)
        `when`(native.getInputTensor(0)).thenReturn(input)
        `when`(native.getOutputTensor(0)).thenReturn(output)
        val adapter = TensorFlowLiteInterpreter(ByteBuffer.allocateDirect(8)) { native }

        assertArrayEquals(intArrayOf(1, 6, 40), adapter.inputShape())
        assertEquals(WakeWordTensorType.INT8, adapter.inputType())
        assertEquals(0.1f, adapter.inputScale(), 0.0001f)
        assertEquals(-128, adapter.inputZeroPoint())
        assertArrayEquals(intArrayOf(1, 1), adapter.outputShape())
        assertEquals(WakeWordTensorType.UINT8, adapter.outputType())
        assertEquals(0.5f, adapter.outputScale(), 0.0001f)
        assertEquals(0, adapter.outputZeroPoint())

        adapter.allocateTensors()
        verify(native).allocateTensors()
    }

    @Test
    fun `run forwards the buffers to the current interpreter`() {
        val native = mock(Interpreter::class.java)
        val adapter = TensorFlowLiteInterpreter(ByteBuffer.allocateDirect(8)) { native }
        val input = ByteBuffer.allocateDirect(4)
        val output = arrayOf(ByteArray(4))
        adapter.run(input, output)
        verify(native).run(input, output)
        adapter.close()
    }
}
