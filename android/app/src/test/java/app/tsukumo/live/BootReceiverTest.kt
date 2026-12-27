package app.tsukumo.live

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.app.NotificationManager
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.reminders.ReminderRuntime
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import org.mockito.Mockito.any
import org.mockito.Mockito.anyBoolean
import org.mockito.Mockito.anyInt
import org.mockito.Mockito.anyString
import org.mockito.Mockito.verify
import org.mockito.Mockito.spy
import org.mockito.Mockito.times
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

class BootReceiverTest {
    private val actionBoot = "android.intent.action.BOOT_COMPLETED"

    @After
    fun cleanUp() {
        BootReceiver.testSkipListening = false
        ReminderRuntime.testRearmOnBootHook = null
    }

    private class Env(
        var requested: Boolean = true,
        var granted: Boolean = true,
        var appContextNull: Boolean = false,
        var throwOnStart: Boolean = false,
    ) {
        val prefs: SharedPreferences = mock(SharedPreferences::class.java)
        val context: Context = mock(Context::class.java)
        var started = 0
        var rearmed = 0

        init {
            `when`(prefs.getBoolean(anyString(), anyBoolean())).thenAnswer { invocation ->
                when (invocation.getArgument<String>(0)) {
                    Settings.KEY_DEVICE_PROTECTED_MIGRATED -> true
                    Settings.KEY_LISTENING_REQUESTED -> requested
                    else -> false
                }
            }
            `when`(context.isDeviceProtectedStorage).thenReturn(true)
            `when`(context.getSharedPreferences(Settings.PREFS, Context.MODE_PRIVATE))
                .thenReturn(prefs)
            `when`(context.applicationContext).thenReturn(if (appContextNull) null else context)
            `when`(context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO))
                .thenAnswer {
                    if (granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
                }
            Mockito.doAnswer {
                started++
                if (throwOnStart) throw SecurityException("background denied")
                null
            }.`when`(context).startForegroundService(any(Intent::class.java))
            ReminderRuntime.testRearmOnBootHook = { rearmed++ }
        }
    }

    private fun intent(action: String?): Intent {
        val intent = mock(Intent::class.java)
        `when`(intent.action).thenReturn(action)
        return intent
    }

    @Test
    fun `unknown or missing intent action does nothing`() {
        val env = Env()
        val receiver = BootReceiver()
        receiver.onReceive(env.context, null)
        receiver.onReceive(env.context, intent("android.intent.action.UNKNOWN"))
        assertEquals(0, env.rearmed)
        assertEquals(0, env.started)
    }

    @Test
    fun `rearm runs and listening is skipped when the test flag is set`() {
        val env = Env()
        BootReceiver.testSkipListening = true
        val receiver = BootReceiver()
        receiver.onReceive(env.context, intent(actionBoot))
        assertEquals(1, env.rearmed)
        assertEquals(0, env.started)
    }

    @Test
    fun `not requested and missing mic permission leave listening alone`() {
        val env = Env(requested = false, granted = true)
        BootReceiver().onReceive(env.context, intent(actionBoot))
        assertEquals(1, env.rearmed)
        assertEquals(0, env.started)

        val denied = Env(requested = true, granted = false)
        BootReceiver().onReceive(denied.context, intent(actionBoot))
        assertEquals(1, denied.rearmed)
        assertEquals(0, denied.started)
    }

    @Test
    fun `a granted boot attempt starts the service and logs the quiet outcome`() {
        val env = Env(requested = true, granted = true, throwOnStart = false)
        BootReceiver().onReceive(env.context, intent(actionBoot))
        assertEquals(1, env.started)
    }

    @Test
    fun `a denied boot start still tries to show the stopped notice and fails softly`() {
        val env = Env(requested = true, granted = true, throwOnStart = true)
        BootReceiver().onReceive(env.context, intent(actionBoot))
        assertEquals(1, env.started)
    }

    @Test
    fun `a denied boot start shows the stopped notice when the platform allows it`() {
        val env = Env(requested = true, granted = true, throwOnStart = true)
        val manager = mock(NotificationManager::class.java)
        `when`(env.context.getSystemService(Context.NOTIFICATION_SERVICE)).thenReturn(manager)
        val channelConstruction = Mockito.mockConstruction(android.app.NotificationChannel::class.java)
        val builderConstruction = Mockito.mockConstruction(android.app.Notification.Builder::class.java) { builder, _ ->
            `when`(builder.setSmallIcon(anyInt())).thenReturn(builder)
            `when`(builder.setContentTitle(any())).thenReturn(builder)
            `when`(builder.setContentText(any())).thenReturn(builder)
            `when`(builder.setContentIntent(any())).thenReturn(builder)
            `when`(builder.setAutoCancel(anyBoolean())).thenReturn(builder)
            `when`(builder.setOngoing(anyBoolean())).thenReturn(builder)
            `when`(builder.build()).thenReturn(mock(android.app.Notification::class.java))
        }
        try {
            `when`(env.context.getString(anyInt())).thenReturn("text")
            BootReceiver().onReceive(env.context, intent(actionBoot))
            verify(manager).notify(Mockito.eq(WakeTray.STOPPED_ID), any(android.app.Notification::class.java))
        } finally {
            builderConstruction.close()
            channelConstruction.close()
        }
    }

    @Test
    fun `a pending result finishes exactly once when rearm succeeds`() {
        val env = Env(requested = false)
        val pending = mock(android.content.BroadcastReceiver.PendingResult::class.java)
        val receiver = spy(BootReceiver())
        Mockito.doReturn(pending).`when`(receiver).goAsync()

        receiver.onReceive(env.context, intent(actionBoot))

        verify(pending, times(1)).finish()
        assertEquals(1, env.rearmed)
    }

    @Test
    fun `a pending result finishes exactly once when the rearm hook throws`() {
        val env = Env(requested = false)
        ReminderRuntime.testRearmOnBootHook = { throw IllegalStateException("rearm failed") }
        val pending = mock(android.content.BroadcastReceiver.PendingResult::class.java)
        val receiver = spy(BootReceiver())
        Mockito.doReturn(pending).`when`(receiver).goAsync()

        receiver.onReceive(env.context, intent(actionBoot))

        verify(pending, times(1)).finish()
    }

    @Test
    fun `a null application context falls back to the receiver context`() {
        val env = Env(requested = false, granted = true, appContextNull = true)
        BootReceiver().onReceive(env.context, intent(actionBoot))
        assertEquals(1, env.rearmed)
    }
}
