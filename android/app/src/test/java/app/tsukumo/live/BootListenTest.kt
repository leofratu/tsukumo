package app.tsukumo.live

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BootListenTest {
    @Test
    fun `a requested listening starts on every boot event`() {
        for (trigger in BootTrigger.values()) {
            val decision = BootListen.decide(
                trigger = trigger,
                requested = true,
                micGranted = true,
                alreadyRunning = false,
            )
            assertTrue("trigger $trigger", decision.start)
            assertNull("trigger $trigger", decision.skip)
        }
    }

    @Test
    fun `a stopped listening stays stopped`() {
        val decision = BootListen.decide(
            trigger = BootTrigger.BOOT_COMPLETED,
            requested = false,
            micGranted = true,
            alreadyRunning = false,
        )
        assertFalse(decision.start)
        assertEquals(BootSkip.NOT_REQUESTED, decision.skip)
    }

    @Test
    fun `locked boot still asks the microphone before the first unlock`() {
        val decision = BootListen.decide(
            trigger = BootTrigger.LOCKED_BOOT_COMPLETED,
            requested = true,
            micGranted = true,
            alreadyRunning = false,
        )
        assertTrue(decision.start)
        assertNull(decision.skip)
    }

    @Test
    fun `a missing microphone permission skips the start`() {
        val decision = BootListen.decide(
            trigger = BootTrigger.PACKAGE_REPLACED,
            requested = true,
            micGranted = false,
            alreadyRunning = false,
        )
        assertFalse(decision.start)
        assertEquals(BootSkip.MIC_NOT_GRANTED, decision.skip)
    }

    @Test
    fun `an already running service is never duplicated`() {
        val decision = BootListen.decide(
            trigger = BootTrigger.BOOT_COMPLETED,
            requested = true,
            micGranted = true,
            alreadyRunning = true,
        )
        assertFalse(decision.start)
        assertEquals(BootSkip.ALREADY_RUNNING, decision.skip)
    }

    @Test
    fun `a denied start leaves a notice and never retries on its own`() {
        assertEquals(StartAttempt.QUIET, BootListen.afterStartAttempt(ListenStart.STARTED))
        // The missing microphone permission already posts the notice that
        // opens the app; a resume tap could not grant the permission.
        assertEquals(StartAttempt.QUIET, BootListen.afterStartAttempt(ListenStart.MIC_MISSING))
        assertEquals(
            StartAttempt.SHOW_STOPPED_NOTICE,
            BootListen.afterStartAttempt(ListenStart.DENIED),
        )
    }

    @Test
    fun `only the resume intents are handled`() {
        assertEquals(
            BootTrigger.LOCKED_BOOT_COMPLETED,
            BootListen.triggerFor(Intent.ACTION_LOCKED_BOOT_COMPLETED),
        )
        assertEquals(
            BootTrigger.BOOT_COMPLETED,
            BootListen.triggerFor(Intent.ACTION_BOOT_COMPLETED),
        )
        assertEquals(
            BootTrigger.PACKAGE_REPLACED,
            BootListen.triggerFor(Intent.ACTION_MY_PACKAGE_REPLACED),
        )
        // Only runtime-registered receivers get this one; a manifest receiver
        // never sees it, and BOOT_COMPLETED follows the first unlock.
        assertNull(BootListen.triggerFor(Intent.ACTION_USER_UNLOCKED))
        assertNull(BootListen.triggerFor(null))
        assertNull(BootListen.triggerFor(Intent.ACTION_SCREEN_ON))
    }

    @Test
    fun `a boot decision cannot start without clearing its skip reason`() {
        assertThrows(IllegalArgumentException::class.java) {
            BootDecision(start = true, skip = BootSkip.NOT_REQUESTED)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BootDecision(start = false, skip = null)
        }
    }

    @Test
    fun `a stop plan without a notice or stop call only reports its running state`() {
        val calls = mutableListOf<String>()
        ListenStop.apply(
            plan = StopPlan(showNotice = false, reportRunning = true, stopService = false),
            showNotice = { calls.add("notice") },
            report = { running -> calls.add("report=$running") },
            stop = { calls.add("stop") },
        )
        assertEquals(listOf("report=true"), calls)
    }

    @Test
    fun `the stopped notice is skipped only while the service really listens or restarts`() {
        assertTrue(
            BootListen.stoppedNoticeWorthShowing(
                outcome = ListenStart.DENIED,
                running = false,
                restartPending = false,
            ),
        )
        assertFalse(
            "the assistant role is not checked here, only the real state",
            BootListen.stoppedNoticeWorthShowing(
                outcome = ListenStart.DENIED,
                running = true,
                restartPending = false,
            ),
        )
        assertFalse(
            BootListen.stoppedNoticeWorthShowing(
                outcome = ListenStart.DENIED,
                running = false,
                restartPending = true,
            ),
        )
        assertFalse(
            BootListen.stoppedNoticeWorthShowing(
                outcome = ListenStart.MIC_MISSING,
                running = false,
                restartPending = false,
            ),
        )
        assertFalse(
            BootListen.stoppedNoticeWorthShowing(
                outcome = ListenStart.STARTED,
                running = false,
                restartPending = false,
            ),
        )
    }

    @Test
    fun `a foreground refusal inside the service keeps the notice and stops quietly`() {
        val plan = ListenStop.foregroundDenied()
        assertTrue(plan.showNotice)
        assertFalse(plan.reportRunning)
        assertTrue(plan.stopService)
        assertFalse(plan.settleForegroundDebt)
    }

    @Test
    fun `a missing permission at onStartCommand settles the debt then posts its notice`() {
        val plan = ListenStop.missingPermission()
        assertTrue("the permission notice must be posted, not dropped", plan.showNotice)
        assertTrue(plan.stopService)
        assertTrue(plan.settleForegroundDebt)

        val calls = mutableListOf<String>()
        ListenStop.apply(
            plan = plan,
            showNotice = { calls.add("notice") },
            report = { running -> calls.add("report=$running") },
            stop = { calls.add("stop") },
            settleForegroundDebt = { calls.add("settle") },
        )
        assertEquals(listOf("settle", "notice", "report=false", "stop"), calls)
    }
}
