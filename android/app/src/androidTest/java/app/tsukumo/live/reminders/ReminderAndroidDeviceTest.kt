package app.tsukumo.live.reminders

import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.widget.Button
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import app.tsukumo.live.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pruebas de las piezas Android con claves, canales y directorios temporales
 * de prueba. Todo lo creado se limpia en `finally`; nunca se usa el estado
 * real de la app ni el ReminderRuntime real.
 */
class ReminderAndroidDeviceTest {
    private fun context(): Context =
        InstrumentationRegistry.getInstrumentation().targetContext

    private fun deleteTree(file: File) {
        if (file.isDirectory) file.listFiles()?.forEach(::deleteTree)
        file.delete()
    }

    @Test
    fun `an exact alarm schedules and cancels with a test key and is cleaned up`() {
        val ctx = context()
        val alarms = AndroidReminderAlarms(ctx)
        val key = ReminderKey("prueba-alarma:${System.nanoTime()}", 1)
        try {
            assertFalse(alarms.hasScheduled(key))
            alarms.schedule(key, System.currentTimeMillis() + 5 * 60 * 1000L)
            assertTrue(alarms.hasScheduled(key))
        } finally {
            alarms.cancel(key)
            alarms.cancel(key)
            alarms.cancel(ReminderKey("prueba-no-existe:${System.nanoTime()}", 2))
        }
        assertFalse(alarms.hasScheduled(key))
    }

    @Test
    fun `the alert notification has text two actions and no notification sound`() {
        val ctx = context()
        val manager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channelId = "prueba_avisos_${System.nanoTime()}"
        val alert = ActiveAlert(
            key = ReminderKey("prueba:${System.nanoTime()}", 3),
            tipo = ReminderType.ALARMA,
            texto = "despertar temprano",
            quiet = false,
            startedAtMillis = System.currentTimeMillis(),
        )
        try {
            val notification = ReminderNotifications.buildAlert(ctx, alert, channelId)
            assertEquals(Notification.CATEGORY_ALARM, notification.category)
            assertEquals(Notification.VISIBILITY_PUBLIC, notification.visibility)
            assertNotNull(notification.fullScreenIntent)
            assertEquals(2, notification.actions.size)
            assertEquals(ctx.getString(R.string.reminder_done), notification.actions[0].title.toString())
            assertEquals(ctx.getString(R.string.reminder_postpone), notification.actions[1].title.toString())
            assertTrue(notification.extras.getString(Notification.EXTRA_TEXT)!!.contains("despertar"))
            assertNotNull(notification.extras.getString(Notification.EXTRA_TITLE))

            val channel = manager.getNotificationChannel(channelId)
            assertNotNull(channel)
            assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
            assertEquals(null, channel.sound)
            assertFalse(channel.shouldVibrate())
        } finally {
            manager.deleteNotificationChannel(channelId)
        }
    }

    @Test
    fun `two alerts get different notification ids and both keep their buttons`() {
        val ctx = context()
        val manager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channelId = "prueba_avisos_${System.nanoTime()}"
        val first = ActiveAlert(
            key = ReminderKey("prueba-a:${System.nanoTime()}", 10),
            tipo = ReminderType.ALARMA,
            texto = "primera",
            quiet = false,
            startedAtMillis = System.currentTimeMillis(),
        )
        val second = first.copy(
            key = ReminderKey("prueba-b:${System.nanoTime()}", 11),
            texto = "segunda",
        )
        ReminderAlertBridge.host = object : ReminderAlertBridge.Host {
            override fun isReady(context: Context): Boolean = true
            override fun alerts(context: Context): List<ActiveAlert> = emptyList()
            override fun requestState(context: Context) {}
            override fun action(context: Context, key: ReminderKey, type: ReminderActionType) {}
        }
        try {
            assertNotEquals(
                ReminderNotifications.notificationId(first.key),
                ReminderNotifications.notificationId(second.key),
            )
            ReminderNotifications.postAlert(ctx, first, channelId)
            ReminderNotifications.postAlert(ctx, second, channelId)
            val ids = manager.activeNotifications.map { it.id }.toSet()
            assertTrue("activas=$ids", ReminderNotifications.notificationId(first.key) in ids)
            assertTrue("activas=$ids", ReminderNotifications.notificationId(second.key) in ids)
            val activeFirst = manager.activeNotifications
                .first { it.id == ReminderNotifications.notificationId(first.key) }.notification
            val activeSecond = manager.activeNotifications
                .first { it.id == ReminderNotifications.notificationId(second.key) }.notification
            assertEquals(2, activeFirst.actions.size)
            assertEquals(2, activeSecond.actions.size)
            assertTrue(activeFirst.extras.getString(Notification.EXTRA_TEXT)!!.contains("primera"))
            assertTrue(activeSecond.extras.getString(Notification.EXTRA_TEXT)!!.contains("segunda"))
        } finally {
            ReminderNotifications.cancelAlert(ctx, first.key)
            ReminderNotifications.cancelAlert(ctx, second.key)
            manager.deleteNotificationChannel(channelId)
            ReminderAlertBridge.resetForTest()
        }
    }

