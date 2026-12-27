package app.tsukumo.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer

class TensorFlowLiteInterpreterTest {
    @Test
    fun `data types map to wake word tensor types`() {
        assertEquals(WakeWordTensorType.INT8, DataType.INT8.toType())
        assertEquals(WakeWordTensorType.UINT8, DataType.UINT8.toType())
        assertEquals(WakeWordTensorType.OTHER, DataType.FLOAT32.toType())
        assertEquals(WakeWordTensorType.OTHER, DataType.INT32.toType())
    }

    @Test
    fun `close is idempotent and run and reset reject a closed adapter`() {
        val native = mock(Interpreter::class.java)
        val adapter = TensorFlowLiteInterpreter(ByteBuffer.allocateDirect(4)) { native }
        adapter.close()
        adapter.close()
        verify(native, times(1)).close()
        assertThrows(IllegalStateException::class.java) {
            adapter.run(ByteBuffer.allocateDirect(1), arrayOf(ByteArray(1)))
        }
        assertThrows(IllegalStateException::class.java) { adapter.reset() }
    }

    @Test
    fun `a failed reset closes the replacement and keeps the current interpreter`() {
        val first = mock(Interpreter::class.java)
        val second = mock(Interpreter::class.java)
        `when`(second.allocateTensors()).thenThrow(IllegalStateException("alloc failed"))
        val calls = ArrayDeque(listOf(first, second))
        val adapter = TensorFlowLiteInterpreter(ByteBuffer.allocateDirect(4)) { calls.removeFirst() }
        assertThrows(IllegalStateException::class.java) { adapter.reset() }
        verify(second, times(1)).allocateTensors()
        verify(second, times(1)).close()
        verify(first, never()).close()
        adapter.close()
        verify(first, times(1)).close()
    }

    @Test
    fun `a successful reset swaps the interpreter and closes the old one`() {
        val first = mock(Interpreter::class.java)
        val second = mock(Interpreter::class.java)
        val calls = ArrayDeque(listOf(first, second))
        val adapter = TensorFlowLiteInterpreter(ByteBuffer.allocateDirect(4)) { calls.removeFirst() }
        adapter.reset()
        verify(second, times(1)).allocateTensors()
        verify(first, times(1)).close()
        adapter.close()
        verify(second, times(1)).close()
    }
}
