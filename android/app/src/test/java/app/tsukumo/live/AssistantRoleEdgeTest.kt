package app.tsukumo.live

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantRoleEdgeTest {
    private val ours = "app.tsukumo.live"

    @Test
    fun `the fallback setting trims the package around the slash`() {
        assertTrue(
            AssistantRole.isThisApp(
                roleAvailable = false,
                roleHeld = false,
                voiceInteractionSetting = "  $ours /$ours.AssistantVoiceInteractionService  ",
                packageName = ours,
            ),
        )
        assertFalse(
            AssistantRole.isThisApp(
                roleAvailable = false,
                roleHeld = false,
                voiceInteractionSetting = "$ours/",
                packageName = "otro.paquete",
            ),
        )
        assertFalse(
            AssistantRole.isThisApp(
                roleAvailable = false,
                roleHeld = false,
                voiceInteractionSetting = "/servicio",
                packageName = ours,
            ),
        )
        assertFalse(
            AssistantRole.isThisApp(
                roleAvailable = false,
                roleHeld = false,
                voiceInteractionSetting = ours,
                packageName = "otro.paquete",
            ),
        )
    }
}
