package app.tsukumo.live

import android.content.Intent
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.util.Log

/**
 * The voice-interaction metadata is rejected without a recognitionService
 * component. This stub exists so the platform can offer Tsukumo as an
 * assistant. It never records for the system recognizer and it never
 * uses the network: the wake word stays in WakeWordService.
 */
class AssistantRecognitionService : RecognitionService() {
    public override fun onStartListening(recognizerIntent: Intent, listener: Callback) {
        Log.i(WakeWordService.TAG, "system recognition requested; refusing without network")
        runCatching { listener.error(SpeechRecognizer.ERROR_CLIENT) }
    }

    public override fun onCancel(listener: Callback) = Unit

    public override fun onStopListening(listener: Callback) {
        runCatching { listener.error(SpeechRecognizer.ERROR_CLIENT) }
    }
}
