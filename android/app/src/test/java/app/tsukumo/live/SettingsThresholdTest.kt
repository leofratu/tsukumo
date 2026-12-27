package app.tsukumo.live

import app.tsukumo.live.ajustes.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SettingsThresholdTest {
    @Test
    fun `the cutoff key is the packaged model`() {
        assertEquals("threshold_${BuildConfig.WAKE_MODEL}", Settings.KEY_THRESHOLD)
        assertEquals(
            "threshold_" + File(WakeWordEngine.MODEL_ASSET).nameWithoutExtension,
            Settings.KEY_THRESHOLD,
        )
    }

    @Test
    fun `a cutoff saved for the old model is ignored`() {
        val resolved = Settings.loadThreshold(modelValue = null, legacyPresent = true)
        assertEquals(Settings.DEFAULT_THRESHOLD, resolved.value, 0.0001f)
        assertTrue(resolved.removeLegacyKey)
    }

    @Test
    fun `the current model keeps its own cutoff and still drops the old key`() {
        val resolved = Settings.loadThreshold(modelValue = 0.95f, legacyPresent = true)
        assertEquals(0.95f, resolved.value, 0.0001f)
        assertTrue(resolved.removeLegacyKey)
    }

    @Test
    fun `nothing is removed when the old key is already gone`() {
        val missing = Settings.loadThreshold(modelValue = null, legacyPresent = false)
        assertEquals(Settings.DEFAULT_THRESHOLD, missing.value, 0.0001f)
        assertFalse(missing.removeLegacyKey)

        val stored = Settings.loadThreshold(modelValue = 0.96f, legacyPresent = false)
        assertEquals(0.96f, stored.value, 0.0001f)
        assertFalse(stored.removeLegacyKey)
    }

    @Test
    fun `near miss clips are on by default and can be switched off`() {
        assertTrue(Settings.DEFAULT_NEAR_MISS_CLIPS_ENABLED)
        assertTrue(Settings.resolveNearMissClipsEnabled(isDebugBuild = true, storedEnabled = true))
        assertFalse(Settings.resolveNearMissClipsEnabled(isDebugBuild = true, storedEnabled = false))
        assertFalse(Settings.resolveNearMissClipsEnabled(isDebugBuild = false, storedEnabled = true))
    }
}
