package app.tsukumo.live

import android.app.Activity
import android.app.Instrumentation
import android.app.role.RoleManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.net.Uri
import android.provider.Settings as AndroidSettings
import androidx.test.platform.app.InstrumentationRegistry
import app.tsukumo.live.escucha.ListeningStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MainActivitySetupDeviceTest {
    private lateinit var base: Context
    private lateinit var driver: ActivityDriver
    private lateinit var prefs: Map<String, *>
    private var core: CoreHarness? = null

    @Before
    fun setUp() {
        base = InstrumentationRegistry.getInstrumentation().targetContext
        driver = ActivityDriver()
        prefs = TestPrefs.snapshot(base)
        TestPrefs.defaults(base)
    }

    @After
    fun tearDown() {
        try {
            driver.cleanup()
        } finally {
            runCatching { core?.releaseAndReset() }
            core = null
            runCatching { TestPrefs.restore(base, prefs) }
        }
        assertFalse("WakeWordService no debe quedar en marcha", ListeningStatus.isRunning)
    }

    private fun freshCore(): CoreHarness {
        core?.releaseAndReset()
        return CoreHarness(base).also { core = it }
    }

    private fun actions(): List<String> = driver.monitor.seen
        .mapNotNull { it.action }
        .filter { it != "android.content.pm.action.REQUEST_PERMISSIONS" }

    private fun assertAssistantNotHeld() {
        val role = base.getSystemService(RoleManager::class.java)
        assertFalse(
            "La app de cobertura no debe tener ya el rol de asistente",
            role?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true,
        )
    }

    @Test
    fun `assistant status reports missing when the role is available and not held`() {
        freshCore()
        assertAssistantNotHeld()
        val fake = FakeContext(base)
        val activity = driver.createActivity(fake)
        val views = MainActivityViews(activity)
        val role = base.getSystemService(RoleManager::class.java)
        val available = role?.isRoleAvailable(RoleManager.ROLE_ASSISTANT) == true
        driver.onMain {
            assertEquals(
                expectedAssistantStatusText(base, fake.packageName),
                views.assistantText.text.toString(),
            )
            if (available) {
                assertEquals(
                    base.getString(R.string.assistant_status_missing),
                    views.assistantText.text.toString(),
                )
            }
        }
    }

    @Test
    fun `assistant status uses the secure setting fallback when the role is unavailable`() {
        freshCore()
        val secure = AndroidSettings.Secure.getString(
            base.contentResolver,
            "voice_interaction_service",
        )
        val holder = secure?.substringBefore('/')?.trim().orEmpty()
        if (holder.isNotEmpty()) {
            val matching = FakeContext(base).apply {
                roleServiceEnabled = false
                packageOverride = holder
            }
            val withMatch = driver.createActivity(matching)
            val matchingViews = MainActivityViews(withMatch)
            driver.onMain {
                assertEquals(
                    base.getString(R.string.assistant_status_held),
                    matchingViews.assistantText.text.toString(),
                )
            }
        }
        val other = FakeContext(base).apply {
            roleServiceEnabled = false
            packageOverride = if (holder.isEmpty()) {
                base.packageName + ".otro"
            } else {
                holder + ".otro"
            }
        }
        val withoutMatch = driver.createActivity(other)
        val views = MainActivityViews(withoutMatch)
        driver.onMain {
            assertEquals(
                base.getString(R.string.assistant_status_unavailable),
                views.assistantText.text.toString(),
            )
        }
    }

    @Test
    fun `assistant status falls back to unavailable when the secure setting cannot be read`() {
        freshCore()
        val fake = FakeContext(base).apply { roleServiceEnabled = false }
        val activity = driver.createActivity(fake, resume = false)
        val views = MainActivityViews(activity)
        fake.resolverFailure = SecurityException("resolver bloqueado")
        driver.resume(activity)
        driver.onMain {
            assertEquals(
                base.getString(R.string.assistant_status_unavailable),
                views.assistantText.text.toString(),
            )
        }
    }

    @Test
    fun `assistant settings opens the default app screen with the assistant role extra`() {
        freshCore()
        assertAssistantNotHeld()
        val activity = driver.realMainActivity()
        val views = MainActivityViews(activity)
        driver.monitor.seen.clear()
        driver.monitor.handler = { intent ->
            if (intent.action == AssistantScreens.ACTION_MANAGE_DEFAULT_APP) {
                Instrumentation.ActivityResult(Activity.RESULT_OK, null)
            } else {
                throw AssertionError("Pantalla inesperada: ${intent.action}")
            }
        }
        driver.onMain { views.assistantButton.performClick() }
        assertEquals(listOf(AssistantScreens.ACTION_MANAGE_DEFAULT_APP), actions())
        val request = driver.monitor.seen.single {
            it.action == AssistantScreens.ACTION_MANAGE_DEFAULT_APP
        }
        assertEquals(
            RoleManager.ROLE_ASSISTANT,
            request.getStringExtra(AssistantScreens.EXTRA_ROLE_NAME),
        )
        driver.instrumentation.waitForIdleSync()
    }

    @Test
    fun `assistant settings falls through a missing default app screen to voice input`() {
        freshCore()
        assertAssistantNotHeld()
        val activity = driver.realMainActivity()
        val views = MainActivityViews(activity)
        driver.monitor.seen.clear()
        driver.monitor.handler = { intent ->
            when (intent.action) {
                AssistantScreens.ACTION_MANAGE_DEFAULT_APP ->
                    throw ActivityNotFoundException("sin pantalla de rol")
                AndroidSettings.ACTION_VOICE_INPUT_SETTINGS ->
                    Instrumentation.ActivityResult(Activity.RESULT_OK, null)
                else -> throw AssertionError("Pantalla inesperada: ${intent.action}")
            }
        }
        driver.onMain { views.assistantButton.performClick() }
        assertEquals(
            listOf(
                AssistantScreens.ACTION_MANAGE_DEFAULT_APP,
                AndroidSettings.ACTION_VOICE_INPUT_SETTINGS,
            ),
            actions(),
        )
        driver.instrumentation.waitForIdleSync()
    }

    @Test
    fun `assistant settings falls through voice input and a blocked screen to default apps`() {
        freshCore()
        assertAssistantNotHeld()
        val activity = driver.realMainActivity()
        val views = MainActivityViews(activity)
        driver.monitor.seen.clear()
        driver.monitor.handler = { intent ->
            when (intent.action) {
                AssistantScreens.ACTION_MANAGE_DEFAULT_APP ->
                    throw ActivityNotFoundException("sin pantalla de rol")
                AndroidSettings.ACTION_VOICE_INPUT_SETTINGS ->
                    throw SecurityException("voz bloqueada")
                AndroidSettings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS ->
                    Instrumentation.ActivityResult(Activity.RESULT_OK, null)
                else -> throw AssertionError("Pantalla inesperada: ${intent.action}")
            }
        }
        driver.onMain { views.assistantButton.performClick() }
        assertEquals(
            listOf(
                AssistantScreens.ACTION_MANAGE_DEFAULT_APP,
                AndroidSettings.ACTION_VOICE_INPUT_SETTINGS,
                AndroidSettings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS,
            ),
            actions(),
        )
        driver.instrumentation.waitForIdleSync()
    }

    @Test
    fun `assistant settings shows unavailable text when every screen fails`() {
        freshCore()
        assertAssistantNotHeld()
        val activity = driver.realMainActivity()
        val views = MainActivityViews(activity)
        driver.monitor.seen.clear()
        driver.monitor.handler = { intent ->
            when (intent.action) {
                AssistantScreens.ACTION_MANAGE_DEFAULT_APP ->
                    throw ActivityNotFoundException("sin rol")
                AndroidSettings.ACTION_VOICE_INPUT_SETTINGS ->
                    throw SecurityException("voz bloqueada")
                AndroidSettings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS ->
                    throw ActivityNotFoundException("sin lista")
                else -> throw AssertionError("Pantalla inesperada: ${intent.action}")
            }
        }
        driver.onMain { views.assistantButton.performClick() }
        assertEquals(
            listOf(
                AssistantScreens.ACTION_MANAGE_DEFAULT_APP,
                AndroidSettings.ACTION_VOICE_INPUT_SETTINGS,
                AndroidSettings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS,
            ),
            actions(),
        )
        driver.onMain {
            assertEquals(
                base.getString(R.string.assistant_status_unavailable),
                views.assistantText.text.toString(),
            )
        }
    }

    @Test
    fun `assistant settings with no role manager still opens the default app screen`() {
        freshCore()
        val parent = driver.realMainActivity()
        val fake = FakeContext(base).apply {
            roleServiceEnabled = false
            packageOverride = base.packageName + ".sin.rol"
        }
        val child = driver.createActivity(fake, parent = parent)
        val views = MainActivityViews(child)
        driver.monitor.seen.clear()
        driver.monitor.handler = { intent ->
            if (intent.action == AssistantScreens.ACTION_MANAGE_DEFAULT_APP) {
                Instrumentation.ActivityResult(Activity.RESULT_OK, null)
            } else {
                throw AssertionError("Pantalla inesperada: ${intent.action}")
            }
        }
        driver.onMain { views.assistantButton.performClick() }
        assertEquals(listOf(AssistantScreens.ACTION_MANAGE_DEFAULT_APP), actions())
        driver.instrumentation.waitForIdleSync()
    }

    @Test
    fun `battery request opens the request exemption screen for a non exempt package`() {
        freshCore()
        val power = base.getSystemService(android.os.PowerManager::class.java)
        assertFalse(
            "La app de cobertura no debe estar exenta de batería",
            power.isIgnoringBatteryOptimizations(base.packageName),
        )
        val activity = driver.realMainActivity()
        val views = MainActivityViews(activity)
        driver.monitor.seen.clear()
        driver.monitor.handler = { intent ->
            if (intent.action == AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS) {
                Instrumentation.ActivityResult(Activity.RESULT_OK, null)
            } else {
                throw AssertionError("Pantalla inesperada: ${intent.action}")
            }
        }
        driver.onMain { views.batteryButton.performClick() }
        assertEquals(listOf(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS), actions())
        val request = driver.monitor.seen.single()
        assertEquals(
            Uri.parse("package:${base.packageName}"),
            request.data,
        )
        driver.instrumentation.waitForIdleSync()
    }

    @Test
    fun `battery request falls back to the optimization list when the request screen is missing`() {
        freshCore()
        val activity = driver.realMainActivity()
        val views = MainActivityViews(activity)
        driver.monitor.seen.clear()
        driver.monitor.handler = { intent ->
            when (intent.action) {
                AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS ->
                    throw ActivityNotFoundException("sin solicitud")
                AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS ->
                    Instrumentation.ActivityResult(Activity.RESULT_OK, null)
                else -> throw AssertionError("Pantalla inesperada: ${intent.action}")
            }
        }
        driver.onMain { views.batteryButton.performClick() }
        assertEquals(
            listOf(
                AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS,
            ),
            actions(),
        )
        assertEquals(
            Uri.parse("package:${base.packageName}"),
            driver.monitor.seen.first().data,
        )
        assertNull(driver.monitor.seen.last().data)
        driver.instrumentation.waitForIdleSync()
    }

    @Test
    fun `battery request swallows failure when every battery screen is blocked`() {
        freshCore()
        val activity = driver.realMainActivity()
        val views = MainActivityViews(activity)
        driver.monitor.seen.clear()
        driver.monitor.handler = { intent ->
            when (intent.action) {
                AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS ->
                    throw SecurityException("bloqueada")
                AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS ->
                    throw ActivityNotFoundException("sin lista")
                else -> throw AssertionError("Pantalla inesperada: ${intent.action}")
            }
        }
        driver.onMain { views.batteryButton.performClick() }
        assertEquals(
            listOf(
                AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS,
            ),
            actions(),
        )
        driver.instrumentation.waitForIdleSync()
        assertFalse(activity.isDestroyed)
    }

    @Test
    fun `battery exempt package shows exempt text and opens the optimization list`() {
        freshCore()
        val exempt = findExemptPackage(base)
        val parent = driver.realMainActivity()
        val fake = FakeContext(base).apply { packageOverride = exempt }
        val child = driver.createActivity(fake, parent = parent)
        val views = MainActivityViews(child)
        driver.onMain {
            assertEquals(
                base.getString(R.string.battery_ok),
                views.batteryText.text.toString(),
            )
        }
        driver.monitor.seen.clear()
        driver.monitor.handler = { intent ->
            if (intent.action == AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS) {
                Instrumentation.ActivityResult(Activity.RESULT_OK, null)
            } else {
                throw AssertionError("Pantalla inesperada: ${intent.action}")
            }
        }
        driver.onMain { views.batteryButton.performClick() }
        assertEquals(
            listOf(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            actions(),
        )
        driver.instrumentation.waitForIdleSync()
    }
}
