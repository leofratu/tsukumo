package app.tsukumo.live

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MicroFrontendCloseDeviceTest {
    @Test
    fun `closing releases the native frontend so process fails afterwards`() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val frontend = MicroFrontend()
        try {
            val out = frontend.process(java.nio.ByteBuffer.allocateDirect(AudioFramer.CHUNK_BYTES))
            assertNotNull(out)
            frontend.reset()
            frontend.close()
            val error = assertThrows(IllegalStateException::class.java) {
                frontend.process(java.nio.ByteBuffer.allocateDirect(AudioFramer.CHUNK_BYTES))
            }
            assertTrue(error.message.orEmpty().contains("closed"))
            frontend.reset()
            frontend.close()
        } finally {
            runCatching { frontend.close() }
        }
    }
}
