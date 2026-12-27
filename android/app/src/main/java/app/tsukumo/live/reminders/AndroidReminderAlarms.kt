package app.tsukumo.live.reminders

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log

/**
 * Alarma exacta que despierta con la pantalla apagada y en Doze
 * (`setExactAndAllowWhileIdle`). Se declara `USE_EXACT_ALARM` para que el
 * sistema la conceda por ser una app de alarmas; si aun así no se permite,
 * se programa inexacta en vez de perder el aviso.
 */
class AndroidReminderAlarms(private val context: Context) : ReminderAlarms {
    private val appContext = context.applicationContext ?: context
    private val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    override fun schedule(key: ReminderKey, triggerAtMillis: Long) {
        val pending = PendingIntent.getBroadcast(
            appContext,
            REQUEST_CODE,
            baseIntent(key),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            alarmManager.canScheduleExactAlarms()
        } else {
            true
        }
        try {
            if (canExact) {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAtMillis,
                    pending,
                )
            } else {
                Log.w(TAG, "alarma exacta no permitida; programando inexacta para ${key.storageKey}")
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAtMillis,
                    pending,
                )
            }
        } catch (e: RuntimeException) {
            Log.e(TAG, "no se pudo programar el recordatorio ${key.storageKey}", e)
        }
    }

    override fun cancel(key: ReminderKey) {
        val pending = PendingIntent.getBroadcast(
            appContext,
            REQUEST_CODE,
            baseIntent(key),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE,
        ) ?: return
        runCatching { alarmManager.cancel(pending) }
        runCatching { pending.cancel() }
    }

    fun hasScheduled(key: ReminderKey): Boolean =
        PendingIntent.getBroadcast(
            appContext,
            REQUEST_CODE,
            baseIntent(key),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE,
        ) != null

    private fun baseIntent(key: ReminderKey): Intent = Intent(appContext, ReminderAlarmReceiver::class.java)
        .setAction(ReminderNotifications.ACTION_ALARM)
        .setData(Uri.parse("assistant://recordatorio/${Uri.encode(key.storageKey)}"))
        .putExtra(ReminderNotifications.EXTRA_OCURRENCIA, key.ocurrencia)
        .putExtra(ReminderNotifications.EXTRA_VENCIMIENTO, key.vencimiento)

    private companion object {
        const val TAG = "Reminders"
        const val REQUEST_CODE = 4100
    }
}
