package app.tsukumo.live.ajustes

import android.content.Context
import android.content.SharedPreferences
import app.tsukumo.live.BuildConfig

object Settings {
    const val PREFS = "assistant_prefs"
    /** Cutoff saved for the previous wake-word model. Removed on load. */
    const val LEGACY_THRESHOLD_KEY = "threshold"
    /**
     * Cutoff for the built wake-word model, one key per model. A float left under [LEGACY_THRESHOLD_KEY] belongs
     * to the old model and is ignored, so the manifest default applies.
     */
    const val KEY_THRESHOLD = "threshold_${BuildConfig.WAKE_MODEL}"
    const val KEY_COUNT = "detection_count"
    const val KEY_WINDOW = "sliding_window"
    /**
     * The user asked the wake-word service to run. The assistant service
     * reads this after reboot and unlock and starts the microphone service
     * from that context. Stop clears it, so a stop survives the next boot.
     */
    const val KEY_LISTENING_REQUESTED = "listening_requested"
    /**
     * Ajuste de desarrollo (apagado por defecto, solo efectivo en debug): al
     * detectar la palabra clave crea el PeerConnection y envia la oferta SDP
     * al stub local en [KEY_WEBRTC_STUB_URL].
     */
    const val KEY_WEBRTC_STUB_ENABLED = "dev_webrtc_stub_enabled"
    const val KEY_WEBRTC_STUB_URL = "dev_webrtc_stub_url"
    const val DEFAULT_WEBRTC_STUB_URL = "http://127.0.0.1:8765"
    /**
     * Clips de casi activaciones. Solo existen en depuración y el interruptor
     * viene encendido: sirven para reentrenar la detección. Nunca se suben.
     */
    const val KEY_NEAR_MISS_CLIPS_ENABLED = "dev_near_miss_clips_enabled"
    const val DEFAULT_NEAR_MISS_CLIPS_ENABLED = true
    /** Cutoff from the manifest of the built model. */
    const val DEFAULT_THRESHOLD = BuildConfig.WAKE_CUTOFF
    const val DEFAULT_WINDOW = BuildConfig.WAKE_WINDOW

    /** Marker written once the credential-protected copy has been copied over. */
    const val KEY_DEVICE_PROTECTED_MIGRATED = "device_protected_migrated"

    /**
     * Device-protected storage, the only one readable before the first unlock
     * after a reboot. The boot receiver and the wake-word service read the
     * cutoff, the window and the listening request from here, so they work
     * in Direct Boot. The credential-protected copy left by older versions is
     * copied over once, without dropping any key that already exists.
     */
    fun prefs(context: Context): SharedPreferences {
        val app = context.applicationContext ?: context
        val protectedPrefs = deviceProtectedContext(app)
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        migrateFromCredentialProtected(app, protectedPrefs)
        return protectedPrefs
    }

    /** Device-protected context: readable before the first unlock after a reboot. */
    fun deviceProtectedContext(context: Context): Context {
        val app = context.applicationContext ?: context
        return if (app.isDeviceProtectedStorage) app else app.createDeviceProtectedStorageContext()
    }

    /** Debug transcripts and reports live here so they also work while locked. */
    fun deviceProtectedFilesDir(context: Context): java.io.File =
        deviceProtectedContext(context).filesDir

