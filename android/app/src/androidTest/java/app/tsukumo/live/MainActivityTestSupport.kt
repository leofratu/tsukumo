package app.tsukumo.live

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri as AndroidUri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.core.CoreLink
import app.tsukumo.live.core.CoreVoice
import app.tsukumo.live.core.EnrollmentPeek
import app.tsukumo.live.core.EnrollmentStore
import app.tsukumo.live.core.LineSource
import app.tsukumo.live.core.LiveEventsClient
import app.tsukumo.live.core.StoredEnrollment
import app.tsukumo.live.core.TokenCipher
import app.tsukumo.live.core.setCoreVoice
import java.io.File
import java.io.IOException
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

internal fun awaitCondition(
    message: String,
    timeoutMs: Long = 5_000L,
    condition: () -> Boolean,
) {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (System.nanoTime() < deadline) {
        if (condition()) return
        Thread.sleep(10L)
    }
    if (condition()) return
    throw AssertionError("No se cumplió en $timeoutMs ms: $message")
}

internal fun awaitNoCoreThreads(timeoutMs: Long = 5_000L) {
    val names = setOf(
        "core-cache",
        "core-events",
        "core-retry",
        "core-stop",
    )
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (System.nanoTime() < deadline) {
        val alive = Thread.getAllStackTraces().keys
            .any { it.isAlive && it.name in names }
        if (!alive) return
        Thread.sleep(20L)
    }
    throw AssertionError("Quedaron hilos de CoreLink vivos: " + Thread.getAllStackTraces().keys
        .filter { it.isAlive && it.name in names }
        .map { it.name })
}

internal fun expectedAssistantStatusText(base: Context, packageName: String): String {
    val role = base.getSystemService(RoleManager::class.java)
    val available = role?.isRoleAvailable(RoleManager.ROLE_ASSISTANT) == true
    val held = available && role?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true
    val secure = if (available) {
        null
    } else {
        runCatching {
            android.provider.Settings.Secure.getString(
                base.contentResolver,
                "voice_interaction_service",
            )
        }.getOrNull()
    }
    val isAssistant = AssistantRole.isThisApp(available, held, secure, packageName)
    return base.getString(
        when {
            isAssistant -> R.string.assistant_status_held
            available -> R.string.assistant_status_missing
            else -> R.string.assistant_status_unavailable
        },
    )
}

internal fun findExemptPackage(base: Context): String {
    val power = base.getSystemService(android.os.PowerManager::class.java)
    val candidates = listOf(
        base.packageName,
        "android",
        "com.android.shell",
        "com.android.systemui",
        "com.android.settings",
        "com.google.android.gms",
        "com.android.vending",
        "com.android.providers.downloads",
    )
    val installed = runCatching {
        base.packageManager.getInstalledPackages(0).map { it.packageName }
    }.getOrDefault(emptyList())
    val found = (candidates + installed).distinct().firstOrNull {
        runCatching { power.isIgnoringBatteryOptimizations(it) }.getOrDefault(false)
    }
    return found ?: error(
        "No hay paquete exento de batería para probar la rama exenta; " +
            "se necesita una costura de PowerManager",
    )
}

internal class FakeContext(private val delegate: Context) : ContextWrapper(delegate) {
    @Volatile
    var micGranted: Boolean = true

    @Volatile
    var notificationsGranted: Boolean = true

    @Volatile
    var roleServiceEnabled: Boolean = true

    @Volatile
    var packageOverride: String? = null

    @Volatile
    var unregisterThrow: RuntimeException? = null

    @Volatile
    var startForegroundThrow: RuntimeException? = null

    @Volatile
    var resolverFailure: RuntimeException? = null

    val permissionChecks = CopyOnWriteArrayList<String>()
    val foregroundStarts = CopyOnWriteArrayList<Intent>()
    val serviceStarts = CopyOnWriteArrayList<Intent>()
    val stoppedServices = CopyOnWriteArrayList<Intent>()

    @Volatile
    var registeredReceiver: BroadcastReceiver? = null

    @Volatile
    var registeredFilter: IntentFilter? = null

    @Volatile
    var registeredFlags: Int? = null

    @Volatile
    var registerCount: Int = 0

    @Volatile
    var unregisterCount: Int = 0

