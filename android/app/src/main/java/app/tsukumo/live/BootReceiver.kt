package app.tsukumo.live

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.escucha.ListeningStatus
import app.tsukumo.live.reminders.ReminderRuntime

/**
 * Fallback for the reboot, power cut or app update, without opening the app.
 * Declared `directBootAware` so it also runs on
 * [Intent.ACTION_LOCKED_BOOT_COMPLETED] and reads the request from
 * device-protected storage.
 *
 * The documented route to start a `microphone` foreground service from the
 * background is the app that provides the active VoiceInteractionService.
 * [AssistantVoiceInteractionService.onReady] is therefore the primary path; this
 * receiver only attempts the start as a fallback and, when the system refuses
 * it, leaves a dismissible notice instead of retrying in a loop. Holding the
 * assistant role is not enough to hide that notice: `onReady` may not run
 * again after the first locked boot, so the tablet could be left silent with
 * no notice. The notice is skipped only when the service is already listening
 * or waiting to reopen the microphone.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val trigger = BootListen.triggerFor(intent?.action) ?: return
        val app = context.applicationContext ?: context
        // Las alarmas exactas no sobreviven un reinicio por sí solas: se
        // vuelven a programar desde el estado guardado en almacenamiento
        // protegido, aunque la escucha no se haya pedido. La lectura y el
        // rearme corren en un hilo trabajador; goAsync espera a que terminen.
        val pending = goAsync()
        var finished = false
        val finish = {
            if (!finished) {
                finished = true
                pending?.finish()
            }
        }
        ReminderRuntime.rearmOnBoot(app) { finish() }
        if (testSkipListening) return
        val decision = BootListen.decide(
            trigger = trigger,
            requested = Settings.listeningRequested(app),
            micGranted = app.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED,
            alreadyRunning = ListeningStatus.isRunning,
        )
        if (!decision.start) {
            Log.i(WakeWordService.TAG, "boot ${trigger.name}: left alone, skip=${decision.skip}")
            return
        }
        Log.i(WakeWordService.TAG, "boot ${trigger.name}: starting the wake word")
        val outcome = WakeWordService.start(app)
        if (!BootListen.stoppedNoticeWorthShowing(
                outcome = outcome,
                running = ListeningStatus.isRunning,
                restartPending = ListeningStatus.restartPending,
            )
        ) {
            Log.i(
                WakeWordService.TAG,
                "boot ${trigger.name}: no stopped notice (outcome=$outcome, " +
                    "running=${ListeningStatus.isRunning}, " +
                    "restartPending=${ListeningStatus.restartPending})",
            )
            return
        }
        runCatching { ListeningNotifications.stopped(app) }
            .onFailure { error -> Log.e(WakeWordService.TAG, "could not show the notice", error) }
    }

    companion object {
        @Volatile
        var testSkipListening: Boolean = false
    }
}