    /**
     * Runs under the Settings lock: two threads reading the credential copy on
     * the first start after an update must not both migrate, or the second
     * commit could write over values saved after the first one.
     */
    @Synchronized
    private fun migrateFromCredentialProtected(
        appContext: Context,
        protectedPrefs: SharedPreferences,
    ) {
        if (protectedPrefs.getBoolean(KEY_DEVICE_PROTECTED_MIGRATED, false)) return
        // A device-protected context cannot reach the credential-protected
        // store; the application context handed in normally can.
        if (appContext.isDeviceProtectedStorage) return
        val legacy = try {
            appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        } catch (_: UnsupportedOperationException) {
            // Locked boot: the credential-protected store is not readable yet.
            // The next call after unlock migrates.
            return
        } catch (_: IllegalStateException) {
            return
        }
        val editor = protectedPrefs.edit()
        for ((key, value) in legacy.all) {
            if (key == KEY_DEVICE_PROTECTED_MIGRATED) continue
            if (protectedPrefs.contains(key)) continue
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is String -> editor.putString(key, value)
                is Set<*> -> {
                    @Suppress("UNCHECKED_CAST")
                    editor.putStringSet(key, value as Set<String>)
                }
            }
        }
        // commit: a reboot in the next moment must see a complete copy.
        editor.putBoolean(KEY_DEVICE_PROTECTED_MIGRATED, true).commit()
    }

    fun threshold(context: Context): Float {
        val store = prefs(context)
        val resolved = loadThreshold(
            modelValue = storedThreshold(store, KEY_THRESHOLD),
            legacyPresent = store.contains(LEGACY_THRESHOLD_KEY),
        )
        if (resolved.removeLegacyKey) {
            store.edit().remove(LEGACY_THRESHOLD_KEY).apply()
        }
        return resolved.value
    }

    fun setThreshold(context: Context, value: Float) {
        prefs(context).edit()
            .putFloat(KEY_THRESHOLD, value.coerceIn(0.05f, 0.999f))
            .remove(LEGACY_THRESHOLD_KEY)
            .apply()
    }

    /**
     * [modelValue] is the cutoff stored for the current model, or null when
     * that key is absent. A legacy value is never reused.
     */
    fun loadThreshold(
        modelValue: Float?,
        legacyPresent: Boolean,
        defaultThreshold: Float = DEFAULT_THRESHOLD,
    ): ThresholdLoad = ThresholdLoad(
        value = modelValue ?: defaultThreshold,
        removeLegacyKey = legacyPresent,
    )

    private fun storedThreshold(store: SharedPreferences, key: String): Float? =
        if (store.contains(key)) store.getFloat(key, DEFAULT_THRESHOLD) else null

    fun windowSize(context: Context): Int =
        prefs(context).getInt(KEY_WINDOW, DEFAULT_WINDOW)

    fun listeningRequested(context: Context): Boolean =
        prefs(context).getBoolean(KEY_LISTENING_REQUESTED, false)

    /**
     * [commit] rather than apply: a process death in the next moment, or a
     * reboot, has to observe the value already on disk.
     */
    fun setListeningRequested(context: Context, requested: Boolean) {
        prefs(context).edit().putBoolean(KEY_LISTENING_REQUESTED, requested).commit()
    }

    /**
     * Counts how many times the system has restarted the service after killing
     * it, so the next start can wait longer. Reset only after a session has
     * listened stably for a while (see `ListenRestart.STABLE_LISTENING_MS`).
     */
    const val KEY_RESTART_ATTEMPT = "restart_attempt"

    fun restartAttempt(context: Context): Int =
        prefs(context).getInt(KEY_RESTART_ATTEMPT, 0)

    fun setRestartAttempt(context: Context, attempt: Int) {
        prefs(context).edit().putInt(KEY_RESTART_ATTEMPT, attempt).apply()
    }

    fun webrtcStubEnabled(context: Context): Boolean =
        resolveWebrtcStubEnabled(
            isDebugBuild = BuildConfig.DEBUG,
            storedEnabled = prefs(context).getBoolean(KEY_WEBRTC_STUB_ENABLED, false),
        )

    fun setWebrtcStubEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_WEBRTC_STUB_ENABLED, enabled).apply()
    }

    fun webrtcStubUrl(context: Context): String =
        prefs(context).getString(KEY_WEBRTC_STUB_URL, DEFAULT_WEBRTC_STUB_URL)
            ?.trim()
            .takeUnless { it.isNullOrEmpty() }
            ?: DEFAULT_WEBRTC_STUB_URL

    fun setWebrtcStubUrl(context: Context, url: String) {
        prefs(context).edit().putString(KEY_WEBRTC_STUB_URL, url.trim()).apply()
    }

    /** En builds release nunca se activa el disparo al stub de desarrollo. */
    fun resolveWebrtcStubEnabled(isDebugBuild: Boolean, storedEnabled: Boolean): Boolean =
        isDebugBuild && storedEnabled

    fun nearMissClipsEnabled(context: Context): Boolean = resolveNearMissClipsEnabled(
        isDebugBuild = BuildConfig.DEBUG,
        storedEnabled = prefs(context).getBoolean(
            KEY_NEAR_MISS_CLIPS_ENABLED,
            DEFAULT_NEAR_MISS_CLIPS_ENABLED,
        ),
    )

    fun setNearMissClipsEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_NEAR_MISS_CLIPS_ENABLED, enabled).apply()
    }

    /** Solo en depuración: en release no se guarda ni un clip. */
    fun resolveNearMissClipsEnabled(isDebugBuild: Boolean, storedEnabled: Boolean): Boolean =
        isDebugBuild && storedEnabled

    /** Interruptor general de las grabaciones de audio: apagado hasta que se marque. */
    const val KEY_RECORDING_ENABLED = "dev_recording_enabled"

    fun recordingEnabled(context: Context): Boolean =
        BuildConfig.DEBUG && prefs(context).getBoolean(KEY_RECORDING_ENABLED, false)

    fun setRecordingEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_RECORDING_ENABLED, enabled).apply()
    }

    /**
     * El volumen de llamada ya se subio al 80 % una vez y se comprobo
     * releyendolo. Despues manda el dueno: la app no lo vuelve a subir.
     */
    const val KEY_CALL_VOLUME_APPLIED_ONCE = "call_volume_applied_once"

    fun callVolumeAppliedOnce(context: Context): Boolean =
        prefs(context).getBoolean(KEY_CALL_VOLUME_APPLIED_ONCE, false)

    /** commit: si la sesion muere justo despues, la marca ya quedo en disco. */
    fun setCallVolumeAppliedOnce(context: Context): Boolean =
        prefs(context).edit().putBoolean(KEY_CALL_VOLUME_APPLIED_ONCE, true).commit()

    fun count(context: Context): Int = prefs(context).getInt(KEY_COUNT, 0)

    @Synchronized
    fun incrementCount(context: Context): Int {
        val next = count(context) + 1
        prefs(context).edit().putInt(KEY_COUNT, next).apply()
        return next
    }

    @Synchronized
    fun resetCount(context: Context) {
        prefs(context).edit().putInt(KEY_COUNT, 0).apply()
    }
}

/** Result of reading the cutoff: which value to use, and whether to drop the old key. */
data class ThresholdLoad(
    val value: Float,
    val removeLegacyKey: Boolean,
)
