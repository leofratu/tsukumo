package app.tsukumo.live

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log

/**
 * Tap on the "dejó de escuchar" notice. The notice must not point straight to
 * `PendingIntent.getForegroundService`: the permission or the background
 * policy may have changed since the notice was posted, and the service would
 * enter with the foreground promise before it could notice. This receiver
 * checks `RECORD_AUDIO` at tap time, then starts the service through
 * [WakeWordService.start] (which checks again and settles nothing when the
 * permission is missing) or, without the permission, posts the
 * permission-needed notice whose `getActivity` pending intent opens the app,
 * the only place that can grant it. It never calls `startActivity` itself:
 * with `targetSdk` 36 Android blocks notification trampolines.
 */
class StoppedNoticeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != WakeWordService.ACTION_NOTICE_TAP) return
        val app = context.applicationContext ?: context
        val micGranted = app.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (micGranted) {
            WakeWordService.start(app)
            return
        }
        // A broadcast cannot open an activity on Android 12+: the system blocks
        // notification trampolines. Posting this notice is the one action that
        // leads to MainActivity, through a direct getActivity pending intent.
        Log.i(WakeWordService.TAG, "notice tap without microphone permission; posting the permission notice")
        ListeningNotifications.permissionNeeded(app)
    }
}