    override fun getApplicationContext(): Context = this

    override fun getPackageName(): String = packageOverride ?: super.getPackageName()

    override fun getContentResolver(): android.content.ContentResolver =
        resolverFailure?.let { throw it } ?: super.getContentResolver()

    override fun checkSelfPermission(permission: String): Int {
        permissionChecks += permission
        return when (permission) {
            Manifest.permission.RECORD_AUDIO ->
                if (micGranted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
            Manifest.permission.POST_NOTIFICATIONS ->
                if (notificationsGranted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
            else -> super.checkSelfPermission(permission)
        }
    }

    override fun getSystemService(name: String): Any? {
        if (name == Context.ROLE_SERVICE) {
            return if (roleServiceEnabled) delegate.getSystemService(RoleManager::class.java) else null
        }
        return super.getSystemService(name)
    }

    override fun startForegroundService(service: Intent): ComponentName? {
        startForegroundThrow?.let { throw it }
        foregroundStarts += Intent(service)
        return null
    }

    override fun startService(service: Intent): ComponentName? {
        serviceStarts += Intent(service)
        return null
    }

    override fun stopService(service: Intent): Boolean {
        stoppedServices += Intent(service)
        return true
    }

    override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?): Intent? {
        registerCount += 1
        registeredReceiver = receiver
        registeredFilter = filter
        registeredFlags = null
        return null
    }

    override fun registerReceiver(
        receiver: BroadcastReceiver?,
        filter: IntentFilter?,
        flags: Int,
    ): Intent? {
        registerCount += 1
        registeredReceiver = receiver
        registeredFilter = filter
        registeredFlags = flags
        return null
    }

    override fun unregisterReceiver(receiver: BroadcastReceiver) {
        unregisterCount += 1
        unregisterThrow?.let { throw it }
        if (registeredReceiver === receiver) {
            registeredReceiver = null
            registeredFilter = null
        }
    }
}

internal class TestStore private constructor(
    private val dir: File,
    private val cipher: TestCipher,
) : EnrollmentStore(dir, cipher, {}) {
    constructor(base: Context) : this(uniqueDir(base), TestCipher())

    val directory: File get() = dir

    val stored: StoredEnrollment? get() = runCatching { load() }.getOrNull()

    @Volatile
    var loadFailure: Exception? = null

    var saveFailure: Exception?
        get() = cipher.failure
        set(value) {
            cipher.failure = value
        }

    @Volatile
    var deleteFailure: Exception? = null

    var onSave: (() -> Unit)?
        get() = cipher.onSave
        set(value) {
            cipher.onSave = value
        }

    @Volatile
    var onDelete: (() -> Unit)? = null

    val loadCount = AtomicInteger()
    val saveCount: AtomicInteger get() = cipher.successes
    val deleteCount = AtomicInteger()

    fun put(url: String, pin: String, token: String, revoked: Boolean = false) {
        save(URL(url), pin, token)
        if (revoked) markRevoked()
        runCatching { CoreLink.enrollmentChangedForTest() }
    }

    override fun load(): StoredEnrollment? {
        loadCount.incrementAndGet()
        loadFailure?.let { throw it }
        return super.load()
    }

    fun performErase() {
        onDelete?.invoke()
        deleteFailure?.let { throw it }
        super.delete()
        deleteCount.incrementAndGet()
    }

    fun close() {
        directory.deleteRecursively()
    }

    companion object {
        private fun uniqueDir(base: Context): File =
            File(base.cacheDir, "main-activity-store-${System.nanoTime()}").apply { mkdirs() }
    }
}

internal class TestCipher : TokenCipher {
    @Volatile
    var onSave: (() -> Unit)? = null

    @Volatile
    var failure: Exception? = null

    val successes = AtomicInteger()

    override fun encrypt(plaintext: ByteArray): ByteArray {
        onSave?.invoke()
        failure?.let { error ->
            when (error) {
                is app.tsukumo.live.core.TokenKeyUnusable ->
                    throw android.security.keystore.KeyPermanentlyInvalidatedException()
                is app.tsukumo.live.core.TokenEncryptFailed ->
                    throw IOException("test cipher failure")
                else -> throw error
            }
        }
        successes.incrementAndGet()
        return plaintext
    }