    @Test
    fun `the alert screen shows the text and both buttons with a test bridge`() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ctx = instrumentation.targetContext
        val alert = ActiveAlert(
            key = ReminderKey("prueba-pantalla:${System.nanoTime()}", 4),
            tipo = ReminderType.TEMPORIZADOR,
            texto = "sacar el pan",
            quiet = false,
            startedAtMillis = SystemClock.elapsedRealtime(),
        )
        val actions = mutableListOf<ReminderActionType>()
        ReminderAlertBridge.host = object : ReminderAlertBridge.Host {
            override fun isReady(context: Context): Boolean = true
            override fun alerts(context: Context): List<ActiveAlert> = listOf(alert)
            override fun requestState(context: Context) {}
            override fun action(context: Context, key: ReminderKey, type: ReminderActionType) {
                actions += type
            }
        }
        try {
            val intent = ReminderNotifications.fillAlertIntent(
                Intent(ctx, ReminderAlertActivity::class.java)
                    .setAction(ReminderNotifications.ACTION_SHOW)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                alert,
            )
            val activity = instrumentation.startActivitySync(intent) as Activity
            try {
                val root = activity.window.decorView
                val texts = mutableListOf<String>()
                val buttons = mutableMapOf<String, Button>()
                fun walk(view: android.view.View) {
                    when (view) {
                        is Button -> {
                            texts += view.text.toString()
                            buttons[view.text.toString()] = view
                        }
                        is TextView -> texts += view.text.toString()
                    }
                    if (view is android.view.ViewGroup) {
                        for (i in 0 until view.childCount) walk(view.getChildAt(i))
                    }
                }
                walk(root)
                assertTrue(texts.toString(), texts.any { it.contains("sacar el pan") })
                val done = ctx.getString(R.string.reminder_done)
                val postpone = ctx.getString(R.string.reminder_postpone)
                assertTrue(buttons.containsKey(done))
                assertTrue(buttons.containsKey(postpone))
                instrumentation.runOnMainSync { buttons.getValue(done).performClick() }
                assertEquals(listOf(ReminderActionType.VISTO), actions)
                instrumentation.runOnMainSync {
                    buttons.getValue(postpone).performClick()
                }
                assertEquals(
                    listOf(ReminderActionType.VISTO, ReminderActionType.POSPONER),
                    actions,
                )
            } finally {
                activity.finish()
            }
        } finally {
            ReminderAlertBridge.resetForTest()
        }
    }

    @Test
    fun `the action receiver passes the reminder key and button type to the runtime`() {
        val ctx = context()
        val actions = mutableListOf<Pair<ReminderKey, ReminderActionType>>()
        ReminderRuntime.testUserActionHook = { key, type -> actions += key to type }
        try {
            val key = ReminderKey("prueba-boton:${System.nanoTime()}", 7)
            ctx.sendBroadcast(
                Intent(ctx, ReminderActionReceiver::class.java)
                    .setAction(ReminderReceiverLogic.ACTION_VISTO)
                    .putExtra(ReminderNotifications.EXTRA_OCURRENCIA, key.ocurrencia)
                    .putExtra(ReminderNotifications.EXTRA_VENCIMIENTO, key.vencimiento),
            )
            val deadline = System.currentTimeMillis() + 3_000
            while (actions.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertEquals(listOf(key to ReminderActionType.VISTO), actions)

            ctx.sendBroadcast(
                Intent(ctx, ReminderActionReceiver::class.java)
                    .setAction(ReminderReceiverLogic.ACTION_POSPONER)
                    .putExtra(ReminderNotifications.EXTRA_OCURRENCIA, key.ocurrencia)
                    .putExtra(ReminderNotifications.EXTRA_VENCIMIENTO, key.vencimiento),
            )
            while (actions.size < 2 && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertEquals(
                listOf(
                    key to ReminderActionType.VISTO,
                    key to ReminderActionType.POSPONER,
                ),
                actions,
            )
        } finally {
            ReminderRuntime.testUserActionHook = null
        }
    }

    @Test
    fun `the time change receiver notifies the runtime on TIME_SET`() {
        val ctx = context()
        val pm = ctx.packageManager
        for (action in listOf(
            ReminderReceiverLogic.ACTION_TIME_SET,
            ReminderReceiverLogic.ACTION_TIMEZONE_CHANGED,
        )) {
            val matches = pm.queryBroadcastReceivers(
                Intent(action).setPackage(ctx.packageName),
                PackageManager.MATCH_DIRECT_BOOT_AWARE,
            )
            assertTrue(
                "el manifiesto no registra ReminderTimeChangeReceiver para $action",
                matches.any {
                    it.activityInfo.name == ReminderTimeChangeReceiver::class.java.name &&
                        it.activityInfo.directBootAware
                },
            )
        }
        var calls = 0
        ReminderRuntime.testOnTimeChangedHook = { calls++ }
        try {
            ReminderTimeChangeReceiver().onReceive(
                ctx,
                Intent(ctx, ReminderTimeChangeReceiver::class.java)
                    .setAction(ReminderReceiverLogic.ACTION_TIME_SET),
            )
            assertEquals(1, calls)
        } finally {
            ReminderRuntime.testOnTimeChangedHook = null
        }
    }

    @Test
    fun `the alert screen closes when there is no active alert`() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ctx = instrumentation.targetContext
        ReminderAlertBridge.host = object : ReminderAlertBridge.Host {
            override fun isReady(context: Context): Boolean = true
            override fun alerts(context: Context): List<ActiveAlert> = emptyList()
            override fun requestState(context: Context) {}
            override fun action(context: Context, key: ReminderKey, type: ReminderActionType) {}
        }
        try {
            val intent = Intent(ctx, ReminderAlertActivity::class.java)
                .setAction(ReminderNotifications.ACTION_SHOW)
                .putExtra(ReminderNotifications.EXTRA_OCURRENCIA, "prueba-vieja")
                .putExtra(ReminderNotifications.EXTRA_VENCIMIENTO, 5L)
                .putExtra(ReminderNotifications.EXTRA_TIPO, ReminderType.ALARMA.name)
                .putExtra(ReminderNotifications.EXTRA_TEXTO, "ya terminada")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val activity = instrumentation.startActivitySync(intent) as Activity
            try {
                instrumentation.waitForIdleSync()
                assertTrue(activity.isFinishing)
            } finally {
                if (!activity.isFinishing) activity.finish()
            }
        } finally {
            ReminderAlertBridge.resetForTest()
        }
    }

    @Test
    fun `the persisted state survives a temporary device-protected directory round trip`() {
        val ctx = context()
        val dir = File(ctx.cacheDir, "pruebas-reminder-${System.nanoTime()}")
        val store = FileReminderStore(dir, "prueba.v1")
        val state = ReminderState(
            entries = listOf(
                ReminderEntry(
                    ocurrencia = "prueba-archivo:${System.nanoTime()}",
                    tipo = ReminderType.RECORDATORIO,
                    texto = "con \"comillas\"\ny salto",
                    vencimiento = 5,
                    triggerAtMillis = 1_700_000_000_000,
                    phase = EntryPhase.SCHEDULED,
                ),
                ReminderEntry(
                    ocurrencia = "prueba-sonando:6",
                    tipo = ReminderType.ALARMA,
                    texto = "despertar",
                    vencimiento = 6,
                    triggerAtMillis = 1_700_000_000_000,
                    phase = EntryPhase.SOUNDING,
                    startedAtMillis = 1_700_000_000_000,
                ),
            ),
        )
        try {
            store.save(state)
            assertEquals(state, store.load())
        } finally {
            deleteTree(dir)
        }
        assertFalse(dir.exists())
    }
}
