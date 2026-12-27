package app.tsukumo.live

import app.tsukumo.live.reminders.ReminderAlertServiceLogic
import org.junit.Assert.assertEquals
import org.junit.Test

class NotificationIdsTest {
    @Test
    fun `los identificadores fijos de notificacion son distintos entre si`() {
        val ids = listOf(
            WakeTray.LISTENING_ID,
            WakeTray.STOPPED_ID,
            ReminderAlertServiceLogic.DISCREET_NOTIFICATION_ID,
        )
        assertEquals("identificadores repetidos: $ids", ids.size, ids.toSet().size)
    }
}