    override fun decrypt(payload: ByteArray): ByteArray = payload
}

internal val TEST_URL = "https://core.test:8443"
internal val TEST_PIN = "sha256/" + "A".repeat(43) + "="
internal val TEST_TOKEN = "ab".repeat(32)

internal class CoreHarness(
    base: Context,
    val store: TestStore = TestStore(base),
) {
    @Volatile
    var checkHealth: (URL, String) -> Unit = { _, _ -> }

    @Volatile
    var probeEvents: (URL, String, String) -> Int = { _, _, _ -> 200 }

    @Volatile
    var eraseAction: () -> Unit = { store.performErase() }

    @Volatile
    var failConnect: Boolean = false

    @Volatile
    var connectGate: CountDownLatch? = null

    @Volatile
    var listener: LiveEventsClient.Listener? = null

    val opened = AtomicInteger()
    val sourcesOpened = AtomicInteger()
    val sourcesClosed = AtomicInteger()

    val coordinator = CoreLink.installForTest(
        store = store,
        erase = { eraseAction() },
        openClient = { _, eventsListener ->
            opened.incrementAndGet()
            listener = eventsListener
            val closed = CountDownLatch(1)
            LiveEventsClient(
                connect = {
                    connectGate?.await()
                    if (failConnect) throw IOException("test disconnect")
                    sourcesOpened.incrementAndGet()
                    val closeOnce = java.util.concurrent.atomic.AtomicBoolean(false)
                    object : LineSource {
                        override fun readLine(): String? {
                            closed.await()
                            return null
                        }

                        override fun close() {
                            if (closeOnce.compareAndSet(false, true)) {
                                sourcesClosed.incrementAndGet()
                                closed.countDown()
                            }
                        }
                    }
                },
                listener = eventsListener,
            )
        },
        checkHealth = { url, pin -> checkHealth(url, pin) },
        probeEvents = { url, pin, token -> probeEvents(url, pin, token) },
    )

    fun releaseAndReset() {
        runCatching { coordinator.release() }
        runCatching { CoreLink.resetForTest() }
        awaitNoCoreThreads()
        runCatching { store.close() }
    }
}

internal object TestPrefs {
    fun snapshot(base: Context): Map<String, *> = Settings.prefs(base).all.toMap()

    fun restore(base: Context, snapshot: Map<String, *>) {
        val editor = Settings.prefs(base).edit().clear()
        for ((key, value) in snapshot) {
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
        editor.commit()
    }

    fun defaults(base: Context) {
        Settings.setWebrtcStubEnabled(base, false)
        Settings.setNearMissClipsEnabled(base, true)
        Settings.setRecordingEnabled(base, false)
        Settings.setWebrtcStubUrl(base, Settings.DEFAULT_WEBRTC_STUB_URL)
        Settings.setThreshold(base, Settings.DEFAULT_THRESHOLD)
        Settings.resetCount(base)
        Settings.setListeningRequested(base, false)
        Settings.setCoreVoice(base, CoreVoice.LEGACY)
        Settings.setRestartAttempt(base, 0)
    }
}

internal class ScreenMonitor(private val mainPackage: String) : Instrumentation.ActivityMonitor() {
    val seen = CopyOnWriteArrayList<Intent>()

    @Volatile
    var handler: (Intent) -> Instrumentation.ActivityResult? = { intent ->
        throw AssertionError(
            "Pantalla del sistema inesperada: action=${intent.action} " +
                "component=${intent.component} data=${intent.data}",
        )
    }

    override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
        val component = intent.component
        if (component?.packageName == mainPackage &&
            component.className == MainActivity::class.java.name
        ) {
            return null
        }
        seen += Intent(intent)
        if (intent.action == "android.content.pm.action.REQUEST_PERMISSIONS") {
            return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
        }
        return handler(Intent(intent))
    }
}

internal class ActivityDriver {
    val instrumentation: Instrumentation = InstrumentationRegistry.getInstrumentation()
    val base: Context = instrumentation.targetContext
    val monitor = ScreenMonitor(base.packageName)

    private val synthetic = mutableListOf<Activity>()
    private val real = mutableListOf<Activity>()

    init {
        instrumentation.addMonitor(monitor)
    }

