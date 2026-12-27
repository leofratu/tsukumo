package app.tsukumo.live.reminders

import android.util.Log

/** Lugar, clase y pila. Sin el mensaje de la excepción: podría repetir el texto del recordatorio. */
internal fun logReminderFailure(place: String, error: Throwable) {
    Log.e("Reminders", "$place: ${error.javaClass.name}\n${error.stackTrace.joinToString("\n")}")
}
