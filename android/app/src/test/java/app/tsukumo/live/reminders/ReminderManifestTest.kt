package app.tsukumo.live.reminders

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import java.io.File

class ReminderManifestTest {
    private fun source(path: String): String {
        val candidates = listOf(
            File(path),
            File("app/$path"),
            File("android/app/$path"),
            File("../app/$path"),
        )
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("no encontrado $path desde ${File(".").absolutePath}")
    }

    @Test
    fun `manifest declares exact alarms full screen the alert service and non exported receivers`() {
        val manifest = source("src/main/AndroidManifest.xml")
        assertTrue(manifest.contains("android.permission.USE_EXACT_ALARM"))
        assertTrue(manifest.contains("android.permission.SCHEDULE_EXACT_ALARM"))
        assertTrue(manifest.contains("android.permission.USE_FULL_SCREEN_INTENT"))
        assertTrue(manifest.contains("android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK"))
        assertTrue(manifest.contains("ReminderAlertActivity"))
        assertTrue(manifest.contains("ReminderAlertService"))
        assertTrue(manifest.contains("ReminderAlarmReceiver"))
        assertTrue(manifest.contains("ReminderActionReceiver"))
        assertTrue(manifest.contains("ReminderTimeChangeReceiver"))
        assertTrue(manifest.contains("android.intent.action.TIME_SET"))
        assertTrue(manifest.contains("android.intent.action.TIMEZONE_CHANGED"))
        assertTrue(manifest.contains("REMINDER_INTERNAL"))
    }

    @Test
    fun `internal permission follows the application id in manifest and code`() {
        val manifest = source("src/main/AndroidManifest.xml")
        val tags = Regex("""<(permission|uses-permission)\s[^>]*android:name="([^"]*REMINDER_INTERNAL)"""")
            .findAll(manifest)
            .map { it.groupValues[1] to it.groupValues[2] }
            .toList()
        val name = "\${applicationId}.permission.REMINDER_INTERNAL"
        assertEquals(listOf("permission" to name, "uses-permission" to name), tags)

        val context = Mockito.mock(Context::class.java)
        Mockito.`when`(context.packageName).thenReturn("ejemplo.otra.app")
        assertEquals(
            name.replace("\${applicationId}", "ejemplo.otra.app"),
            ReminderRuntime.alertPermission(context),
        )

        // La pantalla de aviso registra con el permiso fuera del alcance de esta JVM.
        val activity = source("src/main/java/app/tsukumo/live/reminders/ReminderAlertActivity.kt")
        assertTrue(activity.contains("ReminderRuntime.alertPermission(this)"))
        assertTrue(!activity.contains("REMINDER_INTERNAL"))
    }
}
