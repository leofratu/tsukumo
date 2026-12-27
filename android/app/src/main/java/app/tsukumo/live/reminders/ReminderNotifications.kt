package app.tsukumo.live.reminders

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import app.tsukumo.live.R

/**
 * Notificación de aviso con texto y acciones «Listo» y «Posponer 10 min».
 * El canal no tiene sonido ni vibración: el sonido sale por el flujo de alarma
 * del reproductor, no por el canal de notificaciones. Cada aviso tiene su
 * propio id, para que uno nuevo nunca reemplace los botones del anterior.
 */
object ReminderNotifications {
    const val CHANNEL_ID = "reminders"
    const val ACTION_SHOW = "app.tsukumo.live.REMINDER_SHOW"
    const val ACTION_HIDE = "app.tsukumo.live.REMINDER_HIDE"
    const val ACTION_ALARM = "app.tsukumo.live.REMINDER_ALARM"
    const val ACTION_VISTO = "app.tsukumo.live.REMINDER_VISTO"
    const val ACTION_POSPONER = "app.tsukumo.live.REMINDER_POSPONER"
    const val EXTRA_OCURRENCIA = "ocurrencia"
    const val EXTRA_VENCIMIENTO = "vencimiento"
    const val EXTRA_TIPO = "tipo"
    const val EXTRA_TEXTO = "texto"
    const val EXTRA_QUIET = "quiet"
    const val EXTRA_STARTED_AT = "started_at"

    fun notificationId(key: ReminderKey): Int =
        5_000 + (key.storageKey.hashCode() and 0x7fffffff) % 1_000_000

    fun ensureChannel(context: Context, channelId: String = CHANNEL_ID) {
        // Un fallo al crear el canal no debe impedir construir la notificación
        // ni abandonar el servicio sin llamar a startForeground.
        runCatching {
            val manager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(
                NotificationChannel(
                    channelId,
                    context.getString(R.string.reminder_channel_name),
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    setSound(null, null)
                    enableVibration(false)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                },
            )
        }
    }

    fun typeLabel(context: Context, tipo: ReminderType): String = when (tipo) {
        ReminderType.RECORDATORIO -> context.getString(R.string.reminder_type_recordatorio)
        ReminderType.ALARMA -> context.getString(R.string.reminder_type_alarma)
        ReminderType.TEMPORIZADOR -> context.getString(R.string.reminder_type_temporizador)
    }

    fun buildAlert(context: Context, alert: ActiveAlert, channelId: String = CHANNEL_ID): Notification {
        ensureChannel(context, channelId)
        val open = PendingIntent.getActivity(
            context,
            REQUEST_OPEN,
            fillAlertIntent(
                Intent(context, ReminderAlertActivity::class.java)
                    .setAction(ACTION_SHOW)
                    .setData(Uri.parse("assistant://recordatorio/${Uri.encode(alert.key.storageKey)}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                alert,
            ),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val done = actionPending(context, alert.key, ACTION_VISTO, REQUEST_VISTO)
        val postpone = actionPending(context, alert.key, ACTION_POSPONER, REQUEST_POSPONER)
        return Notification.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_stat_lantern)
            .setContentTitle(typeLabel(context, alert.tipo))
            .setContentText(alert.texto)
            .setStyle(Notification.BigTextStyle().bigText(alert.texto))
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(open)
            .setFullScreenIntent(open, true)
            .addAction(
                Notification.Action.Builder(
                    null,
                    context.getString(R.string.reminder_done),
                    done,
                ).build(),
            )
            .addAction(
                Notification.Action.Builder(
                    null,
                    context.getString(R.string.reminder_postpone),
                    postpone,
                ).build(),
            )
            .build()
    }

    /** Notificación mínima para que startForeground llegue al sistema aunque falle el resto. */
    fun buildMinimal(context: Context, channelId: String = CHANNEL_ID): Notification {
        val builder = Notification.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_stat_lantern)
            .setOngoing(true)
            .setAutoCancel(false)
            .setCategory(Notification.CATEGORY_SERVICE)
        runCatching { builder.setContentTitle(context.getString(R.string.reminder_channel_name)) }
        runCatching {
            val open = PendingIntent.getActivity(
                context,
                REQUEST_MINIMAL,
                Intent(context, ReminderAlertActivity::class.java)
                    .setAction(ACTION_SHOW)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.setContentIntent(open)
        }
        return builder.build()
    }

    fun buildDiscreet(context: Context, channelId: String = CHANNEL_ID): Notification {
        ensureChannel(context, channelId)
        return Notification.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_stat_lantern)
            .setContentTitle(context.getString(R.string.reminder_channel_name))
            .setOngoing(true)
            .setAutoCancel(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    fun postAlert(context: Context, alert: ActiveAlert, channelId: String = CHANNEL_ID) {
        ensureChannel(context, channelId)
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(notificationId(alert.key), buildAlert(context, alert, channelId))
    }

    fun cancelAlert(context: Context, key: ReminderKey) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancel(notificationId(key))
    }

    fun keyFromIntent(intent: Intent?): ReminderKey? {
        if (intent == null) return null
        val ocurrencia = intent.getStringExtra(EXTRA_OCURRENCIA)
        val vencimiento = intent.getLongExtra(EXTRA_VENCIMIENTO, -1L)
        if (!ocurrencia.isNullOrEmpty() && vencimiento > 0L) {
            return ReminderKey(ocurrencia, vencimiento)
        }
        val raw = intent.data?.lastPathSegment ?: return null
        return ReminderKey.parse(Uri.decode(raw))
    }

    fun alertFromIntent(intent: Intent?): ActiveAlert? {
        if (intent == null) return null
        val key = keyFromIntent(intent) ?: return null
        val tipo = intent.getStringExtra(EXTRA_TIPO)
            ?.let { runCatching { ReminderType.valueOf(it) }.getOrNull() }
            ?: return null
        val texto = intent.getStringExtra(EXTRA_TEXTO) ?: ""
        val quiet = intent.getBooleanExtra(EXTRA_QUIET, false)
        val started = intent.getLongExtra(EXTRA_STARTED_AT, 0L)
        return ActiveAlert(key, tipo, texto, quiet, started)
    }

    fun fillAlertIntent(intent: Intent, alert: ActiveAlert): Intent = intent.apply {
        putExtra(EXTRA_OCURRENCIA, alert.key.ocurrencia)
        putExtra(EXTRA_VENCIMIENTO, alert.key.vencimiento)
        putExtra(EXTRA_TIPO, alert.tipo.name)
        putExtra(EXTRA_TEXTO, alert.texto)
        putExtra(EXTRA_QUIET, alert.quiet)
        putExtra(EXTRA_STARTED_AT, alert.startedAtMillis)
    }

    private fun actionPending(
        context: Context,
        key: ReminderKey,
        action: String,
        requestCode: Int,
    ): PendingIntent {
        val data = Uri.parse("assistant://recordatorio-accion/$action/${Uri.encode(key.storageKey)}")
        val intent = Intent(context, ReminderActionReceiver::class.java)
            .setAction(action)
            .setData(data)
            .putExtra(EXTRA_OCURRENCIA, key.ocurrencia)
            .putExtra(EXTRA_VENCIMIENTO, key.vencimiento)
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private const val REQUEST_OPEN = 4110
    private const val REQUEST_VISTO = 4111
    private const val REQUEST_POSPONER = 4112
    private const val REQUEST_MINIMAL = 4113
}
