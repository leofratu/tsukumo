package app.tsukumo.live

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.core.AndroidTokenCipher
import app.tsukumo.live.core.KeystorePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyStore
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import android.security.keystore.KeyInfo

/**
 * Platform facts behind task 1.8. Compiles and installs with
 * `assembleDebugAndroidTest`; run it on the tablet when adb is free.
 */
@RunWith(AndroidJUnit4::class)
class DirectBootStorageDeviceTest {
    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun settingsLiveInDeviceProtectedStorageAndKeepTheOldValues() {
        val app = context.applicationContext!!
        val protectedContext = app.createDeviceProtectedStorageContext()
        val protectedPrefs = protectedContext.getSharedPreferences(
            Settings.PREFS,
            Context.MODE_PRIVATE,
        )
        val credentialPrefs = app.getSharedPreferences(Settings.PREFS, Context.MODE_PRIVATE)

        val key = "direct_boot_migration_probe"
        credentialPrefs.edit().putString(key, "viejo").commit()
        protectedPrefs.edit()
            .remove(key)
            .remove(Settings.KEY_DEVICE_PROTECTED_MIGRATED)
            .commit()

        val migrated = Settings.prefs(app)
        assertEquals("viejo", migrated.getString(key, null))
        assertTrue(migrated.getBoolean(Settings.KEY_DEVICE_PROTECTED_MIGRATED, false))
        assertEquals(protectedContext.filesDir, Settings.deviceProtectedFilesDir(app))
        assertNotEquals(app.filesDir, Settings.deviceProtectedFilesDir(app))

        credentialPrefs.edit().remove(key).commit()
        protectedPrefs.edit().remove(key).commit()
    }

    @Test
    fun theTokenKeyIsUsableWithoutUserAuthentication() {
        val protectedContext = context.applicationContext!!
            .createDeviceProtectedStorageContext()
        val cipher = AndroidTokenCipher(protectedContext, ALIAS)
        try {
            cipher.encrypt("ab".repeat(32).toByteArray(Charsets.UTF_8))

            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val key = keyStore.getKey(ALIAS, null) as SecretKey
            // AES is a symmetric key: KeyFactory does not know it, and the
            // AndroidKeyStore provider exposes it through SecretKeyFactory.
            val factory = SecretKeyFactory.getInstance(key.algorithm, "AndroidKeyStore")
            val info = factory.getKeySpec(key, KeyInfo::class.java) as KeyInfo
            assertFalse(info.isUserAuthenticationRequired)
            assertFalse(KeystorePolicy.UNLOCKED_DEVICE_REQUIRED)
        } finally {
            runCatching { cipher.deleteKey() }
        }
    }

    @Test
    fun bootReceiverAndServiceAreDirectBootAware() {
        val pm = context.packageManager
        val receiver = pm.getReceiverInfo(
            android.content.ComponentName(context, BootReceiver::class.java),
            PackageManager.GET_META_DATA,
        )
        assertTrue("BootReceiver", receiver.directBootAware)
        val service = pm.getServiceInfo(
            android.content.ComponentName(context, WakeWordService::class.java),
            PackageManager.GET_META_DATA,
        )
        assertTrue("WakeWordService", service.directBootAware)
        val assistant = pm.getServiceInfo(
            android.content.ComponentName(context, AssistantVoiceInteractionService::class.java),
            PackageManager.GET_META_DATA,
        )
        assertTrue("AssistantVoiceInteractionService", assistant.directBootAware)
        val session = pm.getServiceInfo(
            android.content.ComponentName(context, AssistantVoiceSessionService::class.java),
            PackageManager.GET_META_DATA,
        )
        assertTrue("AssistantVoiceSessionService", session.directBootAware)

        for (action in listOf(
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
        )) {
            val matches = pm.queryBroadcastReceivers(
                Intent(action).setPackage(context.packageName),
                PackageManager.MATCH_DIRECT_BOOT_AWARE,
            )
            assertTrue(
                "no receiver for $action",
                matches.any { it.activityInfo.name == BootReceiver::class.java.name },
            )
        }
    }

    private companion object {
        const val ALIAS = "core_device_token_test"
    }
}
