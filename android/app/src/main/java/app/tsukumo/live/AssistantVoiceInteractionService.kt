package app.tsukumo.live

import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.util.Log
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.escucha.ListeningStatus

/**
 * Active digital-assistant service. The system binds it while Tsukumo is the
 * default assistant, including after reboot once the user unlocks. From that
 * callback the wake-word foreground service may start in the background:
 * that is the while-in-use exemption for an app which provides this service.
 * No network.
 */
class AssistantVoiceInteractionService : VoiceInteractionService() {
    internal var sessionAction: (Bundle, Int) -> Unit = { args, flags -> showSession(args, flags) }

    internal fun attachContextForTest(context: Context) {
        attachBaseContext(context)
    }

    override fun onReady() {
        super.onReady()
        val micGranted = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val requested = Settings.listeningRequested(this)
        val alreadyRunning = ListeningStatus.isRunning
        if (AssistantListen.shouldStart(requested, micGranted, alreadyRunning)) {
            Log.i(WakeWordService.TAG, "assistant ready; starting wake word")
            val outcome = WakeWordService.start(this)
            if (BootListen.afterStartAttempt(outcome) == StartAttempt.SHOW_STOPPED_NOTICE) {
                runCatching { ListeningNotifications.stopped(this) }
                    .onFailure { error ->
                        Log.e(WakeWordService.TAG, "could not show the stopped notice", error)
                    }
            }
        } else {
            Log.i(
                WakeWordService.TAG,
                "assistant ready; wake word left alone " +
                    "requested=$requested mic=$micGranted running=$alreadyRunning",
            )
        }
    }

    override fun onLaunchVoiceAssistFromKeyguard() {
        super.onLaunchVoiceAssistFromKeyguard()
        Log.i(WakeWordService.TAG, "assistant launch from keyguard")
        // The system does not show the session by itself on the keyguard.
        // Flags 0: no screenshot of whatever is on screen.
        runCatching {
            sessionAction(Bundle(), 0)
        }.onFailure { error ->
            Log.e(WakeWordService.TAG, "could not show the keyguard session", error)
        }
    }
}
