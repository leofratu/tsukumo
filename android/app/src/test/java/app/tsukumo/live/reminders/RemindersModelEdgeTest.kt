package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RemindersModelEdgeTest {
    @Test
    fun `type and status parse every api value and unknown input`() {
        assertEquals(ReminderType.RECORDATORIO, ReminderType.fromApi(" Recordatorio "))
        assertEquals(ReminderType.ALARMA, ReminderType.fromApi("ALARMA"))
        assertEquals(ReminderType.TEMPORIZADOR, ReminderType.fromApi("temporizador"))
        assertNull(ReminderType.fromApi(null))
        assertNull(ReminderType.fromApi("otro"))
        assertEquals(ReminderStatus.PENDIENTE, ReminderStatus.fromApi(" pendiente "))
        assertEquals(ReminderStatus.SONANDO, ReminderStatus.fromApi("SONANDO"))
        assertEquals(ReminderStatus.VENCIDO, ReminderStatus.fromApi("vencido"))
        assertNull(ReminderStatus.fromApi(null))
        assertNull(ReminderStatus.fromApi("otro"))
    }

    @Test
    fun `reminder key parse validates the colon and the positive expiry`() {
        assertEquals(ReminderKey("a:b", 12L), ReminderKey.parse("a:b:12"))
        assertNull(ReminderKey.parse("sin-dos-puntos"))
        assertNull(ReminderKey.parse(":12"))
        assertNull(ReminderKey.parse("abc:"))
        assertNull(ReminderKey.parse("abc:xx"))
        assertNull(ReminderKey.parse("abc:0"))
        assertNull(ReminderKey.parse("abc:-4"))
    }
}
