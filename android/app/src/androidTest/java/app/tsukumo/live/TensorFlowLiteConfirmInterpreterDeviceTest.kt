package app.tsukumo.live

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class TensorFlowLiteConfirmInterpreterDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun openPackagedModel(): TensorFlowLiteConfirmInterpreter {
        // The packaged wake model declares the asset built with this variant.
        // Its int8 tensors cannot run through the float-tensor confirm buffers,
        // so invoke/output are exercised on the JVM with a mocked interpreter instead.
        val bytes = context.assets.open("wakewords/${BuildConfig.WAKE_MODEL}.tflite")
            .use { it.readBytes() }
        val buffer = ByteBuffer.allocateDirect(bytes.size)
            .order(ByteOrder.nativeOrder())
            .put(bytes)
            .apply { flip() }
        return TensorFlowLiteConfirmInterpreter(buffer)
    }

    @Test
    fun `packaged model resizes allocates sets input and exposes the float output size`() {
        val interpreter = openPackagedModel()
        try {
            interpreter.resizeInput(intArrayOf(1, 3, 40))
            interpreter.allocateTensors()
            interpreter.setInput(FloatArray(1 * 3 * 40))
            val output = interpreter.output()
            assertEquals(1, output.size)
            assertTrue(output.all { it.isFinite() })
        } finally {
            interpreter.close()
        }
    }

    @Test
    fun `packaged model rejects the wrong input size and use after close`() {
        val interpreter = openPackagedModel()
        interpreter.resizeInput(intArrayOf(1, 3, 40))
        interpreter.allocateTensors()
        assertThrows(IllegalArgumentException::class.java) {
            interpreter.setInput(FloatArray(1 * 3 * 40 - 1))
        }
        interpreter.setInput(FloatArray(1 * 3 * 40))
        interpreter.output()
        interpreter.close()
        interpreter.close()
        assertThrows(IllegalStateException::class.java) {
            interpreter.resizeInput(intArrayOf(1, 3, 40))
        }
        assertThrows(IllegalStateException::class.java) { interpreter.allocateTensors() }
        assertThrows(IllegalStateException::class.java) {
            interpreter.setInput(FloatArray(1 * 3 * 40))
        }
        assertThrows(IllegalStateException::class.java) { interpreter.invoke() }
        assertThrows(IllegalStateException::class.java) { interpreter.output() }
    }
}
