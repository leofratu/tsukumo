package app.tsukumo.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer

class TensorFlowLiteInterpreterPublicCtorTest {
    @Test
    fun `the public constructor builds the default native interpreter adapter`() {
        val construction = mockConstruction(Interpreter::class.java)
        try {
            val model = ByteBuffer.allocateDirect(16)
            val adapter = TensorFlowLiteInterpreter(model)
            val native = construction.constructed().single()
            adapter.close()
            Mockito.verify(native).close()
            assertEquals(1, construction.constructed().size)
        } finally {
            construction.close()
        }
    }
}