    fun <T> onMain(block: () -> T): T {
        val result = AtomicReference<T>()
        val failure = AtomicReference<Throwable?>()
        instrumentation.runOnMainSync {
            try {
                result.set(block())
            } catch (error: Throwable) {
                failure.set(error)
            }
        }
        failure.get()?.let { throw it }
        return result.get()
    }

    fun instantiate(
        fake: FakeContext,
        parent: Activity? = null,
    ): Activity {
        val activity = onMain {
            val intent = Intent(base, MainActivity::class.java)
            val info = ActivityInfo().apply {
                packageName = base.packageName
                name = MainActivity::class.java.name
                applicationInfo = base.applicationInfo
            }
            instrumentation.newActivity(
                MainActivity::class.java,
                fake,
                null,
                base.applicationContext as android.app.Application,
                intent,
                info,
                "Tsukumo",
                parent,
                null,
                null,
            )
        }
        synthetic += activity
        return activity
    }

    fun createActivity(
        fake: FakeContext,
        parent: Activity? = null,
        savedState: Bundle? = null,
        resume: Boolean = true,
    ): Activity {
        val activity = instantiate(fake, parent)
        onMain { instrumentation.callActivityOnCreate(activity, savedState) }
        if (resume) onMain { instrumentation.callActivityOnResume(activity) }
        return activity
    }

    fun resume(activity: Activity) {
        onMain { instrumentation.callActivityOnResume(activity) }
    }

    fun pause(activity: Activity) {
        onMain { instrumentation.callActivityOnPause(activity) }
    }

    fun destroy(activity: Activity) {
        onMain {
            if (!activity.isDestroyed) instrumentation.callActivityOnDestroy(activity)
        }
    }

