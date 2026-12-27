package app.tsukumo.live

import android.app.Activity
import android.app.role.RoleManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** Rol de asistente y exención de batería. */
internal class AssistantSection(private val activity: Activity) {
    private lateinit var assistantView: TextView
    private lateinit var batteryView: TextView

    fun addTo(root: LinearLayout, pad: Int) {
        assistantView = TextView(activity).apply {
            textSize = 14f
            setTextColor(Color.BLACK)
            setPadding(0, pad, 0, 0)
        }
        root.addView(assistantView)

        root.addView(Button(activity).apply {
            text = activity.getString(R.string.assistant_button)
            setOnClickListener { openAssistantSettings() }
        })

        batteryView = TextView(activity).apply {
            textSize = 14f
            setPadding(0, pad / 2, 0, 0)
        }
        root.addView(batteryView)

        root.addView(Button(activity).apply {
            text = activity.getString(R.string.battery_button)
            setOnClickListener { requestBatteryExemption() }
        })
    }

    fun refresh() {
        val power = activity.getSystemService(Context.POWER_SERVICE) as PowerManager
        batteryView.text = if (power.isIgnoringBatteryOptimizations(activity.packageName)) {
            activity.getString(R.string.battery_ok)
        } else {
            activity.getString(R.string.battery_pending)
        }
        assistantView.text = assistantStatusText()
    }

    /**
     * Opens the system screen. Does not grant the role.
     * ASSISTANT is not requestable, so the role dialog is never used.
     * When this app does not hold the role, the default-app screen for that
     * role is first. Voice input is next, then the default-apps list.
     * A missing or blocked activity is skipped. When none open, the existing
     * unavailable status is shown. [onResume] reads the role again on return.
     */
    private fun openAssistantSettings() {
        val (_, held) = assistantRole()
        val start = AssistantScreens.first(held) ?: return
        val opened = AssistantScreens.open(start, ::openAssistantScreen)
        if (!opened) {
            assistantView.text = activity.getString(R.string.assistant_status_unavailable)
        }
    }

    private fun openAssistantScreen(screen: AssistantScreen): Boolean {
        try {
            when (screen) {
                AssistantScreen.MANAGE_DEFAULT_APP -> activity.startActivity(
                    Intent(AssistantScreens.ACTION_MANAGE_DEFAULT_APP).putExtra(
                        AssistantScreens.EXTRA_ROLE_NAME,
                        RoleManager.ROLE_ASSISTANT,
                    ),
                )
                AssistantScreen.VOICE_INPUT ->
                    activity.startActivity(Intent(AndroidSettings.ACTION_VOICE_INPUT_SETTINGS))
                AssistantScreen.DEFAULT_APPS ->
                    activity.startActivity(Intent(AndroidSettings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
            }
            return true
        } catch (_: ActivityNotFoundException) {
            return false
        } catch (_: SecurityException) {
            return false
        }
    }

    /**
     * Opens the system screen. Does not change the exemption by itself.
     * When it is already granted, opens the list so the choice stays visible.
     * A missing settings activity is ignored instead of crashing the screen.
     */
    private fun requestBatteryExemption() {
        val power = activity.getSystemService(Context.POWER_SERVICE) as PowerManager
        val exempt = power.isIgnoringBatteryOptimizations(activity.packageName)
        BatteryScreens.open(BatteryScreens.first(exempt), ::openBatteryScreen)
    }

    private fun openBatteryScreen(screen: BatteryScreen): Boolean = runCatching {
        when (screen) {
            BatteryScreen.REQUEST_EXEMPTION -> activity.startActivity(
                Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:${activity.packageName}")),
            )
            BatteryScreen.OPTIMIZATION_LIST -> activity.startActivity(
                Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            )
        }
    }.isSuccess

    /** Si el rol existe y si lo tiene esta app. */
    private fun assistantRole(): Pair<Boolean, Boolean> {
        val roleManager = activity.getSystemService(RoleManager::class.java)
        val available = roleManager?.isRoleAvailable(RoleManager.ROLE_ASSISTANT) == true
        val held = available && roleManager?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true
        return available to held
    }

    private fun assistantStatusText(): String {
        val (available, held) = assistantRole()
        val secure = if (AssistantRole.needsSecureFallback(available)) {
            runCatching {
                AndroidSettings.Secure.getString(
                    activity.contentResolver,
                    SECURE_VOICE_INTERACTION_SERVICE,
                )
            }.getOrNull()
        } else {
            null
        }
        val isAssistant = AssistantRole.isThisApp(available, held, secure, activity.packageName)
        return when {
            isAssistant -> activity.getString(R.string.assistant_status_held)
            available -> activity.getString(R.string.assistant_status_missing)
            else -> activity.getString(R.string.assistant_status_unavailable)
        }
    }

    private companion object {
        /**
         * Settings.Secure key for the current voice interaction component
         * (`package/class`). Hidden from the SDK stub used to compile, so the
         * name is inlined.
         */
        private const val SECURE_VOICE_INTERACTION_SERVICE = "voice_interaction_service"
    }
}
