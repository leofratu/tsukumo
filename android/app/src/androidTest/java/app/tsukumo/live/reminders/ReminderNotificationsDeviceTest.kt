package app.tsukumo.live.reminders

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import app.tsukumo.live.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Detalles de notificaciones e intents de recordatorios que dependen de
 * Android: notificación mínima y discreta, etiquetas de los tres tipos y
 * lectura de claves desde datos o extras. Usa el paquete `.cobertura` y
 * limpia el canal al terminar.
 */
class ReminderNotificationsDeviceTest {
    private val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val manager =
        ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    @After
    fun tearDown() {
        runCatching { manager.deleteNotificationChannel(ReminderNotifications.CHANNEL_ID) }
    }

    private fun alert(tipo: ReminderType, texto: String): ActiveAlert = ActiveAlert(
        key = ReminderKey("prueba-notif:${System.nanoTime()}", 7),
        tipo = tipo,
        texto = texto,
        quiet = false,
        startedAtMillis = 1_700_000_000_000L,
    )

    @Test
    fun `every reminder type has its own label and an alert built with the default channel`() {
        assertEquals(
            ctx.getString(R.string.reminder_type_recordatorio),
            ReminderNotifications.typeLabel(ctx, ReminderType.RECORDATORIO),
        )
        assertEquals(
            ctx.getString(R.string.reminder_type_alarma),
            ReminderNotifications.typeLabel(ctx, ReminderType.ALARMA),
        )
        assertEquals(
            ctx.getString(R.string.reminder_type_temporizador),
            ReminderNotifications.typeLabel(ctx, ReminderType.TEMPORIZADOR),
        )

        ReminderNotifications.ensureChannel(ctx)
        val recordatorio = alert(ReminderType.RECORDATORIO, "texto propio de recordatorio")
        val notification = ReminderNotifications.buildAlert(ctx, recordatorio)
        assertEquals(Notification.CATEGORY_ALARM, notification.category)
        assertEquals(ReminderNotifications.typeLabel(ctx, ReminderType.RECORDATORIO), notification.extras.getString(Notification.EXTRA_TITLE))
        assertTrue(notification.extras.getString(Notification.EXTRA_TEXT)!!.contains(recordatorio.texto))
        assertEquals(2, notification.actions.size)
        assertNotNull(notification.fullScreenIntent)
        val channel = manager.getNotificationChannel(ReminderNotifications.CHANNEL_ID)
        assertNotNull(channel)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel!!.importance)
        assertEquals(null, channel.sound)
    }

    @Test
    fun `minimal and discreet notifications are silent ongoing service notices`() {
        val minimal = ReminderNotifications.buildMinimal(ctx)
        assertEquals(Notification.CATEGORY_SERVICE, minimal.category)
        assertTrue(minimal.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertTrue(minimal.flags and Notification.FLAG_AUTO_CANCEL == 0)
        assertEquals(
            ctx.getString(R.string.reminder_channel_name),
            minimal.extras.getString(Notification.EXTRA_TITLE),
        )

        val discreet = ReminderNotifications.buildDiscreet(ctx)
        assertEquals(Notification.CATEGORY_SERVICE, discreet.category)
        assertTrue(discreet.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertTrue(discreet.flags and Notification.FLAG_AUTO_CANCEL == 0)
        assertEquals(
            ctx.getString(R.string.reminder_channel_name),
            discreet.extras.getString(Notification.EXTRA_TITLE),
        )
        val channel = manager.getNotificationChannel(ReminderNotifications.CHANNEL_ID)
        assertNotNull(channel)
        assertEquals(null, channel!!.sound)
    }

    @Test
    fun `key and alert parsing accept data uri or extras and reject missing pieces`() {
        assertNull(ReminderNotifications.keyFromIntent(null))
        assertNull(ReminderNotifications.keyFromIntent(Intent()))
        assertNull(
            ReminderNotifications.keyFromIntent(
                Intent().putExtra(ReminderNotifications.EXTRA_OCURRENCIA, "solo-ocurrencia"),
            ),
        )
        assertNull(
            ReminderNotifications.keyFromIntent(
                Intent()
                    .putExtra(ReminderNotifications.EXTRA_OCURRENCIA, "")
                    .putExtra(ReminderNotifications.EXTRA_VENCIMIENTO, 5L),
            ),
        )
        assertNull(
            ReminderNotifications.keyFromIntent(
                Intent().setData(Uri.parse("assistant://recordatorio")),
            ),
        )

        val key = ReminderKey("prueba-dato:${System.nanoTime()}", 12)
        val dataOnly = Intent().setData(
            Uri.parse("assistant://recordatorio/" + Uri.encode(key.storageKey)),
        )
        assertEquals(key, ReminderNotifications.keyFromIntent(dataOnly))
        assertNull(
            ReminderNotifications.keyFromIntent(
                Intent().setData(Uri.parse("assistant://recordatorio/sin-vencimiento")),
            ),
        )

        assertNull(ReminderNotifications.alertFromIntent(null))
        assertNull(
            ReminderNotifications.alertFromIntent(
                Intent().putExtra(ReminderNotifications.EXTRA_TIPO, ReminderType.ALARMA.name),
            ),
        )
        val full = alert(ReminderType.ALARMA, "texto con extras")
        val filled = ReminderNotifications.fillAlertIntent(Intent(), full)
        assertEquals(full, ReminderNotifications.alertFromIntent(filled))

        val noType = Intent(filled).apply { removeExtra(ReminderNotifications.EXTRA_TIPO) }
        assertNull(ReminderNotifications.alertFromIntent(noType))
        val badType = Intent(filled).apply {
            putExtra(ReminderNotifications.EXTRA_TIPO, "NO_EXISTE")
        }
        assertNull(ReminderNotifications.alertFromIntent(badType))

        val bare = Intent(filled).apply {
            removeExtra(ReminderNotifications.EXTRA_TEXTO)
            removeExtra(ReminderNotifications.EXTRA_QUIET)
            removeExtra(ReminderNotifications.EXTRA_STARTED_AT)
        }
        val parsed = ReminderNotifications.alertFromIntent(bare)
        assertNotNull(parsed)
        assertEquals(
            ActiveAlert(
                key = full.key,
                tipo = ReminderType.ALARMA,
                texto = "",
                quiet = false,
                startedAtMillis = 0L,
            ),
            parsed,
        )
        assertFalse(parsed!!.quiet)
    }
}
