package app.tsukumo.live

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StoppedNoticeReceiverDeviceTest {
    private val instrumentation by lazy { InstrumentationRegistry.getInstrumentation() }
    private val base: Context by lazy { instrumentation.targetContext }
    private val receiver by lazy { StoppedNoticeReceiver() }

    @Test
    fun `ignores intents that are not the notice tap`() {
        val context = FakeContext(base)
        receiver.onReceive(context, null)
        receiver.onReceive(context, Intent("app.tsukumo.live.OTHER"))
        assertTrue(context.started.isEmpty())
        assertTrue(activeNotifications().isEmpty())
    }

    @Test
    fun `a tap with microphone permission starts the wake word service`() {
        val context = FakeContext(base)
        context.granted = true
        receiver.onReceive(
            context,
            Intent(WakeWordService.ACTION_NOTICE_TAP),
        )
        assertEquals(1, context.started.size)
        val component = context.started.single().component
        assertEquals(
            ComponentName(base.packageName, WakeWordService::class.java.name),
            component,
        )
        assertTrue(activeNotifications().isEmpty())
    }

    @Test
    fun `a tap without microphone permission posts the permission notice`() {
        val context = FakeContext(base)
        context.granted = false
        context.nullApplicationContext = true
        try {
            receiver.onReceive(context, Intent(WakeWordService.ACTION_NOTICE_TAP))
            assertTrue(context.started.isEmpty())
            val active = activeNotifications()
            assertTrue("no se publico el aviso de permiso", active.isNotEmpty())
            val notification = active.first().notification
            val text = notification.extras.getCharSequence("android.text")?.toString()
            assertEquals(base.getString(R.string.notification_permission_missing), text)
        } finally {
            clearNotifications()
        }
    }

    @Test
    fun `the installed receiver is direct boot aware`() {
        val info = base.packageManager.getReceiverInfo(
            ComponentName(base, StoppedNoticeReceiver::class.java),
            0,
        )
        assertTrue(info.directBootAware)
    }

    private class FakeContext(base: Context) : ContextWrapper(base) {
        var granted = false
        var nullApplicationContext = false
        val started = mutableListOf<Intent>()

        override fun getApplicationContext(): Context? =
            if (nullApplicationContext) null else this

        override fun checkSelfPermission(permission: String): Int =
            if (granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED

        override fun startForegroundService(service: Intent): ComponentName? {
            started += service
            return null
        }
    }

    private fun activeNotifications() =
        (base.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .activeNotifications
            .filter { it.packageName == base.packageName }

    private fun clearNotifications() {
        val manager = base.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.activeNotifications
            .filter { it.packageName == base.packageName }
            .forEach { manager.cancel(it.id) }
    }
}
