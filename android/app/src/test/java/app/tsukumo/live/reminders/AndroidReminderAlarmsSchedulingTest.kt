package app.tsukumo.live.reminders

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.net.Uri
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito

class AndroidReminderAlarmsSchedulingTest {
    private val statics = mutableListOf<org.mockito.MockedStatic<*>>()
    private val constructions = mutableListOf<org.mockito.MockedConstruction<*>>()

    @After
    fun restore() {
        constructions.forEach { it.close() }
        constructions.clear()
        statics.forEach { it.close() }
        statics.clear()
    }

    private class Harness(
        val alarms: AndroidReminderAlarms,
        val context: Context,
        val manager: AlarmManager,
        val pending: PendingIntent,
    )

    private fun verification(block: () -> Unit) = object : org.mockito.MockedStatic.Verification {
        override fun apply() = block()
    }

    private fun harness(
        pendingExists: Boolean = true,
        appContextSelf: Boolean = true,
    ): Harness {
        val manager = Mockito.mock(AlarmManager::class.java)
        val context = Mockito.mock(Context::class.java)
        Mockito.`when`(context.applicationContext).thenReturn(if (appContextSelf) context else null)
        Mockito.`when`(context.getSystemService(Context.ALARM_SERVICE)).thenReturn(manager)
        val pending = Mockito.mock(PendingIntent::class.java)
        val pendingStatic = Mockito.mockStatic(PendingIntent::class.java)
        pendingStatic.`when`<PendingIntent>(verification {
            PendingIntent.getBroadcast(
                any(Context::class.java),
                anyInt(),
                any(android.content.Intent::class.java),
                anyInt(),
            )
        }).thenReturn(if (pendingExists) pending else null)
        statics += pendingStatic
        val intentConstruction = Mockito.mockConstruction(android.content.Intent::class.java) { mock, _ ->
            Mockito.`when`(mock.setAction(anyString())).thenAnswer { mock }
            Mockito.`when`(mock.setData(any(Uri::class.java))).thenAnswer { mock }
            Mockito.`when`(mock.putExtra(anyString(), anyString())).thenAnswer { mock }
            Mockito.`when`(mock.putExtra(anyString(), anyLong())).thenAnswer { mock }
        }
        constructions += intentConstruction
        val uriStatic = Mockito.mockStatic(Uri::class.java)
        uriStatic.`when`<Uri>(verification { Uri.parse(anyString()) }).thenReturn(Mockito.mock(Uri::class.java))
        statics += uriStatic
        return Harness(AndroidReminderAlarms(context), context, manager, pending)
    }

    @Test
    fun `schedules an exact alarm and falls back to the context when applicationContext is null`() {
        val h = harness(appContextSelf = false)
        h.alarms.schedule(ReminderKey("a", 10), 123_456L)
        Mockito.verify(h.manager).setExactAndAllowWhileIdle(
            Mockito.eq(AlarmManager.RTC_WAKEUP),
            Mockito.eq(123_456L),
            Mockito.eq(h.pending),
        )
        Mockito.verify(h.manager, Mockito.never()).setAndAllowWhileIdle(anyInt(), anyLong(), any())
    }

    @Test
    fun `schedules an exact alarm using the application context when available`() {
        val h = harness(appContextSelf = true)
        h.alarms.schedule(ReminderKey("b", 20), 777L)
        Mockito.verify(h.manager).setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, 777L, h.pending)
    }

    @Test
    fun `a runtime failure while scheduling is swallowed after attempting the call`() {
        val h = harness()
        Mockito.doThrow(RuntimeException("alarma")).`when`(h.manager)
            .setExactAndAllowWhileIdle(anyInt(), anyLong(), any())
        h.alarms.schedule(ReminderKey("a", 1), 10L)
        Mockito.verify(h.manager).setExactAndAllowWhileIdle(
            Mockito.eq(AlarmManager.RTC_WAKEUP),
            Mockito.eq(10L),
            Mockito.eq(h.pending),
        )
    }

    @Test
    fun `cancel cancels and releases an existing pending intent`() {
        val h = harness(pendingExists = true)
        h.alarms.cancel(ReminderKey("a", 10))
        Mockito.verify(h.manager).cancel(h.pending)
        Mockito.verify(h.pending).cancel()
    }

    @Test
    fun `cancel with a missing pending intent does nothing and hasScheduled reports false`() {
        val h = harness(pendingExists = false)
        h.alarms.cancel(ReminderKey("a", 10))
        Mockito.verify(h.manager, Mockito.never()).cancel(Mockito.any(PendingIntent::class.java))
        assertFalse(h.alarms.hasScheduled(ReminderKey("a", 10)))
    }

    @Test
    fun `cancel tolerates failing manager and pending intent calls`() {
        val h = harness(pendingExists = true)
        Mockito.doThrow(RuntimeException("manager")).`when`(h.manager).cancel(Mockito.any(PendingIntent::class.java))
        Mockito.doThrow(RuntimeException("pending")).`when`(h.pending).cancel()
        h.alarms.cancel(ReminderKey("a", 10))
        Mockito.verify(h.manager).cancel(h.pending)
        Mockito.verify(h.pending).cancel()
    }

    @Test
    fun `hasScheduled reports whether a pending intent exists`() {
        val present = harness(pendingExists = true)
        assertTrue(present.alarms.hasScheduled(ReminderKey("a", 10)))
    }
}
