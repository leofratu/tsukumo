package app.tsukumo.live.reminders

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Puente para que la pantalla de aviso no cargue el runtime real en pruebas
 * instrumentadas. En la app usa siempre el ReminderRuntime de la aplicación.
 */
object ReminderAlertBridge {
    interface Host {
        fun isReady(context: Context): Boolean
        fun alerts(context: Context): List<ActiveAlert>
        fun requestState(context: Context)
        fun action(context: Context, key: ReminderKey, type: ReminderActionType)
    }

    private val runtimeHost = object : Host {
        override fun isReady(context: Context): Boolean =
            ReminderRuntime.get(context).isLoaded()

        override fun alerts(context: Context): List<ActiveAlert> =
            ReminderRuntime.get(context).visibleAlerts()

        override fun requestState(context: Context) {
            ReminderRuntime.get(context).requestState()
        }

        override fun action(context: Context, key: ReminderKey, type: ReminderActionType) {
            ReminderRuntime.get(context).userAction(key, type)
        }
    }

    @Volatile
    var host: Host = runtimeHost

    fun resetForTest() {
        host = runtimeHost
    }
}

/**
 * Pantalla del aviso: muestra el texto del recordatorio y los botones
 * «Listo» y «Posponer 10 min», también sobre la pantalla bloqueada
 * (`showWhenLocked` + `turnScreenOn`). Sin aviso activo se cierra.
 */
class ReminderAlertActivity : Activity() {
    private var titleView: TextView? = null
    private var textView: TextView? = null
    private var doneButton: Button? = null
    private var postponeButton: Button? = null
    private var current: ActiveAlert? = null

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ReminderRuntime.ACTION_ALERT_STATE) return
            val has = intent.getBooleanExtra(ReminderRuntime.EXTRA_HAS_ALERT, false)
            if (!has) {
                current = null
                finish()
                return
            }
            val alert = ReminderNotifications.alertFromIntent(intent)
            if (alert != null) {
                current = alert
                render(alert)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        setContentView(buildUi())
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        refresh()
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(ReminderRuntime.ACTION_ALERT_STATE)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(stateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(
                stateReceiver,
                filter,
                ReminderRuntime.alertPermission(this),
                null,
            )
        }
        val host = ReminderAlertBridge.host
        if (!host.isReady(this)) {
            host.requestState(this)
        }
        refresh()
    }

    override fun onPause() {
        runCatching { unregisterReceiver(stateReceiver) }
        super.onPause()
    }

    private fun refresh() {
        val host = ReminderAlertBridge.host
        // Antes que las alertas: «listo» se marca después de publicarlas.
        val ready = host.isReady(this)
        val alerts = host.alerts(this)
        val key = ReminderNotifications.keyFromIntent(intent)
        val active = key?.let { k -> alerts.firstOrNull { it.key == k } }
            ?: alerts.lastOrNull()
        if (active == null) {
            current = null
            if (ready) finish()
            return
        }
        current = active
        render(active)
    }

    private fun render(alert: ActiveAlert) {
        titleView?.text = ReminderNotifications.typeLabel(this, alert.tipo)
        textView?.text = alert.texto
        doneButton?.text = getString(app.tsukumo.live.R.string.reminder_done)
        postponeButton?.text = getString(app.tsukumo.live.R.string.reminder_postpone)
    }

    private fun buildUi(): LinearLayout {
        val pad = (24 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(Color.WHITE)
        }
        titleView = TextView(this).apply {
            textSize = 22f
            setTextColor(Color.parseColor("#B00020"))
            gravity = Gravity.CENTER
        }
        root.addView(titleView)
        textView = TextView(this).apply {
            textSize = 28f
            setTextColor(Color.BLACK)
            gravity = Gravity.CENTER
            setPadding(0, pad, 0, pad)
        }
        root.addView(textView)
        doneButton = Button(this).apply {
            text = getString(app.tsukumo.live.R.string.reminder_done)
            setOnClickListener { act(ReminderActionType.VISTO) }
        }
        root.addView(doneButton)
        postponeButton = Button(this).apply {
            text = getString(app.tsukumo.live.R.string.reminder_postpone)
            setOnClickListener { act(ReminderActionType.POSPONER) }
        }
        root.addView(postponeButton)
        return root
    }

    private fun act(type: ReminderActionType) {
        val alert = current ?: return
        val host = ReminderAlertBridge.host
        host.action(this, alert.key, type)
        val alerts = host.alerts(this)
        val next = alerts.firstOrNull { it.key == alert.key } ?: alerts.lastOrNull()
        if (next == null) {
            current = null
            finish()
        } else {
            current = next
            render(next)
        }
    }
}
