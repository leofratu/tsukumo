package app.tsukumo.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MainActivityAssistantJvmTest {
    private val voice = MainActivityJvmHarness.PACKAGE + "/" +
        MainActivityJvmHarness.PACKAGE + ".AssistantVoiceInteractionService"

    @Test
    fun `missing role manager reports unavailable and opens the default app screen`() {
        MainActivityJvmHarness().use { h ->
            h.rolePresent = false
            h.launch()

            assertTrue(h.hasText(h.string(R.string.assistant_status_unavailable)))

            h.clickButton(h.string(R.string.assistant_button))
            assertEquals(1, h.startedActivities.size)
        }
    }

    @Test
    fun `available role not held reports missing and opens the default app screen`() {
        MainActivityJvmHarness().use { h ->
            h.rolePresent = true
            h.roleAvailable = true
            h.roleHeld = false
            h.secureVoiceSetting = voice
            h.launch()

            assertTrue(h.hasText(h.string(R.string.assistant_status_missing)))

            h.clickButton(h.string(R.string.assistant_button))
            assertEquals(1, h.startedActivities.size)
        }
    }

    @Test
    fun `held role reports held and the assistant button opens no screen`() {
        MainActivityJvmHarness().use { h ->
            h.rolePresent = true
            h.roleAvailable = true
            h.roleHeld = true
            h.launch()

            assertTrue(h.hasText(h.string(R.string.assistant_status_held)))

            h.clickButton(h.string(R.string.assistant_button))
            assertTrue("con el rol asignado no se abre ninguna pantalla", h.startedActivities.isEmpty())
        }
    }

    @Test
    fun `unavailable role falls back to the secure setting naming this package`() {
        MainActivityJvmHarness().use { h ->
            h.rolePresent = true
            h.roleAvailable = false
            h.roleHeld = false
            h.secureVoiceSetting = voice
            h.launch()

            assertTrue(h.hasText(h.string(R.string.assistant_status_held)))

            h.clickButton(h.string(R.string.assistant_button))
            assertEquals(1, h.startedActivities.size)
        }
    }

    @Test
    fun `unavailable role with another holder or a failing secure setting reports unavailable`() {
        MainActivityJvmHarness().use { h ->
            h.rolePresent = true
            h.roleAvailable = false
            h.roleHeld = false
            h.secureVoiceSetting = "com.other/com.other.VoiceService"
            h.launch()

            assertTrue(h.hasText(h.string(R.string.assistant_status_unavailable)))
        }

        MainActivityJvmHarness().use { h ->
            h.rolePresent = true
            h.roleAvailable = false
            h.roleHeld = false
            h.secureThrows = SecurityException("hidden setting")
            h.launch()

            assertTrue(h.hasText(h.string(R.string.assistant_status_unavailable)))
        }
    }
}
