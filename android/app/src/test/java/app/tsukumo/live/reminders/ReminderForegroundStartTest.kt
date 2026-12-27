package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderForegroundStartTest {
    @Test
    fun `foreground promotion tries fallbacks and reports every failure`() {
        val events = mutableListOf<String>()
        assertTrue(
            ReminderForegroundStart.promote(
                build = { "rich" },
                buildFallback = { "plain" },
                start = { events += "start:$it" },
            ),
        )
        assertEquals(listOf("start:rich"), events)

        events.clear()
        assertTrue(
            ReminderForegroundStart.promote(
                build = { throw IllegalStateException("rich failed") },
                buildFallback = { "plain" },
                start = { events += "start:$it" },
                onFallback = { events += "fallback" },
                onError = { events += "error:${it.message}" },
            ),
        )
        assertEquals(listOf("error:rich failed", "start:plain", "fallback"), events)

        events.clear()
        assertFalse(
            ReminderForegroundStart.promote(
                build = { throw IllegalStateException("rich") },
                buildFallback = { throw IllegalStateException("plain") },
                start = { events += "never" },
                onError = { events += "error:${it.message}" },
            ),
        )
        assertEquals(listOf("error:rich", "error:plain"), events)

        events.clear()
        assertFalse(
            ReminderForegroundStart.promote(
                build = { "rich" },
                buildFallback = { "plain" },
                start = { throw SecurityException("denied") },
                onError = { events += "error:${it.message}" },
            ),
        )
        assertEquals(listOf("error:denied"), events)

        events.clear()
        assertFalse(
            ReminderForegroundStart.promote(
                build = { throw IllegalStateException("rich") },
                buildFallback = { "plain" },
                start = { throw SecurityException("denied") },
                onFallback = { events += "fallback" },
                onError = { events += "error:${it.message}" },
            ),
        )
        assertEquals(listOf("error:rich", "error:denied"), events)
    }
}
