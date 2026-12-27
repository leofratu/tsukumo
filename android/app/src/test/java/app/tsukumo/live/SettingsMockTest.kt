package app.tsukumo.live

import android.content.Context
import android.content.SharedPreferences
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.core.CoreVoice
import app.tsukumo.live.core.coreVoice
import app.tsukumo.live.core.setCoreVoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito

class SettingsMockTest {
    private class FakePrefs(initial: Map<String, Any?> = emptyMap()) : SharedPreferences {
        val values = LinkedHashMap<String, Any?>(initial)
        var commitResult = true
        var commits = 0
        var applies = 0

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(values)
        override fun getString(key: String, defValue: String?): String? =
            if (values.containsKey(key)) values[key] as? String ?: defValue else defValue
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            if (values.containsKey(key)) {
                @Suppress("UNCHECKED_CAST")
                values[key] as? MutableSet<String> ?: defValues
            } else {
                defValues
            }
        override fun getInt(key: String, defValue: Int): Int =
            if (values.containsKey(key)) values[key] as? Int ?: defValue else defValue
        override fun getLong(key: String, defValue: Long): Long =
            if (values.containsKey(key)) values[key] as? Long ?: defValue else defValue
        override fun getFloat(key: String, defValue: Float): Float =
            if (values.containsKey(key)) values[key] as? Float ?: defValue else defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean =
            if (values.containsKey(key)) values[key] as? Boolean ?: defValue else defValue
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removed = LinkedHashSet<String>()
            private var cleared = false
            override fun putString(key: String, value: String?): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor =
                apply { pending[key] = values }
            override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { pending[key] = value }
            override fun remove(key: String): SharedPreferences.Editor = apply { removed.add(key) }
            override fun clear(): SharedPreferences.Editor = apply { cleared = true }
            override fun commit(): Boolean {
                commits++
                if (cleared) values.clear()
                removed.forEach { values.remove(it) }
                values.putAll(pending)
                return commitResult
            }
            override fun apply() {
                applies++
                if (cleared) values.clear()
                removed.forEach { values.remove(it) }
                values.putAll(pending)
            }
        }
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
    }

    private fun mockContext(
        protectedPrefs: SharedPreferences,
        legacyPrefs: SharedPreferences? = null,
        alreadyProtected: Boolean = false,
        nullApplication: Boolean = false,
        legacyError: RuntimeException? = null,
    ): Context {
        val app = Mockito.mock(Context::class.java)
        val protectedContext = if (alreadyProtected || nullApplication) app else Mockito.mock(Context::class.java)
        Mockito.`when`(app.applicationContext).thenReturn(if (nullApplication) null else app)
        Mockito.`when`(app.isDeviceProtectedStorage).thenReturn(alreadyProtected)
        Mockito.`when`(app.createDeviceProtectedStorageContext()).thenReturn(protectedContext)
        Mockito.`when`(protectedContext.getSharedPreferences(eq(Settings.PREFS), eq(Context.MODE_PRIVATE)))
            .thenReturn(protectedPrefs)
        if (legacyError != null) {
            Mockito.`when`(app.getSharedPreferences(eq(Settings.PREFS), eq(Context.MODE_PRIVATE)))
                .thenThrow(legacyError)
        } else if (legacyPrefs != null) {
            Mockito.`when`(app.getSharedPreferences(eq(Settings.PREFS), eq(Context.MODE_PRIVATE)))
                .thenReturn(legacyPrefs)
        }
        return app
    }

    private fun readyPrefs(initial: Map<String, Any?> = emptyMap()): FakePrefs =
        FakePrefs(initial + (Settings.KEY_DEVICE_PROTECTED_MIGRATED to true))

    @Test
    fun `migration copies every value type once and keeps existing protected keys`() {
        val legacy = FakePrefs(
            mapOf(
                "bool" to true,
                "int" to 7,
                "long" to 99L,
                "float" to 0.5f,
                "string" to "valor",
                "set" to mutableSetOf("a", "b"),
                "kept" to "viejo",
                "ignored" to 3.14,
                Settings.KEY_DEVICE_PROTECTED_MIGRATED to true,
            ),
        )
        val protected = FakePrefs(mapOf("kept" to "nuevo"))
        val context = mockContext(protected, legacy)

        val result = Settings.prefs(context)

        assertTrue(result === protected)
        assertEquals(true, result.getBoolean("bool", false))
        assertEquals(7, result.getInt("int", 0))
        assertEquals(99L, result.getLong("long", 0L))
        assertEquals(0.5f, result.getFloat("float", 0f), 0.0001f)
        assertEquals("valor", result.getString("string", null))
        assertEquals(setOf("a", "b"), result.getStringSet("set", null))
        assertEquals("nuevo", result.getString("kept", null))
        assertTrue(result.getBoolean(Settings.KEY_DEVICE_PROTECTED_MIGRATED, false))
    }

    @Test
    fun `migration does nothing once the marker is present`() {
        val legacy = Mockito.mock(SharedPreferences::class.java)
        val protected = FakePrefs(mapOf(Settings.KEY_DEVICE_PROTECTED_MIGRATED to true))
        val context = mockContext(protected, legacy)

        assertTrue(Settings.prefs(context) === protected)
        Mockito.verify(legacy, Mockito.never()).all
    }

    @Test
    fun `locked credential storage leaves migration for after unlock`() {
        for (error in listOf(
            UnsupportedOperationException("bloqueado"),
            IllegalStateException("bloqueado"),
        )) {
            val protected = FakePrefs()
            val context = mockContext(protected, legacyError = error)

            assertTrue(Settings.prefs(context) === protected)
            assertFalse(protected.getBoolean(Settings.KEY_DEVICE_PROTECTED_MIGRATED, false))
        }
    }

    @Test
    fun `a device protected context never reads the credential store`() {
        val protected = FakePrefs()
        val context = mockContext(protected, alreadyProtected = true)
        Mockito.`when`(context.filesDir).thenReturn(java.io.File("protegido"))

        assertTrue(Settings.prefs(context) === protected)
        assertFalse(protected.getBoolean(Settings.KEY_DEVICE_PROTECTED_MIGRATED, false))
        assertTrue(Settings.deviceProtectedContext(context) === context)
        assertTrue(Settings.deviceProtectedFilesDir(context) === context.filesDir)
    }

    @Test
    fun `a null application context falls back to the context itself`() {
        val protected = readyPrefs()
        val context = mockContext(protected, nullApplication = true)

        assertTrue(Settings.prefs(context) === protected)
        assertTrue(Settings.deviceProtectedContext(context) === context)
    }

    @Test
    fun `device protected context is created when needed`() {
        val protected = readyPrefs()
        val app = Mockito.mock(Context::class.java)
        val deviceProtected = Mockito.mock(Context::class.java)
        Mockito.`when`(app.applicationContext).thenReturn(app)
        Mockito.`when`(app.isDeviceProtectedStorage).thenReturn(false)
        Mockito.`when`(app.createDeviceProtectedStorageContext()).thenReturn(deviceProtected)
        Mockito.`when`(deviceProtected.getSharedPreferences(Settings.PREFS, Context.MODE_PRIVATE))
            .thenReturn(protected)
        Mockito.`when`(deviceProtected.filesDir).thenReturn(java.io.File("protegido"))
        Mockito.`when`(app.filesDir).thenReturn(java.io.File("normal"))

        assertEquals(java.io.File("protegido"), Settings.deviceProtectedFilesDir(app))
        assertTrue(Settings.prefs(app) === protected)
    }

    @Test
    fun `threshold reads the current model key and drops the legacy one`() {
        val prefs = readyPrefs(
            mapOf(
                Settings.KEY_THRESHOLD to 0.93f,
                Settings.LEGACY_THRESHOLD_KEY to 0.8f,
            ),
        )
        val context = mockContext(prefs)

        assertEquals(0.93f, Settings.threshold(context), 0.0001f)
        assertFalse(prefs.contains(Settings.LEGACY_THRESHOLD_KEY))
        assertEquals(0.93f, prefs.getFloat(Settings.KEY_THRESHOLD, 0f), 0.0001f)
    }

    @Test
    fun `threshold falls back to the default when the model key is absent`() {
        val prefs = readyPrefs(mapOf(Settings.LEGACY_THRESHOLD_KEY to 0.8f))
        val context = mockContext(prefs)

        assertEquals(Settings.DEFAULT_THRESHOLD, Settings.threshold(context), 0.0001f)
        assertFalse(prefs.contains(Settings.LEGACY_THRESHOLD_KEY))

        val onlyCurrent = readyPrefs(mapOf(Settings.KEY_THRESHOLD to 0.9f))
        assertEquals(0.9f, Settings.threshold(mockContext(onlyCurrent)), 0.0001f)
    }

    @Test
    fun `set threshold clamps out of range values and removes the legacy key`() {
        val prefs = readyPrefs(mapOf(Settings.LEGACY_THRESHOLD_KEY to 0.5f))
        val context = mockContext(prefs)

        Settings.setThreshold(context, 0.0001f)
        assertEquals(0.05f, prefs.getFloat(Settings.KEY_THRESHOLD, 0f), 0.0001f)
        assertFalse(prefs.contains(Settings.LEGACY_THRESHOLD_KEY))

        Settings.setThreshold(context, 1.5f)
        assertEquals(0.999f, prefs.getFloat(Settings.KEY_THRESHOLD, 0f), 0.0001f)

        prefs.values[Settings.LEGACY_THRESHOLD_KEY] = 0.4f
        Settings.setThreshold(context, 0.75f)
        assertEquals(0.75f, prefs.getFloat(Settings.KEY_THRESHOLD, 0f), 0.0001f)
        assertFalse(prefs.contains(Settings.LEGACY_THRESHOLD_KEY))
    }

    @Test
    fun `simple settings keep defaults and persist new values`() {
        val prefs = readyPrefs()
        val context = mockContext(prefs)

        assertEquals(Settings.DEFAULT_WINDOW, Settings.windowSize(context))
        prefs.values[Settings.KEY_WINDOW] = 9
        assertEquals(9, Settings.windowSize(context))

        assertFalse(Settings.listeningRequested(context))
        Settings.setListeningRequested(context, true)
        assertTrue(Settings.listeningRequested(context))
        Settings.setListeningRequested(context, false)
        assertFalse(Settings.listeningRequested(context))
        assertEquals("escuchar pedido debe persistir con commit", 2, prefs.commits)
        assertEquals(0, prefs.applies)

        assertEquals(0, Settings.restartAttempt(context))
        Settings.setRestartAttempt(context, 3)
        assertEquals(3, Settings.restartAttempt(context))

        assertEquals(0, Settings.count(context))
        assertEquals(1, Settings.incrementCount(context))
        assertEquals(2, Settings.incrementCount(context))
        Settings.resetCount(context)
        assertEquals(0, Settings.count(context))
    }

    @Test
    fun `debug switches persist and obey the build flag`() {
        val prefs = readyPrefs()
        val context = mockContext(prefs)

        assertFalse(Settings.webrtcStubEnabled(context))
        Settings.setWebrtcStubEnabled(context, true)
        assertEquals(true, prefs.values[Settings.KEY_WEBRTC_STUB_ENABLED])
        assertEquals(BuildConfig.DEBUG, Settings.webrtcStubEnabled(context))
        Settings.setWebrtcStubEnabled(context, false)
        assertEquals(false, prefs.values[Settings.KEY_WEBRTC_STUB_ENABLED])
        assertFalse(Settings.webrtcStubEnabled(context))

        assertEquals(
            Settings.DEFAULT_NEAR_MISS_CLIPS_ENABLED,
            prefs.values[Settings.KEY_NEAR_MISS_CLIPS_ENABLED] ?: Settings.DEFAULT_NEAR_MISS_CLIPS_ENABLED,
        )
        assertEquals(BuildConfig.DEBUG, Settings.nearMissClipsEnabled(context))
        Settings.setNearMissClipsEnabled(context, false)
        assertEquals(false, prefs.values[Settings.KEY_NEAR_MISS_CLIPS_ENABLED])
        assertFalse(Settings.nearMissClipsEnabled(context))
        Settings.setNearMissClipsEnabled(context, true)
        assertEquals(true, prefs.values[Settings.KEY_NEAR_MISS_CLIPS_ENABLED])
        assertEquals(BuildConfig.DEBUG, Settings.nearMissClipsEnabled(context))
        assertTrue(Settings.resolveWebrtcStubEnabled(isDebugBuild = true, storedEnabled = true))
        assertFalse(Settings.resolveWebrtcStubEnabled(isDebugBuild = true, storedEnabled = false))
        assertFalse(Settings.resolveWebrtcStubEnabled(isDebugBuild = false, storedEnabled = true))
        assertFalse(Settings.resolveWebrtcStubEnabled(isDebugBuild = false, storedEnabled = false))
        assertTrue(Settings.resolveNearMissClipsEnabled(isDebugBuild = true, storedEnabled = true))
        assertFalse(Settings.resolveNearMissClipsEnabled(isDebugBuild = true, storedEnabled = false))
        assertFalse(Settings.resolveNearMissClipsEnabled(isDebugBuild = false, storedEnabled = true))
        assertFalse(Settings.resolveNearMissClipsEnabled(isDebugBuild = false, storedEnabled = false))
        assertEquals("threshold_${BuildConfig.WAKE_MODEL}", Settings.KEY_THRESHOLD)
    }

    @Test
    fun `stub URL trims, ignores blank values and falls back to the default`() {
        val prefs = readyPrefs()
        val context = mockContext(prefs)

        assertEquals(Settings.DEFAULT_WEBRTC_STUB_URL, Settings.webrtcStubUrl(context))
        Settings.setWebrtcStubUrl(context, "  http://127.0.0.1:9999  ")
        assertEquals("http://127.0.0.1:9999", Settings.webrtcStubUrl(context))
        prefs.values[Settings.KEY_WEBRTC_STUB_URL] = "   "
        assertEquals(Settings.DEFAULT_WEBRTC_STUB_URL, Settings.webrtcStubUrl(context))
        prefs.values[Settings.KEY_WEBRTC_STUB_URL] = ""
        assertEquals(Settings.DEFAULT_WEBRTC_STUB_URL, Settings.webrtcStubUrl(context))
    }

    @Test
    fun `a null stored stub URL falls back to the default`() {
        val prefs = Mockito.mock(SharedPreferences::class.java)
        Mockito.`when`(prefs.getBoolean(Settings.KEY_DEVICE_PROTECTED_MIGRATED, false)).thenReturn(true)
        Mockito.`when`(prefs.getString(Settings.KEY_WEBRTC_STUB_URL, Settings.DEFAULT_WEBRTC_STUB_URL))
            .thenReturn(null)
        val context = mockContext(prefs)

        assertEquals(Settings.DEFAULT_WEBRTC_STUB_URL, Settings.webrtcStubUrl(context))
    }

    @Test
    fun `call volume mark defaults to false and persists with commit`() {
        val prefs = readyPrefs()
        val context = mockContext(prefs)

        assertFalse(Settings.callVolumeAppliedOnce(context))
        assertTrue(Settings.setCallVolumeAppliedOnce(context))
        assertTrue(Settings.callVolumeAppliedOnce(context))
        assertEquals(1, prefs.commits)
        assertEquals(0, prefs.applies)
    }

    @Test
    fun `a failed commit reports false for the call volume mark`() {
        val prefs = readyPrefs()
        prefs.commitResult = false
        val context = mockContext(prefs)

        assertFalse(Settings.setCallVolumeAppliedOnce(context))
    }

    @Test
    fun `the voice is Gemini until Core says otherwise and the old selector is ignored`() {
        val prefs = readyPrefs(mapOf("live_provider" to "openai"))
        val context = mockContext(prefs)
        assertEquals(CoreVoice.LEGACY, Settings.coreVoice(context))
    }

    @Test
    fun `the voice Core sent is kept until Core says another`() {
        val context = mockContext(readyPrefs())
        Settings.setCoreVoice(context, CoreVoice("acme", "openai", "zz"))
        assertEquals("zz", Settings.coreVoice(context).idioma)
        Settings.setCoreVoice(context, CoreVoice("acme", "openai"))
        assertEquals(CoreVoice("acme", "openai"), Settings.coreVoice(context))
        Settings.setCoreVoice(context, CoreVoice.LEGACY)
        assertEquals(CoreVoice.LEGACY, Settings.coreVoice(context))
    }

    @Test
    fun `an updated tablet finds the voice under the keys it was saved with`() {
        val saved = mapOf("core_provider" to "acme", "core_dialect" to "openai", "core_idioma" to "zz")
        assertEquals(
            CoreVoice("acme", "openai", "zz"),
            Settings.coreVoice(mockContext(readyPrefs(saved))),
        )
        val prefs = readyPrefs()
        Settings.setCoreVoice(mockContext(prefs), CoreVoice("acme", "openai", "zz"))
        assertEquals(saved, prefs.values.filterKeys { it.startsWith("core_") })
    }

    @Test
    fun `the preference file and its keys keep their names`() {
        assertEquals("assistant_prefs", Settings.PREFS)
        assertEquals(
            listOf(
                "threshold", "threshold_${BuildConfig.WAKE_MODEL}", "detection_count", "sliding_window",
                "listening_requested", "dev_webrtc_stub_enabled", "dev_webrtc_stub_url",
                "dev_near_miss_clips_enabled", "device_protected_migrated", "restart_attempt",
                "dev_recording_enabled", "call_volume_applied_once",
            ),
            listOf(
                Settings.LEGACY_THRESHOLD_KEY, Settings.KEY_THRESHOLD, Settings.KEY_COUNT, Settings.KEY_WINDOW,
                Settings.KEY_LISTENING_REQUESTED, Settings.KEY_WEBRTC_STUB_ENABLED, Settings.KEY_WEBRTC_STUB_URL,
                Settings.KEY_NEAR_MISS_CLIPS_ENABLED, Settings.KEY_DEVICE_PROTECTED_MIGRATED,
                Settings.KEY_RESTART_ATTEMPT, Settings.KEY_RECORDING_ENABLED, Settings.KEY_CALL_VOLUME_APPLIED_ONCE,
            ),
        )
    }

    @Test
    fun `load threshold keeps the stored model value and legacy flag`() {
        val resolved = Settings.loadThreshold(modelValue = 0.91f, legacyPresent = true)
        assertEquals(0.91f, resolved.value, 0.0001f)
        assertTrue(resolved.removeLegacyKey)
        val custom = Settings.loadThreshold(modelValue = null, legacyPresent = false, defaultThreshold = 0.5f)
        assertEquals(0.5f, custom.value, 0.0001f)
        assertFalse(custom.removeLegacyKey)
    }
}
