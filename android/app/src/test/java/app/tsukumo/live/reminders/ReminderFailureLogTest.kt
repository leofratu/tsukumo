package app.tsukumo.live.reminders

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.util.Log
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito

private fun logVerification(block: () -> Unit) = object : org.mockito.MockedStatic.Verification {
    override fun apply() = block()
}

/** Cada aviso o sonido que falla deja una línea con el lugar y la clase, sin datos del recordatorio. */
class ReminderFailureLogTest {
    private val logged = mutableListOf<String>()
    private val closeables = mutableListOf<AutoCloseable>()
    private val alert =
        ActiveAlert(ReminderKey("id-privado", 10), ReminderType.ALARMA, "texto privado", false, 0L)

    private fun captureLogs() {
        closeables += Mockito.mockStatic(Log::class.java) { call ->
            logged += call.arguments.joinToString(" ") { it.toString() }
            0
        }
    }

    @After
    fun tearDown() {
        ReminderAlertService.resetTestOverrides()
        closeables.reversed().forEach { it.close() }
    }

    private fun assertLogged(place: String, type: String?) {
        val line = logged.single { it.contains(place) }
        if (type != null) assertTrue(line, line.contains(type))
        assertFalse(line, line.contains("privado"))
    }

    private fun intents() {
        closeables += Mockito.mockConstruction(
            Intent::class.java,
            Mockito.withSettings().defaultAnswer(Mockito.RETURNS_SELF),
        )
    }

    private fun showIntent(key: ReminderKey): Intent {
        val intent = Mockito.mock(Intent::class.java)
        Mockito.`when`(intent.action).thenReturn(ReminderNotifications.ACTION_SHOW)
        Mockito.`when`(intent.getStringExtra(ReminderNotifications.EXTRA_OCURRENCIA)).thenReturn(key.ocurrencia)
        Mockito.`when`(intent.getLongExtra(ReminderNotifications.EXTRA_VENCIMIENTO, -1L)).thenReturn(key.vencimiento)
        Mockito.`when`(intent.getStringExtra(ReminderNotifications.EXTRA_TIPO)).thenReturn(ReminderType.ALARMA.name)
        Mockito.`when`(intent.getStringExtra(ReminderNotifications.EXTRA_TEXTO)).thenReturn("texto privado")
        return intent
    }

    /** Construcción de notificaciones que sí funciona; [openFails] rompe solo la rica. */
    private fun builders(openFails: Boolean = false) {
        intents()
        val notification = Mockito.mock(Notification::class.java)
        val action = Mockito.mock(Notification.Action::class.java)
        closeables += Mockito.mockConstruction(
            Notification.Builder::class.java,
            Mockito.withSettings().defaultAnswer { call ->
                if (call.method.name == "build") notification else Mockito.RETURNS_SELF.answer(call)
            },
        )
        closeables += Mockito.mockConstruction(
            Notification.Action.Builder::class.java,
            Mockito.withSettings().defaultAnswer { call ->
                if (call.method.name == "build") action else Mockito.RETURNS_SELF.answer(call)
            },
        )
        val intent = Mockito.mock(PendingIntent::class.java)
        closeables += Mockito.mockStatic(PendingIntent::class.java) { call ->
            if (openFails && call.method.name == "getActivity") throw IllegalStateException("texto privado")
            intent
        }
    }

    @Test
    fun `a failed fallback notification from show is logged`() {
        intents()
        captureLogs()
        val context = Mockito.mock(Context::class.java)
        Mockito.`when`(context.startForegroundService(any(Intent::class.java)))
            .thenThrow(SecurityException("texto privado"))
        Mockito.`when`(context.getSystemService(anyString()))
            .thenThrow(UnsupportedOperationException("texto privado"))

        ReminderAlertService.show(context, alert)

        assertLogged("no se pudo publicar el aviso de respaldo", "java.lang.UnsupportedOperationException")
    }

    @Test
    fun `a failed notification from the service is logged`() {
        builders()
        captureLogs()
        ReminderAlertService.testFailStartForeground = true
        val service = ReminderAlertService()

        service.onStartCommand(showIntent(alert.key), 0, 1)

        assertLogged("no se pudo publicar el aviso desde el servicio", "java.lang.NullPointerException")
    }

    @Test
    fun `a failed cancel from the service is logged`() {
        builders()
        captureLogs()
        val service = ReminderAlertService()
        service.onStartCommand(showIntent(alert.key), 0, 1)

        service.onStartCommand(showIntent(ReminderKey("otro-privado", 20)), 0, 2)

        assertLogged("no se pudo cancelar el aviso desde el servicio", "java.lang.NullPointerException")
    }

    @Test
    fun `a failed notification after a minimal foreground notice is logged`() {
        builders(openFails = true)
        captureLogs()
        val service = ReminderAlertService()

        service.onStartCommand(showIntent(alert.key), 0, 1)

        assertLogged("no se pudo publicar el aviso tras el primer plano mínimo", "java.lang.NullPointerException")
    }

    @Test
    fun `a system fallback without any tone is logged`() {
        closeables += Mockito.mockConstruction(AudioAttributes.Builder::class.java) { mock, _ ->
            Mockito.`when`(mock.setUsage(anyInt())).thenAnswer { mock }
            Mockito.`when`(mock.setContentType(anyInt())).thenAnswer { mock }
            Mockito.`when`(mock.build()).thenReturn(Mockito.mock(AudioAttributes::class.java))
        }
        val manager = Mockito.mockStatic(RingtoneManager::class.java)
        closeables += manager
        captureLogs()
        val fallback = RingtoneFallback(Mockito.mock(Context::class.java))

        fallback.play(ReminderType.ALARMA, false)
        assertEquals(1, logged.count { it.contains("no hay tono de respaldo") })

        val uri = Mockito.mock(Uri::class.java)
        manager.`when`<Any>(logVerification { RingtoneManager.getDefaultUri(anyInt()) }).thenReturn(uri)
        manager.`when`<Ringtone?>(logVerification { RingtoneManager.getRingtone(any(), any()) }).thenReturn(null)
        fallback.play(ReminderType.ALARMA, false)
        assertEquals(2, logged.count { it.contains("no hay tono de respaldo") })
    }
}