    fun realMainActivity(): Activity {
        val activity = instrumentation.startActivitySync(
            Intent(base, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        real += activity
        instrumentation.waitForIdleSync()
        return activity
    }

    fun finishReal(activity: Activity) {
        if (activity.isDestroyed) return
        onMain {
            if (!activity.isFinishing && !activity.isDestroyed) activity.finish()
        }
        awaitCondition("la actividad real terminó y se destruyó") {
            onMain { activity.isDestroyed }
        }
        instrumentation.waitForIdleSync()
    }

    fun awaitUi(
        message: String,
        timeoutMs: Long = 5_000L,
        condition: () -> Boolean,
    ) {
        awaitCondition(message, timeoutMs) { onMain(condition) }
    }

    fun cleanup() {
        for (activity in synthetic.reversed()) {
            runCatching {
                if (!onMain { activity.isDestroyed }) {
                    runCatching { onMain { instrumentation.callActivityOnPause(activity) } }
                    onMain {
                        if (!activity.isDestroyed) {
                            instrumentation.callActivityOnDestroy(activity)
                        }
                    }
                }
            }
        }
        synthetic.clear()
        for (activity in real.reversed()) {
            runCatching { finishReal(activity) }
        }
        real.clear()
        runCatching { instrumentation.removeMonitor(monitor) }
    }
}

internal class MainActivityViews(activity: Activity) {
    private val root: LinearLayout

    init {
        check(BuildConfig.DEBUG) { "Las pruebas de MainActivity usan la sección de desarrollo" }
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        val scroll = content.getChildAt(0) as? ScrollView
            ?: error("La vista raíz de MainActivity no es un ScrollView")
        root = scroll.getChildAt(0) as? LinearLayout
            ?: error("El ScrollView de MainActivity no contiene un LinearLayout")
        check(root.childCount == 33) {
            "MainActivity cambió de estructura: hijos=${root.childCount}"
        }
    }

    private fun child(index: Int): View = root.getChildAt(index)

    val title: TextView get() = child(0) as TextView
    val subtitle: TextView get() = child(1) as TextView
    val status: TextView get() = child(2) as TextView
    val coreAlert: TextView get() = child(3) as TextView
    val count: TextView get() = child(4) as TextView
    val startButton: Button get() = child(5) as Button
    val resumeView: TextView get() = child(6) as TextView
    val cancelResumeButton: Button get() = child(7) as Button
    val resetButton: Button get() = child(8) as Button
    val thresholdText: TextView get() = child(9) as TextView
    val thresholdSeek: SeekBar get() = child(10) as SeekBar
    val assistantText: TextView get() = child(11) as TextView
    val assistantButton: Button get() = child(12) as Button
    val batteryText: TextView get() = child(13) as TextView
    val batteryButton: Button get() = child(14) as Button
    val enrollTitle: TextView get() = child(15) as TextView
    val coreText: TextView get() = child(16) as TextView
    val enrollUrl: EditText get() = child(17) as EditText
    val enrollPin: EditText get() = child(18) as EditText
    val enrollToken: EditText get() = child(19) as EditText
    val enrollButton: Button get() = child(20) as Button
    val unenrollButton: Button get() = child(21) as Button
    val devTitle: TextView get() = child(22) as TextView
    val devToggle: CheckBox get() = child(23) as CheckBox
    val devUrl: EditText get() = child(24) as EditText
    val devSaveUrl: Button get() = child(25) as Button
    val devStatus: TextView get() = child(26) as TextView
    val devClose: Button get() = child(27) as Button
    val devNearMiss: CheckBox get() = child(28) as CheckBox
    val recordingToggle: CheckBox get() = child(29) as CheckBox
    val recordingInfo: TextView get() = child(30) as TextView
    val recordingDelete: Button get() = child(31) as Button
    val howto: TextView get() = child(32) as TextView
}

internal class DialogDriver(private val instrumentation: Instrumentation) {
    private val ui = instrumentation.uiAutomation

    private fun collect(node: AccessibilityNodeInfo?, out: MutableList<String>, depth: Int = 0) {
        if (node == null || depth > 50) return
        node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out += it }
        node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let {
            if (it !in out) out += it
        }
        for (index in 0 until node.childCount) {
            collect(node.getChild(index), out, depth + 1)
        }
    }

    private fun roots(): List<AccessibilityNodeInfo?> {
        val windows = runCatching { ui.windows }.getOrNull().orEmpty()
        if (windows.isNotEmpty()) {
            return windows.map { window -> runCatching { window.root }.getOrNull() }
        }
        return listOf(runCatching { ui.rootInActiveWindow }.getOrNull())
    }

    fun allTexts(): List<String> {
        val result = mutableListOf<String>()
        for (root in roots()) collect(root, result)
        return result.distinct()
    }

    fun windowsWithText(text: String): Int {
        var count = 0
        for (root in roots()) {
            val texts = mutableListOf<String>()
            collect(root, texts)
            if (texts.any { it.equals(text, ignoreCase = true) }) count += 1
        }
        return count
    }

    fun awaitDialog(title: String) {
        try {
            awaitCondition("diálogo '$title' visible") { windowsWithText(title) > 0 }
        } catch (error: AssertionError) {
            throw AssertionError("${error.message}; textos=${allTexts()}", error)
        }
    }

    fun awaitDialogGone(title: String) {
        try {
            awaitCondition("diálogo '$title' cerrado") { windowsWithText(title) == 0 }
        } catch (error: AssertionError) {
            throw AssertionError("${error.message}; textos=${allTexts()}", error)
        }
    }

    private fun findClickable(node: AccessibilityNodeInfo?, text: String): AccessibilityNodeInfo? {
        if (node == null) return null
        val label = node.text?.toString() ?: node.contentDescription?.toString()
        if (label != null && label.trim().equals(text, ignoreCase = true)) {
            if (node.isClickable) return node
            var parent = node.parent
            while (parent != null) {
                if (parent.isClickable) return parent
                parent = parent.parent
            }
        }
        for (index in 0 until node.childCount) {
            findClickable(node.getChild(index), text)?.let { return it }
        }
        return null
    }

    fun clickButtonInDialog(title: String, button: String) {
        awaitDialog(title)
        val node = roots().asSequence()
            .mapNotNull { root ->
                val texts = mutableListOf<String>()
                collect(root, texts)
                if (texts.any { it.equals(title, ignoreCase = true) }) {
                    findClickable(root, button)
                } else {
                    null
                }
            }
            .firstOrNull()
        if (node == null) {
            throw AssertionError("No encontré el botón '$button' en '$title'; textos=${allTexts()}")
        }
        val clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (!clicked) {
            throw AssertionError("El botón '$button' de '$title' rechazó el clic; textos=${allTexts()}")
        }
        instrumentation.waitForIdleSync()
    }
}
