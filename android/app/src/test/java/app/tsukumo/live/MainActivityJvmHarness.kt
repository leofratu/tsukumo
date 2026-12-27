package app.tsukumo.live

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.role.RoleManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Resources
import android.graphics.Color
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import android.util.DisplayMetrics
import android.view.View
import android.widget.AdapterView
import android.widget.Button
import android.widget.CheckBox
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.core.CoreLink
import app.tsukumo.live.core.EnrollmentStore
import app.tsukumo.live.core.LineSource
import app.tsukumo.live.core.LiveEventsClient
import app.tsukumo.live.core.StoredEnrollment
import app.tsukumo.live.core.TokenCipher
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.anyFloat
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.MockedConstruction
import org.mockito.MockedStatic
import org.mockito.invocation.InvocationOnMock
import org.mockito.Mockito
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.mockStatic
import org.mockito.stubbing.Answer
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.xml.parsers.DocumentBuilderFactory

internal class MainActivityJvmHarness(
    initialPrefs: Map<String, Any?> = emptyMap(),
    probeEvents: () -> Int = { 200 },
    erase: (() -> Unit)? = null,
    private val stringsFolder: String = "values",
) : AutoCloseable {
    internal class ViewState {
        var text: CharSequence? = null
        var editValue: String = ""
        var editable: android.text.Editable? = null
        var hint: CharSequence? = null
        var visibility: Int = View.VISIBLE
        var enabled: Boolean = true
        var checked: Boolean = false
        var progress: Int = 0
        var max: Int = 0
        var selection: Int = 0
        var click: View.OnClickListener? = null
        var checkedListener: CompoundButton.OnCheckedChangeListener? = null
        var seekListener: SeekBar.OnSeekBarChangeListener? = null
        var selectedListener: AdapterView.OnItemSelectedListener? = null
    }

    internal class DialogState {
        var showing: Boolean = false
        var shows: Int = 0
        var dismisses: Int = 0
        var builder: AlertDialog.Builder? = null
    }

    internal class Prefs(initial: Map<String, Any?>) : SharedPreferences {
        val values = LinkedHashMap<String, Any?>(initial)
        val commits = mutableListOf<String>()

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
            override fun putString(key: String, value: String?) = apply { pending[key] = value }
            override fun putStringSet(key: String, value: MutableSet<String>?) =
                apply { pending[key] = value }
            override fun putInt(key: String, value: Int) = apply { pending[key] = value }
            override fun putLong(key: String, value: Long) = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float) = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { pending[key] = value }
            override fun remove(key: String) = apply { removed.add(key) }
            override fun clear() = apply { cleared = true }
            override fun commit(): Boolean {
                if (cleared) values.clear()
                removed.forEach { values.remove(it) }
                values.putAll(pending)
                commits += pending.keys.joinToString(",")
                return true
            }
            override fun apply() {
                commit()
            }
        }

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
    }

    private val tempDir: File = Files.createTempDirectory("mainactivity-jvm").toFile()
    private val cipher = object : TokenCipher {
        override fun encrypt(plaintext: ByteArray): ByteArray = plaintext.copyOf()
        override fun decrypt(payload: ByteArray): ByteArray = payload.copyOf()
    }
    val store: EnrollmentStore = Mockito.mock(
        EnrollmentStore::class.java,
        Mockito.withSettings()
            .defaultAnswer(Mockito.CALLS_REAL_METHODS)
            .useConstructor(tempDir, cipher, { _: Long -> }),
    )
    val prefs = Prefs(initialPrefs)
    val context: Context = Mockito.mock(Context::class.java)
    val contentResolver: ContentResolver = Mockito.mock(ContentResolver::class.java)
    private val power: PowerManager = Mockito.mock(PowerManager::class.java)
    private val role: RoleManager = Mockito.mock(RoleManager::class.java)
    private val resources: Resources = Mockito.mock(Resources::class.java)
    private val secure: MockedStatic<AndroidSettings.Secure> = mockStatic(AndroidSettings.Secure::class.java)

    private val viewRecords = mutableListOf<Pair<View, ViewState>>()
    private val dialogRecords = mutableListOf<Pair<AlertDialog, DialogState>>()
    private val constructions = mutableListOf<MockedConstruction<*>>()
    var spinnersBuilt = 0
        private set

    var micGranted: Boolean = true
    var notificationsGranted: Boolean = false
    var rolePresent: Boolean = false
    var roleAvailable: Boolean = false
    var roleHeld: Boolean = false
    var secureVoiceSetting: String? = null
    var secureThrows: Throwable? = null
    var powerExempt: Boolean = false
    var destroyed: Boolean = false
    var volumeStream: Int = 3
    var startActivityFailure: Throwable? = null
    var savedEndpointError: Error? = null

    val registeredReceivers = mutableListOf<Triple<BroadcastReceiver, IntentFilter, Int?>>()
    val unregisteredReceivers = mutableListOf<BroadcastReceiver>()
    val startedActivities = mutableListOf<Intent>()
    val startedServices = mutableListOf<Intent>()
    val foregroundServices = mutableListOf<Intent>()
    val permissionRequests = mutableListOf<Pair<Array<out String>, Int>>()
    var contentView: View? = null
    var created: Boolean = false

    val activity: MainActivity = Mockito.mock(
        MainActivity::class.java,
        Mockito.withSettings()
            .defaultAnswer(Mockito.CALLS_REAL_METHODS)
            .useConstructor(),
    )

    init {
        Mockito.`when`(context.applicationContext).thenReturn(context)
        Mockito.`when`(context.isDeviceProtectedStorage).thenReturn(true)
        Mockito.`when`(context.getSharedPreferences(Settings.PREFS, Context.MODE_PRIVATE))
            .thenReturn(prefs)
        Mockito.`when`(context.filesDir).thenReturn(tempDir)

        val metrics = DisplayMetrics().apply { density = 1f }
        Mockito.`when`(resources.displayMetrics).thenReturn(metrics)

        Mockito.`when`(power.isIgnoringBatteryOptimizations(any<String>())).thenAnswer { powerExempt }
        Mockito.`when`(role.isRoleAvailable(RoleManager.ROLE_ASSISTANT)).thenAnswer { roleAvailable }
        Mockito.`when`(role.isRoleHeld(RoleManager.ROLE_ASSISTANT)).thenAnswer { roleHeld }

        secure.`when`<String?>(verification {
            AndroidSettings.Secure.getString(any(), any())
        }).thenAnswer {
            secureThrows?.let { error -> throw error }
            secureVoiceSetting
        }

        CoreLink.installForTest(
            store = store,
            erase = { erase?.invoke() ?: store.delete() },
            checkHealth = { _, _ -> },
            probeEvents = { _, _, _ -> probeEvents() },
            openClient = { _, listener -> parkedClient(listener) },
        )

        installViews()
        installDialogs()

        stubActivity()
    }

    private fun verification(block: () -> Unit) = object : MockedStatic.Verification {
        override fun apply() = block()
    }

    private fun parkedClient(listener: LiveEventsClient.Listener): LiveEventsClient {
        val closed = AtomicBoolean(false)
        val monitor = Object()
        fun wake() {
            synchronized(monitor) {
                closed.set(true)
                monitor.notifyAll()
            }
        }
        return LiveEventsClient(
            connect = {
                synchronized(monitor) {
                    while (!closed.get()) monitor.wait()
                }
                object : LineSource {
                    override fun readLine(): String? = null
                    override fun close() = wake()
                }
            },
            cancel = { wake() },
            sleep = {
                synchronized(monitor) {
                    while (!closed.get()) monitor.wait()
                }
            },
            listener = listener,
        )
    }

    private fun installViews() {
        val textViews = mockConstruction(TextView::class.java) { mock, _ ->
            val state = newViewState(mock)
            stubText(mock, state)
        }
        constructions += textViews

        val buttons = mockConstruction(Button::class.java) { mock, _ ->
            val state = newViewState(mock)
            stubText(mock, state)
        }
        constructions += buttons

        val edits = mockConstruction(EditText::class.java) { mock, _ ->
            val state = newViewState(mock)
            val editable = Mockito.mock(android.text.Editable::class.java)
            state.editable = editable
            Mockito.`when`(editable.length).thenAnswer { state.editValue.length }
            Mockito.`when`(editable.toString()).thenAnswer { state.editValue }
            Mockito.`when`(mock.getText()).thenAnswer { editable }
            Mockito.doAnswer { invocation ->
                state.editValue = invocation.getArgument<CharSequence?>(0)?.toString().orEmpty()
                state.text = state.editValue
                Unit
            }.`when`(mock).setText(any<CharSequence>())
            Mockito.doAnswer { invocation ->
                state.hint = invocation.getArgument<CharSequence?>(0)
                Unit
            }.`when`(mock).setHint(any<CharSequence>())
        }
        constructions += edits

        val checks = mockConstruction(CheckBox::class.java) { mock, _ ->
            val state = newViewState(mock)
            stubText(mock, state)
            Mockito.`when`(mock.isChecked()).thenAnswer { state.checked }
            Mockito.doAnswer { invocation ->
                state.checked = invocation.getArgument<Boolean>(0)
                Unit
            }.`when`(mock).setChecked(anyBoolean())
            Mockito.doAnswer { invocation ->
                state.checkedListener = invocation.getArgument<CompoundButton.OnCheckedChangeListener?>(0)
                Unit
            }.`when`(mock).setOnCheckedChangeListener(any())
        }
        constructions += checks

        val layouts = mockConstruction(LinearLayout::class.java) { mock, _ ->
            newViewState(mock)
        }
        constructions += layouts

        val scrolls = mockConstruction(ScrollView::class.java) { mock, _ ->
            newViewState(mock)
        }
        constructions += scrolls

        val spinners = mockConstruction(Spinner::class.java) { mock, _ ->
            spinnersBuilt++
            val state = newViewState(mock)
            Mockito.doAnswer { invocation ->
                state.selection = invocation.getArgument<Int>(0)
                Unit
            }.`when`(mock).setSelection(anyInt())
            Mockito.doAnswer { invocation ->
                state.selectedListener =
                    invocation.getArgument<AdapterView.OnItemSelectedListener?>(0)
                Unit
            }.`when`(mock).setOnItemSelectedListener(any())
        }
        constructions += spinners

        val seeks = mockConstruction(SeekBar::class.java) { mock, _ ->
            val state = newViewState(mock)
            Mockito.`when`(mock.max).thenAnswer { state.max }
            Mockito.doAnswer { invocation ->
                state.max = invocation.getArgument<Int>(0)
                Unit
            }.`when`(mock).setMax(anyInt())
            Mockito.`when`(mock.progress).thenAnswer { state.progress }
            Mockito.doAnswer { invocation ->
                state.progress = invocation.getArgument<Int>(0)
                Unit
            }.`when`(mock).setProgress(anyInt())
            Mockito.doAnswer { invocation ->
                state.seekListener = invocation.getArgument<SeekBar.OnSeekBarChangeListener?>(0)
                Unit
            }.`when`(mock).setOnSeekBarChangeListener(any())
        }
        constructions += seeks
    }

    private fun newViewState(mock: View): ViewState {
        val state = ViewState()
        viewRecords += mock to state
        Mockito.`when`(mock.visibility).thenAnswer { state.visibility }
        Mockito.doAnswer { invocation ->
            state.visibility = invocation.getArgument<Int>(0)
            Unit
        }.`when`(mock).setVisibility(anyInt())
        Mockito.`when`(mock.isEnabled).thenAnswer { state.enabled }
        Mockito.doAnswer { invocation ->
            state.enabled = invocation.getArgument<Boolean>(0)
            Unit
        }.`when`(mock).setEnabled(anyBoolean())
        Mockito.doAnswer { invocation ->
            state.click = invocation.getArgument<View.OnClickListener?>(0)
            Unit
        }.`when`(mock).setOnClickListener(any())
        return state
    }

    private fun stubText(mock: TextView, state: ViewState) {
        Mockito.`when`(mock.text).thenAnswer { state.text }
        Mockito.doAnswer { invocation ->
            state.text = invocation.getArgument<CharSequence?>(0)
            Unit
        }.`when`(mock).setText(any<CharSequence>())
        Mockito.`when`(mock.hint).thenAnswer { state.hint }
        Mockito.doAnswer { invocation ->
            state.hint = invocation.getArgument<CharSequence?>(0)
            Unit
        }.`when`(mock).setHint(any<CharSequence>())
    }

    private fun installDialogs() {
        val builders = mockConstruction(AlertDialog.Builder::class.java) { builder, _ ->
            val dialog = Mockito.mock(AlertDialog::class.java)
            val dialogState = DialogState().also { it.builder = builder }
            dialogRecords += dialog to dialogState
            Mockito.`when`(builder.setTitle(anyInt())).thenReturn(builder)
            Mockito.`when`(builder.setMessage(anyInt())).thenReturn(builder)
            Mockito.`when`(builder.setCancelable(anyBoolean())).thenReturn(builder)
            Mockito.`when`(builder.setNegativeButton(anyInt(), any())).thenReturn(builder)
            Mockito.`when`(builder.setPositiveButton(anyInt(), any())).thenReturn(builder)
            Mockito.`when`(builder.setOnCancelListener(any())).thenReturn(builder)
            Mockito.`when`(builder.setOnDismissListener(any())).thenReturn(builder)
            Mockito.`when`(builder.create()).thenReturn(dialog)

            Mockito.`when`(dialog.isShowing()).thenAnswer { dialogState.showing }
            Mockito.doAnswer {
                dialogState.showing = true
                dialogState.shows++
                Unit
            }.`when`(dialog).show()
            Mockito.doAnswer {
                dialogState.showing = false
                dialogState.dismisses++
                Unit
            }.`when`(dialog).dismiss()
            Mockito.doAnswer { Unit }.`when`(dialog).setCanceledOnTouchOutside(anyBoolean())
        }
        constructions += builders
    }

    private val strings: Map<Int, String> by lazy { loadStrings() }

    private fun loadStrings(): Map<Int, String> {
        val candidates = listOf(
            File("src/main/res/$stringsFolder/strings.xml"),
            File("app/src/main/res/$stringsFolder/strings.xml"),
            File("android/app/src/main/res/$stringsFolder/strings.xml"),
        )
        val file = candidates.firstOrNull { it.isFile } ?: return emptyMap()
        val byName = LinkedHashMap<String, String>()
        val xml = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = xml.getElementsByTagName("string")
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            val element = node as org.w3c.dom.Element
            byName[element.getAttribute("name")] = element.textContent
        }
        val result = LinkedHashMap<Int, String>()
        for (field in R.string::class.java.fields) {
            val id = field.getInt(null)
            result[id] = byName[field.name] ?: "string:${field.name}"
        }
        return result
    }

    private fun formatString(invocation: InvocationOnMock): String {
        val id = invocation.getArgument<Int>(0)
        val template = strings[id] ?: "string:$id"
        val arguments = invocation.arguments
        val first = arguments.getOrNull(1)
        val args: Array<out Any?> = if (arguments.size == 2 && first is Array<*>) {
            first
        } else {
            arguments.drop(1).toTypedArray()
        }
        return String.format(Locale.US, template, *args)
    }

    private fun stubActivity() {
        Mockito.`when`(activity.resources).thenReturn(resources)
        Mockito.`when`(activity.applicationContext).thenReturn(context)
        Mockito.`when`(activity.packageName).thenReturn(PACKAGE)
        Mockito.`when`(activity.contentResolver).thenReturn(contentResolver)
        Mockito.`when`(activity.isDestroyed).thenAnswer { destroyed }

        Mockito.`when`(activity.getString(anyInt())).thenAnswer { invocation ->
            val id = invocation.getArgument<Int>(0)
            strings[id] ?: "string:$id"
        }
        Mockito.`when`(activity.getString(anyInt(), any<Any>())).thenAnswer { invocation ->
            formatString(invocation)
        }
        Mockito.`when`(activity.getString(anyInt(), any<Any>(), any<Any>())).thenAnswer { invocation ->
            formatString(invocation)
        }

        Mockito.`when`(activity.getSystemService(Context.POWER_SERVICE)).thenReturn(power)
        Mockito.`when`(activity.getSystemService(RoleManager::class.java)).thenAnswer {
            if (rolePresent) role else null
        }
        Mockito.`when`(activity.checkSelfPermission(any<String>())).thenAnswer { invocation ->
            when (invocation.getArgument<String>(0)) {
                Manifest.permission.RECORD_AUDIO ->
                    if (micGranted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
                Manifest.permission.POST_NOTIFICATIONS ->
                    if (notificationsGranted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
                else -> PackageManager.PERMISSION_DENIED
            }
        }

        Mockito.doAnswer { invocation ->
            val receiver = invocation.getArgument<BroadcastReceiver>(0)
            val filter = invocation.getArgument<IntentFilter>(1)
            registeredReceivers += Triple(receiver, filter, null)
            null
        }.`when`(activity).registerReceiver(any(), any())

        Mockito.doAnswer { invocation ->
            val receiver = invocation.getArgument<BroadcastReceiver>(0)
            val filter = invocation.getArgument<IntentFilter>(1)
            val flags = invocation.getArgument<Int>(2)
            registeredReceivers += Triple(receiver, filter, flags)
            null
        }.`when`(activity).registerReceiver(any(), any(), anyInt())

        Mockito.doAnswer { invocation ->
            unregisteredReceivers += invocation.getArgument<BroadcastReceiver>(0)
            Unit
        }.`when`(activity).unregisterReceiver(any())

        Mockito.doAnswer { invocation ->
            startActivityFailure?.let { error -> throw error }
            startedActivities += invocation.getArgument<Intent>(0)
            Unit
        }.`when`(activity).startActivity(any())

        Mockito.doAnswer { invocation ->
            startedServices += invocation.getArgument<Intent>(0)
            null
        }.`when`(activity).startService(any())

        Mockito.doAnswer { invocation ->
            foregroundServices += invocation.getArgument<Intent>(0)
            null
        }.`when`(activity).startForegroundService(any())

        Mockito.doAnswer { invocation ->
            val permissions = invocation.getArgument<Array<out String>>(0)
            val code = invocation.getArgument<Int>(1)
            permissionRequests += permissions to code
            Unit
        }.`when`(activity).requestPermissions(any(), anyInt())

        Mockito.doAnswer { invocation ->
            val runnable = invocation.getArgument<Runnable>(0)
            runnable.run()
            Unit
        }.`when`(activity).runOnUiThread(any())

        Mockito.doAnswer { invocation ->
            contentView = invocation.getArgument<View>(0)
            Unit
        }.`when`(activity).setContentView(any<View>())

        Mockito.`when`(activity.volumeControlStream).thenAnswer { volumeStream }
        Mockito.doAnswer { invocation ->
            volumeStream = invocation.getArgument<Int>(0)
            Unit
        }.`when`(activity).setVolumeControlStream(anyInt())
    }

    fun armSavedEndpointError(error: Error = StackOverflowError("savedEndpoint boom")) {
        savedEndpointError = error
        Mockito.doThrow(error).`when`(store).peek()
    }

    fun create() {
        created = true
        MainActivityLifecycleBridge.onCreate(activity, null)
    }

    fun resume() {
        MainActivityLifecycleBridge.onResume(activity)
    }

    fun launch() {
        create()
        resume()
    }

    fun pause() {
        MainActivityLifecycleBridge.onPause(activity)
    }

    fun destroy() {
        destroyed = true
        MainActivityLifecycleBridge.onDestroy(activity)
    }

    fun deliverAction(action: String, extra: (Intent) -> Unit = {}) {
        val intent = Mockito.mock(Intent::class.java)
        Mockito.`when`(intent.action).thenReturn(action)
        Mockito.`when`(intent.getIntExtra(any<String>(), anyInt())).thenAnswer { invocation ->
            invocation.getArgument<Int>(1)
        }
        Mockito.`when`(intent.getFloatExtra(any<String>(), anyFloat())).thenAnswer { invocation ->
            invocation.getArgument<Float>(1)
        }
        Mockito.`when`(intent.getStringExtra(any<String>())).thenReturn(null)
        extra(intent)
        val receiver = registeredReceivers.lastOrNull()?.first ?: error("no receiver registered")
        receiver.onReceive(activity, intent)
    }

    fun deliverLiveState(state: String, detail: String? = null) {
        val intent = Mockito.mock(Intent::class.java)
        Mockito.`when`(intent.action).thenReturn(WakeWordService.ACTION_LIVE_STATE)
        Mockito.`when`(intent.getStringExtra(WakeWordService.EXTRA_LIVE_STATE)).thenReturn(state)
        Mockito.`when`(intent.getStringExtra(WakeWordService.EXTRA_LIVE_DETAIL)).thenReturn(detail)
        deliver(intent)
    }

    fun deliverDetection(count: Int, score: Float) {
        val intent = Mockito.mock(Intent::class.java)
        Mockito.`when`(intent.action).thenReturn(WakeWordService.ACTION_DETECTED)
        Mockito.`when`(intent.getIntExtra(any<String>(), anyInt())).thenReturn(count)
        Mockito.`when`(intent.getFloatExtra(any<String>(), anyFloat())).thenReturn(score)
        deliver(intent)
    }

    fun deliver(intent: Intent, receiver: BroadcastReceiver? = registeredReceivers.lastOrNull()?.first) {
        receiver?.onReceive(activity, intent)
    }

    val textRecords: List<Pair<TextView, ViewState>>
        get() = viewRecords.filter { it.first is TextView }.map { it.first as TextView to it.second }

    val editRecords: List<Pair<EditText, ViewState>>
        get() = viewRecords.filter { it.first is EditText }.map { it.first as EditText to it.second }

    val buttonRecords: List<Pair<Button, ViewState>>
        get() = viewRecords
            .filter { it.first is Button && it.first !is CheckBox }
            .map { it.first as Button to it.second }

    val seekRecords: List<Pair<SeekBar, ViewState>>
        get() = viewRecords.filter { it.first is SeekBar }.map { it.first as SeekBar to it.second }

    fun state(view: View): ViewState = viewRecords.first { it.first === view }.second

    val checkRecords: List<Pair<CheckBox, ViewState>>
        get() = viewRecords.filter { it.first is CheckBox }.map { it.first as CheckBox to it.second }

    fun texts(): List<CharSequence?> = textRecords.map { it.second.text }

    fun textView(text: String): TextView =
        textRecords.firstOrNull { it.second.text?.toString() == text }?.first
            ?: error("no TextView with text '$text' in ${texts()}")

    fun hasText(text: String): Boolean = texts().any { it?.toString() == text }

    fun string(resId: Int): String = strings[resId] ?: "string:$resId"

    fun button(text: String): Button =
        buttonRecords.firstOrNull { it.second.text?.toString() == text }?.first
            ?: error("no Button with text '$text' in ${buttonRecords.map { it.second.text }}")

    fun click(view: View) {
        val record = viewRecords.firstOrNull { it.first === view }
            ?: error("view not built by harness")
        record.second.click?.onClick(view) ?: error("view has no click listener")
    }

    fun clickButton(text: String) = click(button(text))

    fun editText(hint: String): EditText =
        editRecords.firstOrNull { it.second.hint?.toString() == hint }?.first
            ?: error("no EditText with hint '$hint' in ${editRecords.map { it.second.hint }}")

    fun editState(view: EditText): ViewState =
        viewRecords.first { it.first === view }.second

    fun checkBox(text: String): CheckBox =
        checkRecords.firstOrNull { it.second.text?.toString() == text }?.first
            ?: error("no CheckBox with text '$text' in ${checkRecords.map { it.second.text }}")

    fun dialogState(dialog: AlertDialog): DialogState =
        dialogRecords.first { it.first === dialog }.second

    val dialogs: List<AlertDialog> get() = dialogRecords.map { it.first }

    override fun close() {
        constructions.reversed().forEach { runCatching { it.close() } }
        runCatching { secure.close() }
        runCatching { CoreLink.release() }
        CoreLink.resetForTest()
        runCatching { tempDir.deleteRecursively() }
    }

    companion object {
        const val PACKAGE = "app.tsukumo.live"
    }
}
