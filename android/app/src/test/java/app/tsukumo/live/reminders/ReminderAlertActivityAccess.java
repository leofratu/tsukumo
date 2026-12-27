package app.tsukumo.live.reminders;

import android.content.Intent;

/** `onNewIntent` es protegido: desde Java, el mismo paquete puede llamarlo. */
final class ReminderAlertActivityAccess {
    static void newIntent(ReminderAlertActivity activity, Intent intent) {
        activity.onNewIntent(intent);
    }
}
