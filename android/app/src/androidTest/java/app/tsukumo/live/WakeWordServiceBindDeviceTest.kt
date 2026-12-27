package app.tsukumo.live

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.test.platform.app.InstrumentationRegistry
import app.tsukumo.live.escucha.ListeningStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `onCreate` y `onDestroy` reales de WakeWordService en el paquete
 * `.cobertura`, alcanzados solo con `bindService(BIND_AUTO_CREATE)` y
 * `unbindService`: nunca arranca la escucha, no abre el micrófono y no deja
 * primer plano. En ese camino solo registra receptores de depuración, programa
 * la poda diaria y engancha recordatorios dentro del propio paquete.
 */
class WakeWordServiceBindDeviceTest {
    private val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun waitUntil(what: String, timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(30)
        }
        assertTrue("tiempo agotado esperando $what", condition())
    }

    @Suppress("DEPRECATION")
    private fun runningCoberturaService(am: ActivityManager): ActivityManager.RunningServiceInfo? =
        am.getRunningServices(Int.MAX_VALUE).firstOrNull {
            it.service.className == WakeWordService::class.java.name &&
                it.service.packageName == ctx.packageName
        }

    @Test
    fun `binding auto-create runs create and destroy without foreground listening or microphone`() {
        assertTrue(
            "la prueba solo corre en el paquete .cobertura",
            CoberturaTestPackage.allows(ctx.packageName),
        )
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val notifications =
            ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        assertTrue(
            "el paquete .cobertura no debe tener servicios de escucha antes de la prueba",
            runningCoberturaService(am) == null,
        )

        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {}
            override fun onServiceDisconnected(name: ComponentName?) {}
        }
        val intent = Intent(ctx, WakeWordService::class.java)
        val bound = ctx.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        assertTrue("bindService no acepto el servicio", bound)
        try {
            waitUntil("que WakeWordService quede corriendo por el bind") {
                runningCoberturaService(am) != null
            }
            val info = runningCoberturaService(am)!!
            assertFalse("el servicio quedo en primer plano", info.foreground)
            assertFalse("el servicio abrio la escucha o el microfono", ListeningStatus.isRunning)
            assertTrue(
                "el servicio publico notificaciones: " +
                    notifications.activeNotifications.map { it.notification.channelId },
                notifications.activeNotifications.isEmpty(),
            )
        } finally {
            ctx.unbindService(connection)
        }
        waitUntil("que unbind llame a onDestroy") {
            runningCoberturaService(am) == null
        }
        assertFalse("la escucha quedo activa tras onDestroy", ListeningStatus.isRunning)
        assertTrue(
            "onDestroy dejo notificaciones activas",
            notifications.activeNotifications.isEmpty(),
        )
    }
}
