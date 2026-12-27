package app.tsukumo.live.reminders

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import app.tsukumo.live.R
import app.tsukumo.live.ajustes.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Ejercita el ReminderAlertService real (primer plano, notificaciones y
 * stopSelfResult) con un runtime de prueba, archivo temporal, canal de prueba
 * y claves de prueba. No toca el estado real de la app ni mata el proceso.
 */
class ReminderAlertServiceDeviceTest {
    private lateinit var ctx: Context
    private lateinit var dir: File
    private lateinit var store: FileReminderStore
    private lateinit var channelId: String
    private lateinit var manager: NotificationManager
    private var conversation = false
    private var now = 1_700_000_000_000L
    private var elapsed = 1_000_000L
    private lateinit var engine: ReminderEngine
    private val keys = mutableListOf<ReminderKey>()
    private val stopCount = AtomicInteger(0)

    private class FakeAlarms : ReminderAlarms {
        val scheduled = linkedMapOf<ReminderKey, Long>()
        override fun schedule(key: ReminderKey, triggerAtMillis: Long) {
            scheduled[key] = triggerAtMillis
        }
        override fun cancel(key: ReminderKey) {
            scheduled.remove(key)
        }
    }

    private val played = AtomicInteger(0)

    private inner class FakePlayer : ReminderPlayer {
        override fun play(alert: ActiveAlert) {
            played.incrementAndGet()
        }
        override fun setQuiet(quiet: Boolean) {}
        override fun stop() {}
    }

    private fun realAlertIsNear(): Boolean {
        val realStore = FileReminderStore(Settings.deviceProtectedFilesDir(ctx))
        val state = runCatching { realStore.load() }.getOrNull() ?: ReminderState()
        val limit = System.currentTimeMillis() + 15 * 60_000L
        val nearState = state.entries.any { e ->
            e.phase == EntryPhase.SOUNDING || e.phase == EntryPhase.QUEUED ||
                e.phase == EntryPhase.DEFERRED ||
                (e.phase == EntryPhase.SCHEDULED && e.triggerAtMillis <= limit)
        }
        val realChannelActive = manager.activeNotifications.any {
            it.notification.channelId == ReminderNotifications.CHANNEL_ID
        }
        return nearState || realChannelActive
    }

    @Before
    fun setUp() {
        ctx = InstrumentationRegistry.getInstrumentation().targetContext
        manager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        assumeTrue(
            "Hay una alarma o aviso real de la app a menos de 15 minutos; se omite la prueba para no tocarla",
            !realAlertIsNear(),
        )
        channelId = "prueba_servicio_${System.nanoTime()}"
        dir = File(ctx.cacheDir, "prueba-servicio-${System.nanoTime()}")
        store = FileReminderStore(dir, "prueba.v1")
        engine = ReminderEngine(
            store = store,
            clock = { now },
            alarms = FakeAlarms(),
            player = FakePlayer(),
            conversationActive = { conversation },
            elapsedClock = { elapsed },
        )
        stopCount.set(0)
        ReminderAlertService.testChannelIdOverride = channelId
        ReminderAlertService.testOnStopSelf = { stopCount.incrementAndGet() }
        ReminderAlertService.testRuntimeOverride = object : ReminderAlarmRuntime {
            override fun onLocalAlarm(key: ReminderKey, onResult: (List<ActiveAlert>) -> Unit) {
                engine.onLocalAlarm(key)
                onResult(engine.visibleAlerts())
            }

            override fun visibleAlerts(): List<ActiveAlert> = engine.visibleAlerts()
        }
    }

    @After
    fun tearDown() {
        if (!::dir.isInitialized) return
        val ourIds = keys.map { ReminderNotifications.notificationId(it) }.toSet() +
            ReminderAlertService.DISCREET_NOTIFICATION_ID
        val realAlertActive = manager.activeNotifications.any {
            it.notification.channelId == ReminderNotifications.CHANNEL_ID ||
                (it.id !in ourIds && it.notification.channelId != channelId)
        }
        if (!realAlertActive) {
            runCatching {
                ctx.startService(
                    Intent(ctx, ReminderAlertService::class.java)
                        .setAction(ReminderNotifications.ACTION_HIDE),
                )
            }
            Thread.sleep(150)
            runCatching { ctx.stopService(Intent(ctx, ReminderAlertService::class.java)) }
            manager.cancel(ReminderAlertService.DISCREET_NOTIFICATION_ID)
            for (key in keys) ReminderNotifications.cancelAlert(ctx, key)
        }
        ReminderAlertService.resetTestOverrides()
        deleteTree(dir)
        runCatching { manager.deleteNotificationChannel(channelId) }
    }

