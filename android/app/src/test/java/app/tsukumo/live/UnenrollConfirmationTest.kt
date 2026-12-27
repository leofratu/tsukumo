package app.tsukumo.live

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnenrollConfirmationTest {
    @Test
    fun `only opens with a real enrollment`() {
        assertTrue(UnenrollConfirmation.mayOpen(hasEnrollment = true, showing = false, working = false))
        assertFalse(UnenrollConfirmation.mayOpen(hasEnrollment = false, showing = false, working = false))
    }

    @Test
    fun `never opens twice or while unenrolling`() {
        assertFalse(UnenrollConfirmation.mayOpen(hasEnrollment = true, showing = true, working = false))
        assertFalse(UnenrollConfirmation.mayOpen(hasEnrollment = true, showing = false, working = true))
    }
}
