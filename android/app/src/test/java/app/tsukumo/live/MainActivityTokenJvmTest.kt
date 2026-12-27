package app.tsukumo.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class MainActivityTokenJvmTest {
    private val token = "ab".repeat(32)

    private fun MainActivityJvmHarness.tokenField() =
        editText(string(R.string.enroll_token_hint))

    @Test
    fun `pause clears the typed token`() {
        MainActivityJvmHarness().use { h ->
            h.launch()
            h.tokenField().setText(token)
            assertEquals(token, h.editState(h.tokenField()).editValue)

            h.pause()

            assertEquals("", h.editState(h.tokenField()).editValue)
        }
    }

    @Test
    fun `sending the token clears it when the answer arrives`() {
        MainActivityJvmHarness().use { h ->
            val uiQueue = LinkedBlockingQueue<Runnable>()
            Mockito.doAnswer { invocation ->
                uiQueue.put(invocation.getArgument(0))
                Unit
            }.`when`(h.activity).runOnUiThread(any())
            h.launch()
            // Resume already posts the Core phase; only the enroll answer matters here.
            uiQueue.clear()
            h.tokenField().setText(token)

            // An empty URL is rejected before any network or key use.
            h.clickButton(h.string(R.string.enroll_button))
            val answer = uiQueue.poll(5, TimeUnit.SECONDS)
            assertNotNull("el envío no respondió", answer)
            // Primero llega el aviso de fin de CoreLink y después el resultado.
            answer!!.run()
            uiQueue.poll(5, TimeUnit.SECONDS)!!.run()

            assertEquals("", h.editState(h.tokenField()).editValue)
            assertEquals(h.string(R.string.enroll_bad_url), h.textView(h.string(R.string.enroll_bad_url)).text)
        }
    }
}
