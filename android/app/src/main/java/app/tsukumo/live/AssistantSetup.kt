package app.tsukumo.live

/**
 * When the voice-interaction service may start the wake-word foreground
 * service. Android allows that background start for the app that provides
 * the active [android.service.voice.VoiceInteractionService], which is what
 * brings listening back after reboot and unlock without a visible activity.
 */
object AssistantListen {
    fun shouldStart(requested: Boolean, micGranted: Boolean, alreadyRunning: Boolean): Boolean =
        requested && micGranted && !alreadyRunning
}

enum class StartAttempt {
    QUIET,
    SHOW_STOPPED_NOTICE,
}

/**
 * Whether this package is the default assistant. The role wins when the
 * platform publishes it. Otherwise the secure setting, still `package/class`
 * on some builds, is the fallback.
 */
object AssistantRole {
    fun isThisApp(
        roleAvailable: Boolean,
        roleHeld: Boolean,
        voiceInteractionSetting: String?,
        packageName: String,
    ): Boolean {
        if (roleAvailable) return roleHeld
        val holder = voiceInteractionSetting
            ?.substringBefore('/')
            ?.trim()
            .orEmpty()
        return holder.isNotEmpty() && holder == packageName
    }

    /**
     * The hidden secure key is only a fallback. A hardened ROM may throw
     * when it is read, and the role already answers the question when the
     * platform publishes it.
     */
    fun needsSecureFallback(roleAvailable: Boolean): Boolean = !roleAvailable
}

/**
 * Which system screen can show the assistant choice. The ASSISTANT role is
 * not requestable, so the role dialog is never used. The default-app screen
 * for that role is first. Voice input and the default-apps list follow when
 * that activity is missing or blocked.
 */
enum class AssistantScreen {
    MANAGE_DEFAULT_APP,
    VOICE_INPUT,
    DEFAULT_APPS,
}

object AssistantScreens {
    const val ACTION_MANAGE_DEFAULT_APP = "android.intent.action.MANAGE_DEFAULT_APP"
    const val EXTRA_ROLE_NAME = "android.intent.extra.ROLE_NAME"

    /** Nothing to open when this app already holds the role. */
    fun first(roleHeld: Boolean): AssistantScreen? =
        if (roleHeld) null else AssistantScreen.MANAGE_DEFAULT_APP

    fun afterFailure(screen: AssistantScreen): AssistantScreen? = when (screen) {
        AssistantScreen.MANAGE_DEFAULT_APP -> AssistantScreen.VOICE_INPUT
        AssistantScreen.VOICE_INPUT -> AssistantScreen.DEFAULT_APPS
        AssistantScreen.DEFAULT_APPS -> null
    }

    /**
     * Walks the screens until one opens. Returns false when every screen is
     * missing or blocked, so the caller can show the existing status text.
     */
    fun open(start: AssistantScreen, tryOpen: (AssistantScreen) -> Boolean): Boolean {
        var screen: AssistantScreen? = start
        while (screen != null) {
            if (tryOpen(screen)) return true
            screen = afterFailure(screen)
        }
        return false
    }
}

/**
 * Battery exemption screens. The list is the safe page when the app is
 * already exempt, and the fallback when the request screen is missing.
 */
enum class BatteryScreen {
    REQUEST_EXEMPTION,
    OPTIMIZATION_LIST,
}

object BatteryScreens {
    fun first(alreadyExempt: Boolean): BatteryScreen =
        if (alreadyExempt) BatteryScreen.OPTIMIZATION_LIST else BatteryScreen.REQUEST_EXEMPTION

    fun afterFailure(screen: BatteryScreen): BatteryScreen? = when (screen) {
        BatteryScreen.REQUEST_EXEMPTION -> BatteryScreen.OPTIMIZATION_LIST
        BatteryScreen.OPTIMIZATION_LIST -> null
    }

    fun open(start: BatteryScreen, tryOpen: (BatteryScreen) -> Boolean) {
        var screen: BatteryScreen? = start
        while (screen != null) {
            if (tryOpen(screen)) return
            screen = afterFailure(screen)
        }
    }
}
