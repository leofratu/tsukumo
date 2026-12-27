package app.tsukumo.live

import android.app.NotificationManager
import android.os.Bundle
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import androidx.test.platform.app.InstrumentationRegistry
import app.tsukumo.live.ajustes.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantVoiceInteractionServiceDeviceTest {
    private val base: Context by lazy { InstrumentationRegistry.getInstrumentation().targetContext }
    private val fake by lazy { FakeContext(base) }
    private val service by lazy { AssistantVoiceInteractionService().also { it.attachContextForTest(fake) } }

    @After
    fun tearDown() {
        runCatching { Settings.setListeningRequested(base, false) }
        clearNotifications()
    }

    @Test
    fun `ready leaves listening alone when it was not requested`() {
        Settings.setListeningRequested(base, false)
        fake.granted = true
        service.onReady()
        assertTrue(fake.started.isEmpty())
        assertTrue(activeNotifications().isEmpty())
    }

    @Test
    fun `ready does not start the service without microphone permission`() {
        Settings.setListeningRequested(base, true)
        fake.granted = false
        service.onReady()
        assertTrue(fake.started.isEmpty())
        assertTrue(activeNotifications().isEmpty())
    }

    @Test
    fun `ready starts the wake word service when requested and allowed`() {
        Settings.setListeningRequested(base, true)
        fake.granted = true
        service.onReady()
        assertEquals(1, fake.started.size)
        val component = fake.started.single().component
        assertEquals(
            ComponentName(base.packageName, WakeWordService::class.java.name),
            component,
        )
        assertTrue(activeNotifications().isEmpty())
    }

    @Test
    fun `a denied start posts the stopped notice`() {
        Settings.setListeningRequested(base, true)
        fake.granted = true
        fake.throwOnStart = true
        try {
            service.onReady()
            assertTrue(fake.started.isEmpty())
            val active = activeNotifications()
            assertTrue("no se publico el aviso de parada", active.isNotEmpty())
            val text = active.first().notification.extras
                .getCharSequence("android.text")?.toString()
            assertEquals(base.getString(R.string.notification_stopped), text)
        } finally {
            clearNotifications()
        }
    }

    @Test
    fun `a failed stopped notice is contained by ready`() {
        Settings.setListeningRequested(base, true)
        fake.granted = true
        fake.throwOnStart = true
        fake.failNotification = true
        fake.notificationAttempts = 0
        service.onReady()
        assertTrue(fake.started.isEmpty())
        assertEquals(1, fake.notificationAttempts)
    }

    @Test
    fun `keyguard launch runs the injected session request`() {
        var shown = 0
        var actionFlags = -1
        var actionArgs: Bundle? = null
        val injected = AssistantVoiceInteractionService()
        injected.attachContextForTest(fake)
        injected.sessionAction = { args, flags ->
            shown += 1
            actionArgs = args
            actionFlags = flags
        }
        injected.onLaunchVoiceAssistFromKeyguard()
        assertEquals(1, shown)
        assertEquals(0, actionFlags)
        assertNotNull(actionArgs)
        assertTrue(actionArgs!!.isEmpty)
    }

    @Test
    fun `keyguard launch swallows a failing session request`() {
        var attempted = false
        val failing = AssistantVoiceInteractionService()
        failing.attachContextForTest(fake)
        failing.sessionAction = { _, _ ->
            attempted = true
            throw IllegalStateException("no session bound")
        }
        failing.onLaunchVoiceAssistFromKeyguard()
        assertTrue(attempted)
    }

    @Test
    fun `default keyguard launch without a session does not start a service`() {
        val plain = AssistantVoiceInteractionService()
        plain.attachContextForTest(fake)
        plain.onLaunchVoiceAssistFromKeyguard()
        assertFalse(fake.started.isNotEmpty())
    }


    private class FakeContext(base: Context) : ContextWrapper(base) {
        var granted = true
        var throwOnStart = false
        var failNotification = false
        var notificationAttempts = 0
        val started = mutableListOf<Intent>()

        override fun getApplicationContext(): Context = baseContext.applicationContext

        override fun checkSelfPermission(permission: String): Int =
            if (granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED

        override fun startForegroundService(service: Intent): ComponentName? {
            if (throwOnStart) throw RuntimeException("foreground start denied")
            started += service
            return null
        }

        override fun getSystemService(name: String): Any? {
            if (name == NOTIFICATION_SERVICE) {
                notificationAttempts += 1
                if (failNotification) {
                    throw RuntimeException("notification service unavailable")
                }
            }
            return super.getSystemService(name)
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
