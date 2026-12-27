package app.tsukumo.live.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeviceTokenTest {
    @Test
    fun `device token accepts digits and rejects non-hex text`() {
        val digits = "0123456789".repeat(6) + "0123"
        assertEquals(digits, DeviceToken.normalize(digits))
        assertNull(DeviceToken.normalize("g" + "0".repeat(63)))
        assertNull(DeviceToken.normalize("0".repeat(65)))
    }

    @Test
    fun `device token rejects out of range characters around the hex ranges`() {
        assertNull(DeviceToken.normalize("/" + "0".repeat(63)))
        assertNull(DeviceToken.normalize("`" + "0".repeat(63)))
        assertNull(DeviceToken.normalize(":" + "0".repeat(63)))
        assertNull(DeviceToken.normalize("g" + "0".repeat(63)))
    }
}