    private fun deleteTree(file: File) {
        if (file.isDirectory) file.listFiles()?.forEach(::deleteTree)
        file.delete()
    }

    // El reloj de pared y el elapsed avanzan juntos, como en el dispositivo;
    // si solo salta el de pared el motor lo trata como cambio de hora real.
    private fun advance(ms: Long) {
        now += ms
        elapsed += ms
    }

    private fun apply(servidor: Long, vararg reminders: RemoteReminder) {
        engine.applyPoll(
            engine.beginPoll(),
            RemindersFetch.Ok(ReminderSnapshot(servidor, reminders.toList())),
        )
    }

    private fun waitUntil(timeoutMs: Long = 4_000L, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(40)
        }
        return condition()
    }

    @Test
    fun `a reminder deferred by conversation reaches the real service without killing the process`() {
        conversation = true
        val server = now / 1000
        val key = ReminderKey("prueba-diferido:${System.nanoTime()}", server + 60)
        keys += key
        val remote = RemoteReminder(
            ocurrencia = key.ocurrencia,
            tipo = ReminderType.RECORDATORIO,
            texto = "recado diferido",
            vencimiento = key.vencimiento,
            estado = ReminderStatus.PENDIENTE,
            pospuesto = false,
        )
        apply(server, remote)
        advance(60_000)

        ReminderAlertService.startAlarm(ctx, key)
        assertTrue(
            "el servicio no entregó la alarma al motor",
            waitUntil { engine.stateSnapshot().entries.any { it.phase == EntryPhase.DEFERRED } },
        )
        assertTrue(
            "el estado diferido no quedó en el archivo temporal",
            waitUntil { store.load().entries.any { it.phase == EntryPhase.DEFERRED } },
        )
        val alertId = ReminderNotifications.notificationId(key)
        assertTrue(
            "quedó una notificación de aviso inesperada",
            waitUntil {
                manager.activeNotifications.none {
                    it.id == alertId || it.id == ReminderAlertService.DISCREET_NOTIFICATION_ID
                }
            },
        )
    }

    @Test
    fun `the real service passes from one alarm to the next with its own buttons`() {
        val server = now / 1000
        val first = RemoteReminder(
            ocurrencia = "prueba-a:${System.nanoTime()}",
            tipo = ReminderType.ALARMA,
            texto = "primera alarma",
            vencimiento = server - 1,
            estado = ReminderStatus.SONANDO,
            pospuesto = false,
        )
        val second = RemoteReminder(
            ocurrencia = "prueba-b:${System.nanoTime()}",
            tipo = ReminderType.ALARMA,
            texto = "segunda alarma",
            vencimiento = server - 1,
            estado = ReminderStatus.SONANDO,
            pospuesto = false,
        )
        keys += first.key
        keys += second.key
        apply(server, first, second)
        val alerts = engine.visibleAlerts()
        assertEquals(1, alerts.size)
        assertEquals(first.key, alerts.single().key)

        ReminderAlertService.startAlarm(ctx, first.key)
        val firstId = ReminderNotifications.notificationId(first.key)
        assertTrue(waitUntil {
            manager.activeNotifications.any { it.id == firstId }
        })
        val firstNotification = manager.activeNotifications
            .first { it.id == firstId }.notification
        assertEquals(2, firstNotification.actions.size)
        assertEquals("primera alarma", firstNotification.extras.getString(Notification.EXTRA_TEXT))

        engine.userAction(first.key, ReminderActionType.VISTO)
        val next = engine.visibleAlerts().single()
        assertEquals(second.key, next.key)
        ReminderAlertService.show(ctx, next)
        val secondId = ReminderNotifications.notificationId(second.key)
        assertTrue(waitUntil {
            manager.activeNotifications.any { it.id == secondId }
        })
        assertTrue(
            "la primera notificación no desapareció: " +
                manager.activeNotifications.map { it.id },
            waitUntil {
                manager.activeNotifications.none { it.id == firstId }
            },
        )
        val secondNotification = manager.activeNotifications
            .first { it.id == secondId }.notification
        assertEquals(2, secondNotification.actions.size)
        assertEquals("segunda alarma", secondNotification.extras.getString(Notification.EXTRA_TEXT))
        assertFalse(store.load().entries.isEmpty())
        assertTrue(store.load().entries.any { it.ocurrencia == second.ocurrencia })
    }

    @Test
    fun `an invalid key or a failing engine reaches foreground and stops without killing the process`() {
        ctx.startForegroundService(
            Intent(ctx, ReminderAlertService::class.java)
                .setAction(ReminderNotifications.ACTION_ALARM),
        )
        assertTrue(
            "el servicio no llegó a correr y terminar para la clave inválida",
            waitUntil { stopCount.get() == 1 },
        )
        assertTrue(waitUntil {
            manager.activeNotifications.none {
                it.id == ReminderAlertService.DISCREET_NOTIFICATION_ID
            }
        })

        ReminderAlertService.testRuntimeOverride = object : ReminderAlarmRuntime {
            override fun onLocalAlarm(key: ReminderKey, onResult: (List<ActiveAlert>) -> Unit) {
                throw IllegalStateException("motor roto")
            }
        }
        val key = ReminderKey("prueba-error:${System.nanoTime()}", 1)
        keys += key
        ReminderAlertService.startAlarm(ctx, key)
        assertTrue(
            "el servicio no llegó a correr y terminar con el motor roto",
            waitUntil { stopCount.get() == 2 },
        )
        assertTrue(waitUntil {
            manager.activeNotifications.none {
                it.id == ReminderAlertService.DISCREET_NOTIFICATION_ID ||
                    it.id == ReminderNotifications.notificationId(key)
            }
        })
    }

    @Test
    fun `R5 attending the foreground alert passes foreground to the remaining one and removes only that notification`() {
        val server = now / 1000
        val first = ActiveAlert(
            key = ReminderKey("prueba-r5-a:${System.nanoTime()}", server),
            tipo = ReminderType.ALARMA,
            texto = "primera",
            quiet = false,
            startedAtMillis = now,
        )
        val second = ActiveAlert(
            key = ReminderKey("prueba-r5-b:${System.nanoTime()}", server),
            tipo = ReminderType.ALARMA,
            texto = "segunda",
            quiet = false,
            startedAtMillis = now,
        )
        keys += first.key
        keys += second.key
        var visible = listOf(first, second)
        ReminderAlertService.testRuntimeOverride = object : ReminderAlarmRuntime {
            override fun onLocalAlarm(key: ReminderKey, onResult: (List<ActiveAlert>) -> Unit) {
                onResult(visible)
            }

            override fun visibleAlerts(): List<ActiveAlert> = visible
        }
        ReminderAlertService.show(ctx, first)
        val firstId = ReminderNotifications.notificationId(first.key)
        assertTrue(waitUntil { manager.activeNotifications.any { it.id == firstId } })
        ReminderAlertService.show(ctx, second)
        val secondId = ReminderNotifications.notificationId(second.key)
        assertTrue(waitUntil {
            manager.activeNotifications.any { it.id == firstId } &&
                manager.activeNotifications.any { it.id == secondId }
        })

        // Se atiende el primero: el runtime publica solo el segundo, sin
        // cancelar antes la notificación de primer plano.
        visible = listOf(second)
        ReminderAlertService.show(ctx, second)
        assertTrue(
            "quedó la notificación atendida: " + manager.activeNotifications.map { it.id },
            waitUntil { manager.activeNotifications.none { it.id == firstId } },
        )
        assertTrue(waitUntil { manager.activeNotifications.any { it.id == secondId } })
        val remaining = manager.activeNotifications.first { it.id == secondId }.notification
        assertEquals(2, remaining.actions.size)
        assertEquals("segunda", remaining.extras.getString(Notification.EXTRA_TEXT))
    }

    @Test
    fun `when the foreground is denied the alert still sounds and posts its two buttons`() {
        val server = now / 1000
        val key = ReminderKey("prueba-denegado:${System.nanoTime()}", server - 1)
        keys += key
        val remote = RemoteReminder(
            ocurrencia = key.ocurrencia,
            tipo = ReminderType.ALARMA,
            texto = "suena aunque nieguen el primer plano",
            vencimiento = key.vencimiento,
            estado = ReminderStatus.SONANDO,
            pospuesto = false,
        )
        apply(server, remote)
        ReminderAlertService.testFailStartForeground = true
        ReminderAlertService.startAlarm(ctx, key)
        assertTrue(
            "el motor no reprodujo el sonido con el primer plano denegado",
            waitUntil { played.get() >= 1 },
        )
        assertTrue(waitUntil { stopCount.get() >= 1 })
        val alertId = ReminderNotifications.notificationId(key)
        assertTrue(
            "no quedó el aviso con botones tras negar el primer plano",
            waitUntil {
                manager.activeNotifications.any {
                    it.id == alertId && it.notification.actions.size == 2
                }
            },
        )
        val notification = manager.activeNotifications
            .first { it.id == alertId }.notification
        assertEquals(ctx.getString(R.string.reminder_done), notification.actions[0].title.toString())
        assertEquals(ctx.getString(R.string.reminder_postpone), notification.actions[1].title.toString())
    }

    @Test
    fun `the minimal notification can open the alert screen`() {
        val notification = ReminderNotifications.buildMinimal(ctx, channelId)
        assertTrue(
            "la notificación mínima no abre ReminderAlertActivity",
            notification.contentIntent != null,
        )
    }

    @Test
    fun `a second alert keeps the first notification and its buttons active`() {
        val server = now / 1000
        val first = ActiveAlert(
            key = ReminderKey("prueba-a:${System.nanoTime()}", server),
            tipo = ReminderType.ALARMA,
            texto = "primera",
            quiet = false,
            startedAtMillis = now,
        )
        val second = first.copy(
            key = ReminderKey("prueba-b:${System.nanoTime()}", server),
            texto = "segunda",
        )
        keys += first.key
        keys += second.key
        ReminderAlertService.testRuntimeOverride = object : ReminderAlarmRuntime {
            override fun onLocalAlarm(key: ReminderKey, onResult: (List<ActiveAlert>) -> Unit) {
                onResult(listOf(first, second))
            }

            override fun visibleAlerts(): List<ActiveAlert> = listOf(first, second)
        }
        ReminderAlertService.show(ctx, first)
        val firstId = ReminderNotifications.notificationId(first.key)
        assertTrue(waitUntil { manager.activeNotifications.any { it.id == firstId } })
        ReminderAlertService.show(ctx, second)
        val secondId = ReminderNotifications.notificationId(second.key)
        assertTrue(waitUntil { manager.activeNotifications.any { it.id == secondId } })
        val active = manager.activeNotifications.map { it.id }.toSet()
        assertTrue("activas=$active", firstId in active)
        assertTrue("activas=$active", secondId in active)
        assertEquals(
            2,
            manager.activeNotifications.first { it.id == firstId }.notification.actions.size,
        )
        assertEquals(
            2,
            manager.activeNotifications.first { it.id == secondId }.notification.actions.size,
        )
    }

    @Test
    fun `the alarm receiver delivers its alarm through the real service`() {
        val server = now / 1000
        val key = ReminderKey("prueba-receptor:${System.nanoTime()}", server + 60)
        keys += key
        val remote = RemoteReminder(
            ocurrencia = key.ocurrencia,
            tipo = ReminderType.ALARMA,
            texto = "receptor",
            vencimiento = key.vencimiento,
            estado = ReminderStatus.PENDIENTE,
            pospuesto = false,
        )
        apply(server, remote)
        advance(60_000)
        ctx.sendBroadcast(
            Intent(ctx, ReminderAlarmReceiver::class.java)
                .setAction(ReminderReceiverLogic.ACTION_ALARM)
                .putExtra(ReminderNotifications.EXTRA_OCURRENCIA, key.ocurrencia)
                .putExtra(ReminderNotifications.EXTRA_VENCIMIENTO, key.vencimiento),
        )
        assertTrue(
            "el receptor no entregó la alarma al motor",
            waitUntil { played.get() >= 1 && engine.visibleAlerts().any { it.key == key } },
        )
        val alertId = ReminderNotifications.notificationId(key)
        assertTrue(
            "el aviso del receptor no quedó con botones",
            waitUntil {
                manager.activeNotifications.any {
                    it.id == alertId && it.notification.actions.size == 2
                }
            },
        )
    }

    @Test
    fun `HIDE removes the foreground alert and stops the service`() {
        val server = now / 1000
        val alert = ActiveAlert(
            key = ReminderKey("prueba-hide:${System.nanoTime()}", server),
            tipo = ReminderType.ALARMA,
            texto = "ocultar",
            quiet = false,
            startedAtMillis = now,
        )
        keys += alert.key
        ReminderAlertService.testRuntimeOverride = object : ReminderAlarmRuntime {
            override fun onLocalAlarm(key: ReminderKey, onResult: (List<ActiveAlert>) -> Unit) {
                onResult(listOf(alert))
            }

            override fun visibleAlerts(): List<ActiveAlert> = listOf(alert)
        }
        ReminderAlertService.show(ctx, alert)
        val alertId = ReminderNotifications.notificationId(alert.key)
        assertTrue(waitUntil { manager.activeNotifications.any { it.id == alertId } })
        ctx.startService(
            Intent(ctx, ReminderAlertService::class.java)
                .setAction(ReminderNotifications.ACTION_HIDE),
        )
        assertTrue(waitUntil { stopCount.get() >= 1 })
        assertTrue(
            "HIDE dejó la notificación visible: " + manager.activeNotifications.map { it.id },
            waitUntil { manager.activeNotifications.none { it.id == alertId } },
        )
    }

    @Test
    fun `H3 hiding while an alarm is pending does not stop the service and the alarm still shows`() {
        val server = now / 1000
        val shown = ActiveAlert(
            key = ReminderKey("prueba-h3-a:${System.nanoTime()}", server),
            tipo = ReminderType.ALARMA,
            texto = "visible",
            quiet = false,
            startedAtMillis = now,
        )
        val pending = ActiveAlert(
            key = ReminderKey("prueba-h3-b:${System.nanoTime()}", server),
            tipo = ReminderType.ALARMA,
            texto = "pendiente",
            quiet = false,
            startedAtMillis = now,
        )
        keys += shown.key
        keys += pending.key
        val callback = AtomicReference<((List<ActiveAlert>) -> Unit)?>(null)
        ReminderAlertService.testRuntimeOverride = object : ReminderAlarmRuntime {
            override fun onLocalAlarm(key: ReminderKey, onResult: (List<ActiveAlert>) -> Unit) {
                callback.set(onResult)
            }

            override fun visibleAlerts(): List<ActiveAlert> = listOf(pending)
        }
        ReminderAlertService.show(ctx, shown)
        val shownId = ReminderNotifications.notificationId(shown.key)
        assertTrue(waitUntil { manager.activeNotifications.any { it.id == shownId } })

        ReminderAlertService.startAlarm(ctx, pending.key)
        assertTrue(waitUntil { callback.get() != null })
        ctx.startService(
            Intent(ctx, ReminderAlertService::class.java)
                .setAction(ReminderNotifications.ACTION_HIDE),
        )
        Thread.sleep(300)
        assertEquals("HIDE detuvo el servicio con la alarma pendiente", 0, stopCount.get())

        callback.get()!!.invoke(listOf(pending))
        val pendingId = ReminderNotifications.notificationId(pending.key)
        assertTrue(
            "la alarma pendiente no quedó visible",
            waitUntil { manager.activeNotifications.any { it.id == pendingId } },
        )
        assertEquals(0, stopCount.get())
    }

    @Test
    fun `the service result deadline tick stops a silent alarm without killing the process`() {
        val key = ReminderKey("prueba-tick:${System.nanoTime()}", 1)
        keys += key
        ReminderAlertService.testRuntimeOverride = object : ReminderAlarmRuntime {
            override fun onLocalAlarm(key: ReminderKey, onResult: (List<ActiveAlert>) -> Unit) {}
        }
        ReminderAlertService.startAlarm(ctx, key)
        Thread.sleep(500)
        assertEquals("el servicio se detuvo antes del plazo de 4 s", 0, stopCount.get())
        assertTrue(
            "el plazo de 4 s no publicó y detuvo el servicio",
            waitUntil(timeoutMs = 6_000L) { stopCount.get() >= 1 },
        )
        assertTrue(waitUntil {
            manager.activeNotifications.none {
                it.id == ReminderAlertService.DISCREET_NOTIFICATION_ID
            }
        })
    }
}
