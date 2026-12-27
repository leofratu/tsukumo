package app.tsukumo.live

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.test.platform.app.InstrumentationRegistry
import app.tsukumo.live.reminders.ReminderAlertService
import app.tsukumo.live.reminders.ReminderRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class BootReceiverDeviceTest {
    private fun runningAppServices(ctx: Context): Set<String> {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        @Suppress("DEPRECATION")
        return am.getRunningServices(Int.MAX_VALUE)
            .map { it.service.className }
            .toSet()
    }

    @Test
    fun `boot receiver rearms the stored reminders on boot`() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val pm = ctx.packageManager
        for (action in listOf(
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
        )) {
            val matches = pm.queryBroadcastReceivers(
                Intent(action).setPackage(ctx.packageName),
                PackageManager.MATCH_DIRECT_BOOT_AWARE,
            )
            assertTrue(
                "el manifiesto no registra BootReceiver para $action",
                matches.any {
                    it.activityInfo.name == BootReceiver::class.java.name &&
                        it.activityInfo.directBootAware
                },
            )
        }

        val calls = AtomicInteger(0)
        val before = runningAppServices(ctx)
        ReminderRuntime.testRearmOnBootHook = { calls.incrementAndGet() }
        BootReceiver.testSkipListening = true
        try {
            BootReceiver().onReceive(
                ctx,
                Intent(ctx, BootReceiver::class.java)
                    .setAction(Intent.ACTION_BOOT_COMPLETED),
            )
            assertEquals(1, calls.get())
        } finally {
            ReminderRuntime.testRearmOnBootHook = null
            BootReceiver.testSkipListening = false
        }
        val added = runningAppServices(ctx) - before
        assertTrue(
            "el arranque dejó servicios corriendo: $added",
            WakeWordService::class.java.name !in added &&
                ReminderAlertService::class.java.name !in added,
        )
    }
}
