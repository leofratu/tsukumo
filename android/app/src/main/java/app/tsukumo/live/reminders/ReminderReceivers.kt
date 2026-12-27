package app.tsukumo.live.reminders

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper

class ReminderAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        ReminderReceiverLogic.onAlarmAction(
            intent?.action,
            ReminderNotifications.keyFromIntent(intent),
        ) { key -> ReminderAlertService.startAlarm(context, key) }
    }
}

class ReminderTimeChangeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        ReminderReceiverLogic.onTimeChanged(intent?.action) {
            ReminderRuntime.onTimeChanged(context)
        }
    }
}

class ReminderActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val app = context.applicationContext ?: context
        ReminderReceiverLogic.onAction(
            intent?.action,
            ReminderNotifications.keyFromIntent(intent),
        ) { key, type ->
            val pending = goAsync()
            ReminderBroadcastHold.run(
                finish = { pending?.finish() },
                postDelayed = { ms, block -> Handler(Looper.getMainLooper()).postDelayed(block, ms) },
            ) { done -> ReminderRuntime.get(app).userAction(key, type, onDone = done) }
        }
    }
}
