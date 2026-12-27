package app.tsukumo.live

import android.content.Intent

/**
 * Which system event asked the app to listen again, and whether it may start
 * the microphone service. Pure logic so the decision is unit-tested: the
 * receiver and the voice-interaction service only apply it.
 *
 * Android 14+ forbids a `microphone` foreground service started from a
 * `BOOT_COMPLETED` receiver, and before the first unlock the credential
 * protected stores are gone. The receiver still tries: the app provides the
 * active [android.service.voice.VoiceInteractionService], the documented
 * while-in-use exemption. When the platform refuses, the attempt is not
 * retried in a loop and the stopped notice stays up for a tap.
 */
enum class BootTrigger {
    LOCKED_BOOT_COMPLETED,
    BOOT_COMPLETED,
    PACKAGE_REPLACED,
}

enum class BootSkip {
    NOT_REQUESTED,
    MIC_NOT_GRANTED,
    ALREADY_RUNNING,
}

data class BootDecision(
    val start: Boolean,
    val skip: BootSkip?,
) {
    init {
        require(start == (skip == null)) { "start and skip disagree" }
    }
}

enum class ListenStart {
    STARTED,
    DENIED,
    MIC_MISSING,
}

/**
 * What a refused start must still do. A `startForeground` refusal happens
 * inside the service, after `Context.startService` already succeeded, so the
 * service itself has to leave the stopped notice and stop quietly: no crash
 * and no retry loop.
 */
data class StopPlan(
    val showNotice: Boolean,
    val reportRunning: Boolean,
    val stopService: Boolean,
    val settleForegroundDebt: Boolean = false,
)

object ListenStop {
    fun foregroundDenied(): StopPlan = StopPlan(
        showNotice = true,
        reportRunning = false,
        stopService = true,
    )

    /**
     * The permission disappeared between [WakeWordService.start] and
     * `onStartCommand`. The service was entered through
     * `startForegroundService`, so it still owes a `startForeground` call:
     * the plan settles that debt before stopping instead of leaving the
     * promise unpaid. It also posts the permission-needed notice, which opens
     * the app where the permission can be granted.
     */
    fun missingPermission(): StopPlan = StopPlan(
        showNotice = true,
        reportRunning = false,
        stopService = true,
        settleForegroundDebt = true,
    )

    /**
     * Applies [plan] to the service's side effects. Kept here, with the plan,
     * so a unit test verifies the wiring (notice, state broadcast, stop) and
     * the service only supplies the Android calls.
     */
    fun apply(
        plan: StopPlan,
        showNotice: () -> Unit,
        report: (Boolean) -> Unit,
        stop: () -> Unit,
        settleForegroundDebt: () -> Unit = {},
    ) {
        if (plan.settleForegroundDebt) settleForegroundDebt()
        if (plan.showNotice) showNotice()
        report(plan.reportRunning)
        if (plan.stopService) stop()
    }
}

object BootListen {
    fun triggerFor(action: String?): BootTrigger? = when (action) {
        Intent.ACTION_LOCKED_BOOT_COMPLETED -> BootTrigger.LOCKED_BOOT_COMPLETED
        Intent.ACTION_BOOT_COMPLETED -> BootTrigger.BOOT_COMPLETED
        Intent.ACTION_MY_PACKAGE_REPLACED -> BootTrigger.PACKAGE_REPLACED
        // ACTION_USER_UNLOCKED only reaches receivers registered at runtime,
        // so it never arrives at this manifest receiver. The system sends
        // BOOT_COMPLETED right after the first unlock.
        else -> null
    }

    fun decide(
        trigger: BootTrigger,
        requested: Boolean,
        micGranted: Boolean,
        alreadyRunning: Boolean,
    ): BootDecision = when {
        !requested -> BootDecision(start = false, skip = BootSkip.NOT_REQUESTED)
        !micGranted -> BootDecision(start = false, skip = BootSkip.MIC_NOT_GRANTED)
        alreadyRunning -> BootDecision(start = false, skip = BootSkip.ALREADY_RUNNING)
        // Locked boot is the whole point: try even before the first unlock.
        else -> BootDecision(start = true, skip = null)
    }

    /**
     * [ListenStart.DENIED] needs the stopped notice: a denied start must not
     * crash or be retried in a loop, it waits for a tap. [ListenStart.MIC_MISSING]
     * is already reported by [WakeWordService.start] with the notice that opens
     * the app, because the missing permission cannot be fixed from the tray.
     *
     * Holding the assistant role is not a reason to hide the notice: the
     * assistant service only runs [AssistantVoiceInteractionService.onReady] when
     * the system binds it, and that may not happen again after the first
     * locked boot. The notice is skipped only when the service is really
     * listening or waiting to reopen the microphone, because then it would be
     * false.
     */
    fun afterStartAttempt(outcome: ListenStart): StartAttempt = when (outcome) {
        ListenStart.STARTED,
        ListenStart.MIC_MISSING,
        -> StartAttempt.QUIET
        ListenStart.DENIED -> StartAttempt.SHOW_STOPPED_NOTICE
    }

    fun stoppedNoticeWorthShowing(
        outcome: ListenStart,
        running: Boolean,
        restartPending: Boolean,
    ): Boolean = afterStartAttempt(outcome) == StartAttempt.SHOW_STOPPED_NOTICE &&
        !running &&
        !restartPending
}
