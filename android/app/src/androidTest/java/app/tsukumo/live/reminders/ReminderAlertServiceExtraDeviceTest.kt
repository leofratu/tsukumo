package app.tsukumo.live.reminders

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Caminos de ReminderAlertService que dependen de Android: fallos al arrancar
 * o detener el servicio con un contexto que lanza, accion desconocida y
 * `onBind`. Usa canales y claves de prueba y restaura los sustitutos en
 * `@After`.
 */
class ReminderAlertServiceExtraDeviceTest {
    private val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val manager =
        ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private class FailingStartContext(base: Context, private val reason: String) : ContextWrapper(base) {
        val foregroundStarts = mutableListOf<String?>()
        val serviceStarts = mutableListOf<String?>()

        override fun getApplicationContext(): Context = this

        override fun startForegroundService(service: Intent): ComponentName? {
            foregroundStarts += service.action
            throw RuntimeException(reason)
        }

        override fun startService(service: Intent): ComponentName? {
            serviceStarts += service.action
            throw RuntimeException(reason)
        }
    }

    private fun waitUntil(what: String, timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(30)
        }
        assertTrue("tiempo agotado esperando $what", condition())
    }

    @After
    fun tearDown() {
        runCatching { ctx.stopService(Intent(ctx, ReminderAlertService::class.java)) }
        ReminderAlertService.resetTestOverrides()
        runCatching { manager.deleteNotificationChannel(ReminderNotifications.CHANNEL_ID) }
    }

    @Test
    fun `show posts the alert with its buttons when the foreground service is refused`() {
        val key = ReminderKey("prueba-fallo-show:${System.nanoTime()}", 4)
        val alert = ActiveAlert(
            key = key,
            tipo = ReminderType.ALARMA,
            texto = "aviso propio tras negar el servicio",
            quiet = true,
            startedAtMillis = 1_700_000_000_000L,
        )
        val failing = FailingStartContext(ctx, "primer plano negado por prueba")
        try {
            ReminderAlertService.show(failing, alert)
            assertEquals(listOf(ReminderNotifications.ACTION_SHOW), failing.foregroundStarts)
            val id = ReminderNotifications.notificationId(key)
            waitUntil("notificacion publicada tras el fallo") {
                manager.activeNotifications.any { it.id == id }
            }
            val posted = manager.activeNotifications.first { it.id == id }.notification
            assertEquals(2, posted.actions.size)
            assertTrue(posted.extras.getString(Notification.EXTRA_TEXT)!!.contains(alert.texto))
        } finally {
            ReminderNotifications.cancelAlert(ctx, key)
            manager.deleteNotificationChannel(ReminderNotifications.CHANNEL_ID)
        }
    }

    @Test
    fun `hide swallows a refused service start after trying the hide intent`() {
        val failing = FailingStartContext(ctx, "servicio negado por prueba")
        ReminderAlertService.hide(failing)
        assertEquals(listOf(ReminderNotifications.ACTION_HIDE), failing.serviceStarts)
        assertTrue(
            manager.activeNotifications.none {
                it.id == ReminderAlertService.DISCREET_NOTIFICATION_ID
            },
        )
    }

    @Test
    fun `startAlarm falls back to the local alarm when the foreground service is refused`() {
        val failing = FailingStartContext(ctx, "alarma sin primer plano")
        val key = ReminderKey("prueba-fallo-alarma:${System.nanoTime()}", 8)
        assertFalse(ReminderRuntime.get(ctx).isLoaded())
        ReminderAlertService.startAlarm(failing, key)
        assertEquals(listOf(ReminderNotifications.ACTION_ALARM), failing.foregroundStarts)
        waitUntil("que el runtime reciba la alarma local") {
            ReminderRuntime.get(ctx).isLoaded()
        }
        assertEquals(emptyList<ActiveAlert>(), ReminderRuntime.get(ctx).visibleAlerts())
    }

    @Test
    fun `an unknown service action stops the service without posting a notification`() {
        val channelId = "prueba_servicio_extra_${System.nanoTime()}"
        val stops = AtomicInteger(0)
        ReminderAlertService.testChannelIdOverride = channelId
        ReminderAlertService.testOnStopSelf = { stops.incrementAndGet() }
        try {
            val started = ctx.startService(
                Intent(ctx, ReminderAlertService::class.java)
                    .setAction("app.tsukumo.live.PRUEBA_DESCONOCIDA"),
            )
            assertNotNull("startService no acepto el servicio", started)
            waitUntil("que el servicio se detenga tras la accion desconocida") {
                stops.get() == 1
            }
            assertTrue(
                "la accion desconocida dejo una notificacion",
                manager.activeNotifications.none { it.notification.channelId == channelId },
            )
            assertTrue(
                "la accion desconocida dejo la notificacion discreta",
                manager.activeNotifications.none {
                    it.id == ReminderAlertService.DISCREET_NOTIFICATION_ID
                },
            )
        } finally {
            ctx.stopService(Intent(ctx, ReminderAlertService::class.java))
            manager.deleteNotificationChannel(channelId)
        }
    }

    @Test
    fun `the service does not expose a binder`() {
        assertNull(ReminderAlertService().onBind(null))
    }
}
