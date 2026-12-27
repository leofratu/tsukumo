package app.tsukumo.live

import android.content.Intent
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoMoreInteractions
import org.mockito.Mockito.`when`
import org.mockito.Mockito.doThrow

class AssistantRecognitionServiceTest {
    private val service = AssistantRecognitionService()

    @Test
    fun `start and stop refuse the request with a client error`() {
        val callback = mock(RecognitionService.Callback::class.java)
        service.onStartListening(Intent(), callback)
        service.onStopListening(callback)
        verify(callback, org.mockito.Mockito.times(2))
            .error(SpeechRecognizer.ERROR_CLIENT)
    }

    @Test
    fun `cancel does not answer the callback`() {
        val callback = mock(RecognitionService.Callback::class.java)
        service.onCancel(callback)
        verifyNoMoreInteractions(callback)
    }

    @Test
    fun `a callback error failure is contained`() {
        val callback = mock(RecognitionService.Callback::class.java)
        doThrow(IllegalStateException("listener gone"))
            .`when`(callback)
            .error(SpeechRecognizer.ERROR_CLIENT)
        service.onStartListening(Intent(), callback)
        service.onStopListening(callback)
        verify(callback, org.mockito.Mockito.times(2))
            .error(SpeechRecognizer.ERROR_CLIENT)
    }
}
