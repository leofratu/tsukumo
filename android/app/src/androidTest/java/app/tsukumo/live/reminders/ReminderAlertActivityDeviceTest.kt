package app.tsukumo.live.reminders

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pantalla de aviso con un host de prueba: estado por broadcast, intents
 * nuevos, host no listo, botones y puente por defecto. Nunca reproduce sonido
 * ni usa el estado real de la app; el host se restaura en `@After`.
 */
class ReminderAlertActivityDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val ctx: Context = instrumentation.targetContext
    private val launched = mutableListOf<Activity>()

    private class Ui(val title: String?, val text: String?, val buttons: Map<String, Button>)

    private fun collect(root: View): Ui {
        val texts = mutableListOf<String>()
        val buttons = mutableMapOf<String, Button>()
        fun walk(view: View) {
            when (view) {
                is Button -> buttons[view.text.toString()] = view
                is TextView -> texts += view.text.toString()
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
        }
        walk(root)
        return Ui(texts.getOrNull(0), texts.getOrNull(1), buttons)
    }

    private fun ui(activity: Activity): Ui {
        var result = Ui(null, null, emptyMap())
        instrumentation.runOnMainSync {
            result = collect(activity.window.decorView)
        }
        return result
    }

    private fun waitUntil(what: String, timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(25)
        }
        assertTrue("tiempo agotado esperando $what", condition())
    }

    private fun alert(keyName: String, tipo: ReminderType, texto: String): ActiveAlert =
        ActiveAlert(
            key = ReminderKey("prueba-${keyName}:${System.nanoTime()}", 4),
            tipo = tipo,
            texto = texto,
            quiet = true,
            startedAtMillis = 1_700_000_000_000L,
        )

    private fun intentFor(alert: ActiveAlert): Intent = ReminderNotifications.fillAlertIntent(
        Intent(ctx, ReminderAlertActivity::class.java)
            .setAction(ReminderNotifications.ACTION_SHOW)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        alert,
    )

    private fun launch(intent: Intent): Activity {
        val activity = instrumentation.startActivitySync(intent) as Activity
        launched += activity
        return activity
    }

    private fun stateBroadcast(hasAlert: Boolean, alert: ActiveAlert? = null): Intent {
        val intent = Intent(ReminderRuntime.ACTION_ALERT_STATE)
            .setPackage(ctx.packageName)
            .putExtra(ReminderRuntime.EXTRA_HAS_ALERT, hasAlert)
        if (alert != null) ReminderNotifications.fillAlertIntent(intent, alert)
        return intent
    }

    private fun click(activity: Activity, label: String) {
        instrumentation.runOnMainSync {
            val button = collect(activity.window.decorView).buttons[label]
            assertNotNull("no esta el boton $label", button)
            button!!.performClick()
        }
    }

    @After
    fun tearDown() {
        launched.forEach { activity ->
            runCatching {
                instrumentation.runOnMainSync {
                    if (!activity.isFinishing) activity.finish()
                }
            }
        }
        launched.clear()
        runCatching { instrumentation.waitForIdleSync() }
        ReminderAlertBridge.resetForTest()
        ReminderRuntime.testUserActionHook = null
    }

    @Test
    fun `a foreign broadcast leaves the screen unchanged and an alert state repaints it`() {
        val first = alert("primera", ReminderType.RECORDATORIO, "texto inicial propio")
        val second = alert("segunda", ReminderType.TEMPORIZADOR, "texto repintado propio")
        ReminderAlertBridge.host = object : ReminderAlertBridge.Host {
            override fun isReady(context: Context): Boolean = true
            override fun alerts(context: Context): List<ActiveAlert> = listOf(first)
            override fun requestState(context: Context) {}
            override fun action(context: Context, key: ReminderKey, type: ReminderActionType) {}
        }
        val activity = launch(intentFor(first))
        waitUntil("texto inicial") { ui(activity).text == first.texto }
        assertEquals(
            ReminderNotifications.typeLabel(ctx, ReminderType.RECORDATORIO),
            ui(activity).title,
        )

        ctx.sendBroadcast(
            Intent("app.tsukumo.live.PRUEBA_ACCION_AJENA")
                .setPackage(ctx.packageName)
                .putExtra(ReminderRuntime.EXTRA_HAS_ALERT, false),
        )
        instrumentation.waitForIdleSync()
        assertFalse(activity.isFinishing)
        assertEquals(first.texto, ui(activity).text)

        ctx.sendBroadcast(stateBroadcast(true, second))
        waitUntil("repintado con el segundo aviso") {
            ui(activity).text == second.texto &&
                ui(activity).title == ReminderNotifications.typeLabel(ctx, ReminderType.TEMPORIZADOR)
        }
        assertFalse(activity.isFinishing)
    }

    @Test
    fun `an alert state without alert closes the screen`() {
        val first = alert("cierre", ReminderType.ALARMA, "aviso que se cierra")
        ReminderAlertBridge.host = object : ReminderAlertBridge.Host {
            override fun isReady(context: Context): Boolean = true
            override fun alerts(context: Context): List<ActiveAlert> = listOf(first)
            override fun requestState(context: Context) {}
            override fun action(context: Context, key: ReminderKey, type: ReminderActionType) {}
        }
        val activity = launch(intentFor(first))
        waitUntil("aviso visible") { ui(activity).text == first.texto }
        ctx.sendBroadcast(stateBroadcast(false))
        waitUntil("que la pantalla termine") { activity.isFinishing }
    }

    @Test
    fun `an unreadable alert in the state broadcast keeps the current text`() {
        val first = alert("ilegible", ReminderType.ALARMA, "texto que debe quedarse")
        ReminderAlertBridge.host = object : ReminderAlertBridge.Host {
            override fun isReady(context: Context): Boolean = true
            override fun alerts(context: Context): List<ActiveAlert> = listOf(first)
            override fun requestState(context: Context) {}
            override fun action(context: Context, key: ReminderKey, type: ReminderActionType) {}
        }
        val activity = launch(intentFor(first))
        waitUntil("aviso visible") { ui(activity).text == first.texto }
        ctx.sendBroadcast(
            stateBroadcast(false).apply {
                putExtra(ReminderRuntime.EXTRA_HAS_ALERT, true)
                putExtra(ReminderNotifications.EXTRA_OCURRENCIA, "ilegible")
                putExtra(ReminderNotifications.EXTRA_VENCIMIENTO, 5L)
                putExtra(ReminderNotifications.EXTRA_TEXTO, "no debe pintarse")
                putExtra(ReminderNotifications.EXTRA_TIPO, "NO_EXISTE")
            },
        )
        instrumentation.waitForIdleSync()
        assertFalse(activity.isFinishing)
        assertEquals(first.texto, ui(activity).text)
    }

    @Test
    fun `a new intent switches the screen to the reminder it names`() {
        val first = alert("intent-a", ReminderType.ALARMA, "primero del intent")
        val second = alert("intent-b", ReminderType.RECORDATORIO, "segundo del intent")
        ReminderAlertBridge.host = object : ReminderAlertBridge.Host {
            override fun isReady(context: Context): Boolean = true
            override fun alerts(context: Context): List<ActiveAlert> = listOf(first, second)
            override fun requestState(context: Context) {}
            override fun action(context: Context, key: ReminderKey, type: ReminderActionType) {}
        }
        val activity = launch(intentFor(first))
        waitUntil("primer aviso") { ui(activity).text == first.texto }
        val newIntent = ReminderNotifications.fillAlertIntent(
            Intent(ctx, ReminderAlertActivity::class.java)
                .setAction(ReminderNotifications.ACTION_SHOW)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            second,
        )
        instrumentation.runOnMainSync { activity.startActivity(newIntent) }
        waitUntil("segundo aviso por onNewIntent") {
            ui(activity).text == second.texto &&
                ui(activity).title == ReminderNotifications.typeLabel(ctx, ReminderType.RECORDATORIO)
        }
    }

    @Test
    fun `a host that is not ready requests state and does not close the screen`() {
        var requests = 0
        ReminderAlertBridge.host = object : ReminderAlertBridge.Host {
            override fun isReady(context: Context): Boolean = false
            override fun alerts(context: Context): List<ActiveAlert> = emptyList()
            override fun requestState(context: Context) {
                requests++
            }
            override fun action(context: Context, key: ReminderKey, type: ReminderActionType) {}
        }
        val activity = launch(
            Intent(ctx, ReminderAlertActivity::class.java)
                .setAction(ReminderNotifications.ACTION_SHOW)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        waitUntil("peticion de estado") { requests == 1 }
        instrumentation.waitForIdleSync()
        assertEquals(1, requests)
        assertFalse(activity.isFinishing)
    }

    @Test
    fun `postpone shows the remaining alert and done closes when none is left`() {
        val first = alert("posponer-a", ReminderType.RECORDATORIO, "aviso que se pospone")
        val second = alert("posponer-b", ReminderType.ALARMA, "aviso que queda")
        val remaining = mutableListOf(first, second)
        val actions = mutableListOf<Pair<ReminderKey, ReminderActionType>>()
        ReminderAlertBridge.host = object : ReminderAlertBridge.Host {
            override fun isReady(context: Context): Boolean = true
            override fun alerts(context: Context): List<ActiveAlert> = remaining.toList()
            override fun requestState(context: Context) {}
            override fun action(context: Context, key: ReminderKey, type: ReminderActionType) {
                actions += key to type
                remaining.removeAll { it.key == key }
            }
        }
        val activity = launch(intentFor(first))
        waitUntil("primer aviso") { ui(activity).text == first.texto }

        click(activity, ctx.getString(app.tsukumo.live.R.string.reminder_postpone))
        waitUntil("aviso restante tras posponer") { ui(activity).text == second.texto }
        assertEquals(listOf(first.key to ReminderActionType.POSPONER), actions)
        assertFalse(activity.isFinishing)

        click(activity, ctx.getString(app.tsukumo.live.R.string.reminder_done))
        waitUntil("que la pantalla termine sin avisos") { activity.isFinishing }
        assertEquals(
            listOf(
                first.key to ReminderActionType.POSPONER,
                second.key to ReminderActionType.VISTO,
            ),
            actions,
        )
    }

    @Test
    fun `the default bridge delegates readiness alerts state and actions to the real runtime`() {
        val host = ReminderAlertBridge.host
        assertFalse(host.isReady(ctx))
        assertEquals(emptyList<ActiveAlert>(), host.alerts(ctx))

        host.requestState(ctx)
        waitUntil("que el runtime quede cargado") { host.isReady(ctx) }
        assertTrue(host.isReady(ctx))

        val key = ReminderKey("prueba-puente:${System.nanoTime()}", 9)
        val recorded = mutableListOf<Pair<ReminderKey, ReminderActionType>>()
        ReminderRuntime.testUserActionHook = { k, t -> recorded += k to t }
        host.action(ctx, key, ReminderActionType.POSPONER)
        waitUntil("accion delegada al runtime") {
            recorded == listOf(key to ReminderActionType.POSPONER)
        }
    }
}
