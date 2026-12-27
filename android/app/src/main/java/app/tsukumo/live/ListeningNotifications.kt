package app.tsukumo.live

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

/**
 * Tray ids shared by the listening service and the assistant resume path.
 * The stopped notice is dismissible; the listening one stays up.
 */
object WakeTray {
    const val CHANNEL_ID = "wake_word"
    const val LISTENING_ID = 42
    const val STOPPED_ID = 43
    const val STOPPED_ONGOING = false
    const val STOPPED_AUTO_CANCEL = true
}

/** Canal y avisos del servicio de escucha. No guarda estado. */
internal object ListeningNotifications {
    fun createChannel(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(
                WakeTray.CHANNEL_ID,
                context.getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
    }

    private fun openAppIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        0,
        Intent(context, MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** La notificación permanente del primer plano. La publica el servicio. */
    fun listening(context: Context, extraText: String?, coreWarning: String?): Notification {
        val stop = PendingIntent.getService(
            context,
            1,
            Intent(context, WakeWordService::class.java).setAction(WakeWordService.ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(context, WakeTray.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_lantern)
            .setContentTitle(context.getString(R.string.notification_title))
            .setContentText(
                listeningNotificationText(
                    coreWarning = coreWarning,
                    extraText = extraText,
                    defaultText = context.getString(R.string.notification_text),
                ),
            )
            .setContentIntent(openAppIntent(context))
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    null,
                    context.getString(R.string.notification_stop),
                    stop,
                ).build(),
            )
            .build()
    }

    /**
     * Tapping is a user interaction with a notification, an allowed
     * exemption to start the microphone service from the background, so
     * the notice brings listening back. It must not use
     * `PendingIntent.getForegroundService` directly: the permission may
     * have been revoked since the notice was posted, and Android would
     * start the service with the foreground promise before it could
     * notice. A not-exported receiver checks `RECORD_AUDIO` at tap time
     * and either starts the service or opens the app.
     */
    fun stopped(context: Context) {
        createChannel(context)
        val content = PendingIntent.getBroadcast(
            context,
            2,
            Intent(context, StoppedNoticeReceiver::class.java)
                .setAction(WakeWordService.ACTION_NOTICE_TAP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(context, WakeTray.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_lantern)
            .setContentTitle(context.getString(R.string.notification_title))
            .setContentText(context.getString(R.string.notification_stopped))
            .setContentIntent(content)
            .setAutoCancel(WakeTray.STOPPED_AUTO_CANCEL)
            .setOngoing(WakeTray.STOPPED_ONGOING)
            .build()
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(WakeTray.STOPPED_ID, notification)
    }

    /**
     * The permission is missing, so no service can start. Unlike the
     * resume notice, this one never tries the microphone again: it opens
     * the app, where the permission dialog can be answered.
     */
    fun permissionNeeded(context: Context) {
        createChannel(context)
        val notification = Notification.Builder(context, WakeTray.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_lantern)
            .setContentTitle(context.getString(R.string.notification_title))
            .setContentText(context.getString(R.string.notification_permission_missing))
            .setContentIntent(openAppIntent(context))
            .setAutoCancel(true)
            .setOngoing(false)
            .build()
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(WakeTray.STOPPED_ID, notification)
    }
}
