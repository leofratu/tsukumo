package app.tsukumo.live.wakeword

import android.app.Notification
import android.app.NotificationManager
import android.app.NotificationChannel
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.media.AudioRecord
import android.media.ToneGenerator
import android.os.Handler
import android.os.PowerManager
import android.os.SystemClock
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.WakeAckPlayer
import app.tsukumo.live.WakeWordConfirmation
import app.tsukumo.live.WakeWordDecision
import app.tsukumo.live.WakeWordEngine
import app.tsukumo.live.WakeWordService
import app.tsukumo.live.core.CoreCoordinator
import app.tsukumo.live.core.CoreLink
import app.tsukumo.live.escucha.ListeningStatus
import app.tsukumo.live.webrtc.CoreSignalingClient
import app.tsukumo.live.core.EnrollmentStore
import app.tsukumo.live.core.LiveEventsClient
import app.tsukumo.live.core.StoredEnrollment
import app.tsukumo.live.core.TokenCipher
import app.tsukumo.live.reminders.ReminderRuntime
import app.tsukumo.live.webrtc.LiveSessionStateMachine
import app.tsukumo.live.webrtc.LiveWebRtcSession
import app.tsukumo.live.webrtc.StubSignalingClient
import org.json.JSONObject
import org.junit.After
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.anyFloat
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito
import org.mockito.MockedConstruction
import org.mockito.MockedStatic
import java.io.File
import java.nio.file.Files
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal fun awaitUntil(what: String, timeoutMs: Long = 8_000L, condition: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (System.nanoTime() < deadline) {
        if (condition()) return
        Thread.sleep(5)
    }
    throw AssertionError("timeout esperando: $what")
}

internal val harnessClockSeed = AtomicLong(0L)

internal fun enrolled(
    token: String = "ab".repeat(32),
    baseUrl: String = "https://127.0.0.1:8443",
    pin: String = "sha256/" + "A".repeat(43) + "=",
    revoked: Boolean = false,
): StoredEnrollment = StoredEnrollment(
    baseUrl = java.net.URL(baseUrl),
    pin = pin,
    token = token,
    revoked = revoked,
)

internal fun anyPcm(): ByteArray = Mockito.any(ByteArray::class.java) ?: ByteArray(0)

internal fun liveResult(
    ok: Boolean = true,
    detectorStopped: Boolean = false,
    error: String? = null,
    sessionId: String? = "live-session",
): LiveWebRtcSession.SessionResult = LiveWebRtcSession.SessionResult(
    ok = ok,
    sessionId = sessionId,
    detectorStopped = detectorStopped,
    error = error,
    report = JSONObject(),
)

internal fun detectionOnFirstRead(score: Float = 0.9f): (EngineControl) -> Unit = { control ->
    var reads = 0
    control.process = { _, _ ->
        reads++
        if (reads == 1) {
            control.score = score
            control.inferenceCounter.incrementAndGet()
            score
        } else {
            null
        }
    }
}

abstract class WakeWordServiceTestBase {
    @After
    fun cleanWakeWordGlobalState() {
        runCatching { ReminderRuntime.stopPolling() }
        CoreLink.resetForTest()
        val dirty = buildList {
            if (ListeningStatus.isRunning) add("isRunning=true")
            if (ListeningStatus.restartPending) add("restartPending=true")
            if (ListeningStatus.isLiveSessionActive) add("liveActiva=true")
            if (ListeningStatus.lastLiveDetail != null) add("lastLiveDetail=${ListeningStatus.lastLiveDetail}")
        }
        if (dirty.isNotEmpty()) {
            throw AssertionError("estado global de WakeWordService sin restaurar: ${dirty.joinToString()}")
        }
    }
}

internal fun verification(block: () -> Unit): MockedStatic.Verification =
    object : MockedStatic.Verification {
        override fun apply() = block()
    }

private class HookedThreadPoolExecutor(
    private val hook: () -> (() -> Unit)?,
    factory: ThreadFactory,
) : ThreadPoolExecutor(
    1,
    1,
    0L,
    TimeUnit.MILLISECONDS,
    LinkedBlockingQueue(),
    factory,
) {
    override fun execute(command: Runnable) {
        hook()?.invoke()
        super.execute(command)
    }
}

internal class FakePrefs(initial: Map<String, Any?> = emptyMap()) : SharedPreferences {
    val values = LinkedHashMap<String, Any?>(initial)
    private val listeners = CopyOnWriteArrayList<SharedPreferences.OnSharedPreferenceChangeListener>()
    @Volatile var onChanged: ((String) -> Unit)? = null

    val registeredListeners: List<SharedPreferences.OnSharedPreferenceChangeListener>
        get() = listeners.toList()

    override fun getAll(): MutableMap<String, *> = synchronized(this) { LinkedHashMap(values) }
    override fun getString(key: String, defValue: String?): String? =
        synchronized(this) { if (values.containsKey(key)) values[key] as? String ?: defValue else defValue }
    override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
        synchronized(this) {
            if (values.containsKey(key)) {
                @Suppress("UNCHECKED_CAST")
                values[key] as? MutableSet<String> ?: defValues
            } else {
                defValues
            }
        }
    override fun getInt(key: String, defValue: Int): Int =
        synchronized(this) { if (values.containsKey(key)) values[key] as? Int ?: defValue else defValue }
    override fun getLong(key: String, defValue: Long): Long =
        synchronized(this) { if (values.containsKey(key)) values[key] as? Long ?: defValue else defValue }
    override fun getFloat(key: String, defValue: Float): Float =
        synchronized(this) { if (values.containsKey(key)) values[key] as? Float ?: defValue else defValue }
    override fun getBoolean(key: String, defValue: Boolean): Boolean =
        synchronized(this) { if (values.containsKey(key)) values[key] as? Boolean ?: defValue else defValue }
    override fun contains(key: String): Boolean = synchronized(this) { values.containsKey(key) }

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
            applyChanges()
            return true
        }
        override fun apply() {
            applyChanges()
        }
        private fun applyChanges() {
            val changed = LinkedHashSet<String>()
            synchronized(this@FakePrefs) {
                if (cleared) {
                    changed += values.keys
                    values.clear()
                }
                removed.forEach { if (values.remove(it) != null) changed += it }
                pending.forEach { (key, value) ->
                    if (values[key] != value) changed += key
                    values[key] = value
                }
            }
            for (key in changed) {
                for (listener in listeners.toList()) {
                    listener.onSharedPreferenceChanged(this@FakePrefs, key)
                }
                onChanged?.invoke(key)
            }
        }
    }

    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) {
        if (listener != null) listeners.add(listener)
    }

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) {
        listeners.remove(listener)
    }
}

internal class IntentData(var action: String?) {
    var packageName: String? = null
    val extras = LinkedHashMap<String, Any?>()
}

internal class IntentRecorder {
    private val data = IdentityHashMap<Intent, IntentData>()

    fun register(intent: Intent, initial: IntentData): IntentData {
        synchronized(data) { data[intent] = initial }
        return initial
    }

    fun of(intent: Intent): IntentData =
        synchronized(data) { data[intent] ?: error("intent desconocido: $intent") }

    fun configure(intent: Intent, initialAction: String?): IntentData {
        val state = register(intent, IntentData(initialAction))
        Mockito.`when`(intent.action).thenAnswer { state.action }
        Mockito.`when`(intent.`package`).thenAnswer { state.packageName }
        Mockito.`when`(intent.setAction(any())).thenAnswer {
            state.action = it.getArgument<String?>(0)
            intent
        }
        Mockito.`when`(intent.setPackage(any())).thenAnswer {
            state.packageName = it.getArgument(0)
            intent
        }
        Mockito.`when`(intent.putExtra(anyString(), any<String>())).thenAnswer {
            state.extras[it.getArgument<String>(0)] = it.getArgument<String?>(1)
            intent
        }
        Mockito.`when`(intent.putExtra(anyString(), anyInt())).thenAnswer {
            state.extras[it.getArgument<String>(0)] = it.getArgument<Int>(1)
            intent
        }
        Mockito.`when`(intent.putExtra(anyString(), anyFloat())).thenAnswer {
            state.extras[it.getArgument<String>(0)] = it.getArgument<Float>(1)
            intent
        }
        Mockito.`when`(intent.putExtra(anyString(), anyBoolean())).thenAnswer {
            state.extras[it.getArgument<String>(0)] = it.getArgument<Boolean>(1)
            intent
        }
        Mockito.`when`(intent.getStringExtra(anyString())).thenAnswer {
            state.extras[it.getArgument<String>(0)] as? String
        }
        Mockito.`when`(intent.getIntExtra(anyString(), anyInt())).thenAnswer {
            state.extras[it.getArgument<String>(0)] as? Int ?: it.getArgument<Int>(1)
        }
        Mockito.`when`(intent.getFloatExtra(anyString(), anyFloat())).thenAnswer {
            state.extras[it.getArgument<String>(0)] as? Float ?: it.getArgument<Float>(1)
        }
        Mockito.`when`(intent.getBooleanExtra(anyString(), anyBoolean())).thenAnswer {
            state.extras[it.getArgument<String>(0)] as? Boolean ?: it.getArgument<Boolean>(1)
        }
        return state
    }

    fun newIntent(action: String? = null): Intent {
        val intent = Mockito.mock(Intent::class.java)
        configure(intent, action)
        return intent
    }
}

internal class NotificationRecord(
    val builder: Notification.Builder,
    val notification: Notification,
) {
    var title: String? = null
    var text: String? = null
    var smallIcon: Int? = null
    var ongoing: Boolean? = null
    var autoCancel: Boolean? = null
    var contentIntent: PendingIntent? = null
    val actions = CopyOnWriteArrayList<Notification.Action>()
}

internal class PendingIntentRecord(
    val kind: String,
    val requestCode: Int,
    val pendingIntent: PendingIntent,
) {
    @Volatile var intent: Intent? = null
    @Volatile var flags = 0
}

internal class ReceiverRegistration(
    val receiver: BroadcastReceiver,
    val filter: IntentFilter?,
    val permission: String?,
    val flags: Int?,
)

internal class ReadFeed {
    sealed interface Step {
        data class Bytes(val data: ByteArray) : Step
        data class Return(val code: Int) : Step
        data class Fail(val error: Throwable) : Step
    }

    private val lock = java.lang.Object()
    private val steps = ArrayDeque<Step>()
    private var stopped = false
    val readCount = AtomicInteger(0)
    val blocked = AtomicBoolean(false)

    fun push(step: Step) {
        synchronized(lock) {
            steps.addLast(step)
            lock.notifyAll()
        }
    }

    fun pushPcm(bytes: Int, first: Int = 1) {
        push(Step.Bytes(ByteArray(bytes) { ((it + first) % 251).toByte() }))
    }

    fun pushReads(count: Int, bytes: Int) {
        repeat(count) { pushPcm(bytes, it + 1) }
    }

    // readCount sube antes de que el servicio procese lo leído. El bloque n ya
    // está procesado cuando el hilo queda bloqueado pidiendo el siguiente.
    fun processed(reads: Int): Boolean = readCount.get() == reads && blocked.get()

    fun stop() {
        synchronized(lock) {
            stopped = true
            lock.notifyAll()
        }
    }

    fun read(dest: ByteArray, offset: Int, length: Int): Int {
        val step = synchronized(lock) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (steps.isEmpty() && !stopped) {
                blocked.set(true)
                val remainingMs = (deadline - System.nanoTime()) / 1_000_000
                if (remainingMs <= 0) {
                    blocked.set(false)
                    throw IllegalStateException("AudioRecord.read espero demasiado")
                }
                lock.wait(remainingMs)
            }
            blocked.set(false)
            if (steps.isEmpty()) return -3
            steps.removeFirst()
        }
        readCount.incrementAndGet()
        return when (step) {
            is Step.Bytes -> {
                val count = minOf(length, step.data.size)
                System.arraycopy(step.data, 0, dest, offset, count)
                count
            }
            is Step.Return -> step.code
            is Step.Fail -> throw step.error
        }
    }
}

internal class RecordControl(private val suppliedRecord: AudioRecord? = null) {
    val feed = ReadFeed()
    @Volatile var initialized = true
    @Volatile var reportRecording = true
    @Volatile var unblockOnStop = true
    @Volatile var startError: Throwable? = null
    @Volatile var stopError: Throwable? = null
    @Volatile var releaseError: Throwable? = null
    val startCalls = AtomicInteger(0)
    val stopCalls = AtomicInteger(0)
    val releaseCalls = AtomicInteger(0)
    private val started = AtomicBoolean(false)
    val record: AudioRecord = suppliedRecord ?: Mockito.mock(AudioRecord::class.java)

    @Volatile var log: (String) -> Unit = {}

    init {
        Mockito.`when`(record.state).thenAnswer {
            if (initialized) AudioRecord.STATE_INITIALIZED else AudioRecord.STATE_UNINITIALIZED
        }
        Mockito.`when`(record.recordingState).thenAnswer {
            if (started.get() && reportRecording) {
                AudioRecord.RECORDSTATE_RECORDING
            } else {
                AudioRecord.RECORDSTATE_STOPPED
            }
        }
        Mockito.doAnswer {
            startCalls.incrementAndGet()
            startError?.let { throw it }
            started.set(true)
            Unit
        }.`when`(record).startRecording()
        Mockito.doAnswer {
            stopCalls.incrementAndGet()
            log("record.stop")
            if (unblockOnStop) feed.stop()
            stopError?.let { throw it }
            Unit
        }.`when`(record).stop()
        Mockito.doAnswer {
            releaseCalls.incrementAndGet()
            log("record.release")
            releaseError?.let { throw it }
            Unit
        }.`when`(record).release()
        Mockito.`when`(record.read(any<ByteArray>(), anyInt(), anyInt())).thenAnswer { inv ->
            val dest = inv.getArgument<ByteArray>(0)
            val offset = inv.getArgument<Int>(1)
            val length = inv.getArgument<Int>(2)
            feed.read(dest, offset, length)
        }
    }
}

internal class EngineControl(
    val decision: WakeWordDecision,
    suppliedEngine: WakeWordEngine? = null,
) {
    val inferenceCounter = AtomicInteger(0)
    val resetCalls = AtomicInteger(0)
    val closeCalls = AtomicInteger(0)
    val processCalls = AtomicInteger(0)
    @Volatile var score = 0f
    @Volatile var confirmation: WakeWordConfirmation? = null
    @Volatile var processError: Throwable? = null
    @Volatile var closeError: Throwable? = null
    var process: (ByteArray, Int) -> Float? = { _, _ -> null }
    val engine: WakeWordEngine = suppliedEngine ?: Mockito.mock(WakeWordEngine::class.java)

    @Volatile var log: (String) -> Unit = {}

    init {
        Mockito.`when`(engine.inferenceCount).thenAnswer { inferenceCounter.get() }
        Mockito.`when`(engine.lastScore).thenAnswer { score }
        Mockito.`when`(engine.confirmation).thenAnswer { confirmation }
        Mockito.`when`(engine.processPcm(anyPcm(), anyInt())).thenAnswer { inv ->
            processCalls.incrementAndGet()
            processError?.let { throw it }
            process(inv.getArgument(0), inv.getArgument(1))
        }
        Mockito.doAnswer {
            resetCalls.incrementAndGet()
            Unit
        }.`when`(engine).reset()
        Mockito.doAnswer {
            closeCalls.incrementAndGet()
            log("engine.close")
            closeError?.let { throw it }
            Unit
        }.`when`(engine).close()
    }
}

internal class ToneControl(suppliedPlayer: WakeAckPlayer? = null) {
    val playCalls = AtomicInteger(0)
    val releaseCalls = AtomicInteger(0)
    @Volatile var releaseError: Throwable? = null
    val player: WakeAckPlayer = suppliedPlayer ?: Mockito.mock(WakeAckPlayer::class.java)

    @Volatile var log: (String) -> Unit = {}

    init {
        Mockito.doAnswer {
            playCalls.incrementAndGet()
            Unit
        }.`when`(player).play()
        Mockito.doAnswer {
            releaseCalls.incrementAndGet()
            log("tone.release")
            releaseError?.let { throw it }
            Unit
        }.`when`(player).release()
    }
}

internal class LiveSessionRecord(
    val mock: LiveWebRtcSession,
    val context: Context,
    val config: LiveWebRtcSession.Config,
    val frameSource: Any,
    val signalingClient: Any,
    val stateMachine: LiveSessionStateMachine,
    val onStopDetector: () -> Unit,
    val onStatus: (String) -> Unit,
) {
    val closeReasons = CopyOnWriteArrayList<String>()
    val pendingCloseIds = CopyOnWriteArrayList<String>()
    @Volatile var sessionId: String? = "live-session"
}

internal class CoreClientRecord(
    val stubUrls: CopyOnWriteArrayList<String> = CopyOnWriteArrayList(),
    val coreArgs: CopyOnWriteArrayList<List<Any?>> = CopyOnWriteArrayList(),
    val listeners: CopyOnWriteArrayList<LiveEventsClient.Listener> = CopyOnWriteArrayList(),
)

private data class MakerRequest(
    val name: String?,
    val runnable: Runnable,
    val factory: ThreadFactory?,
)

internal class WakeWordServiceHarness(
    initialPrefs: Map<String, Any?> = emptyMap(),
) : AutoCloseable {
    val clock = AtomicLong(harnessClockSeed.addAndGet(10_000_000L))
    @Volatile var clockAutoAdvance: Long = 0L
    val prefs = FakePrefs(
        mapOf(
            Settings.KEY_DEVICE_PROTECTED_MIGRATED to true,
            Settings.KEY_LISTENING_REQUESTED to false,
            Settings.KEY_RECORDING_ENABLED to true,
        ) + initialPrefs,
    )
    val appContext: Context = Mockito.mock(Context::class.java)
    val tempDir: File = Files.createTempDirectory("wws-test").toFile()
    val intents = IntentRecorder()
    val notifications = CopyOnWriteArrayList<NotificationRecord>()
    val notifyCalls = CopyOnWriteArrayList<Pair<Int, Notification>>()
    val cancelledIds = CopyOnWriteArrayList<Int>()
    val createdChannels = CopyOnWriteArrayList<String>()
    val notificationManager: NotificationManager = Mockito.mock(NotificationManager::class.java)
    val powerManager: PowerManager = Mockito.mock(PowerManager::class.java)
    val wakeLocks = CopyOnWriteArrayList<PowerManager.WakeLock>()
    val wakeLockReleases = CopyOnWriteArrayList<AtomicInteger>()
    val broadcasts = CopyOnWriteArrayList<Intent>()
    val receivers = CopyOnWriteArrayList<ReceiverRegistration>()
    val unregistered = CopyOnWriteArrayList<BroadcastReceiver>()
    val stopSelfCalls = AtomicInteger(0)
    val startForegroundCalls = CopyOnWriteArrayList<Triple<Int, Notification?, Int>>()
    val stopForegroundCalls = CopyOnWriteArrayList<Int>()
    val recordControls = CopyOnWriteArrayList<RecordControl>()
    val engineControls = CopyOnWriteArrayList<EngineControl>()
    val toneControls = CopyOnWriteArrayList<ToneControl>()
    /** Every microphone resource freed, in call order; `#n` is the creation index. */
    val releaseLog = CopyOnWriteArrayList<String>()
    val errorToneTypes = CopyOnWriteArrayList<Int>()
    val liveSessions = CopyOnWriteArrayList<LiveSessionRecord>()
    val liveRunFinished = AtomicInteger(0)
    val coreClients = CoreClientRecord()
    val handlerDelayed = CopyOnWriteArrayList<Pair<Long, Runnable>>()
    val handlerPosted = CopyOnWriteArrayList<Runnable>()
    val handlerRemoved = CopyOnWriteArrayList<Runnable>()

    @Volatile var micGranted = true
    @Volatile var refuseStartForeground: ((Int) -> Throwable?)? = null
    @Volatile var recordConstructionError: Throwable? = null
    @Volatile var engineConstructionError: Throwable? = null
    @Volatile var wakeAckConstructionError: RuntimeException? = null
    @Volatile var newWakeLockError: RuntimeException? = null
    @Volatile var wakeLockAcquireError: RuntimeException? = null
    @Volatile var newWakeLockHook: (() -> Unit)? = null
    @Volatile var registerReceiverError: Throwable? = null
    @Volatile var threadStartFailure: Throwable? = null
    @Volatile var handlerPostError: Throwable? = null
    @Volatile var systemServiceError: Throwable? = null
    @Volatile var unregisterReceiverError: Throwable? = null
    @Volatile var sendBroadcastFailure: ((Intent) -> Throwable?)? = null
    @Volatile var notificationNotifyError: Throwable? = null
    @Volatile var onNotificationNotify: (() -> Unit)? = null
    @Volatile var onRemoveCallbacks: ((Runnable) -> Unit)? = null
    @Volatile var fileExecutorExecuteHook: (() -> Unit)? = null
    @Volatile var wakeLockHeldValue: Boolean? = null
    @Volatile var skipThreadJoin: Boolean = false
    @Volatile var closeTimeoutMs: Long = 8_000L
    @Volatile var notificationChannelError: Throwable? = null
    @Volatile var filesDirOverride: File? = null
    @Volatile var recordSetup: (RecordControl) -> Unit = {}
    @Volatile var engineSetup: (EngineControl) -> Unit = {}
    @Volatile var toneSetup: (ToneControl) -> Unit = {}
    @Volatile var liveRun: (LiveSessionRecord) -> LiveWebRtcSession.SessionResult = { rec ->
        rec.stateMachine.resetToIdle("mock done")
        LiveWebRtcSession.SessionResult(
            ok = true,
            sessionId = rec.sessionId,
            detectorStopped = false,
            error = null,
            report = JSONObject(),
        )
    }
    @Volatile var onRegisterReceiver: (ReceiverRegistration) -> Unit = {}

    private val scopes = CopyOnWriteArrayList<AutoCloseable>()
    private val realThreads = CopyOnWriteArrayList<Thread>()
    private val makerQueue = LinkedBlockingQueue<MakerRequest>()
    private val makerResults = LinkedBlockingQueue<Thread>()
    private val threadMaker: Thread by lazy {
        Thread({
            try {
                while (true) {
                    val request = makerQueue.take()
                    val created = if (request.factory != null) {
                        request.factory.newThread(request.runnable)
                    } else {
                        Thread(request.runnable, request.name ?: "harness-thread")
                    }
                    created.isDaemon = true
                    makerResults.put(created)
                }
            } catch (_: InterruptedException) {
                Unit
            }
        }, "harness-thread-maker").apply {
            isDaemon = true
            start()
        }
    }
    private val notificationsLock = Any()
    private val mainHandlerRef = AtomicReference<Handler?>()
    private var destroyed = false
    private var closed = false

    val service: WakeWordService
    private val notificationScope: MockedConstruction<Notification.Builder>
    private val actionBuilderScope: MockedConstruction<Notification.Action.Builder>
    private val intentScope: MockedConstruction<Intent>
    private val threadScope: MockedConstruction<Thread>
    private val audioRecordScope: MockedConstruction<AudioRecord>
    private val engineScope: MockedConstruction<WakeWordEngine>
    private val wakeAckScope: MockedConstruction<WakeAckPlayer>
    private val clockScope: MockedStatic<SystemClock>
    private val pendingIntentScope: MockedStatic<PendingIntent>
    private val pendingIntents = ConcurrentHashMap<Pair<String, Int>, PendingIntentRecord>()
    val actionIntents = ConcurrentHashMap<Notification.Action, PendingIntent>()
    val channelImportances = CopyOnWriteArrayList<Int>()

    fun recordOf(pendingIntent: PendingIntent?): PendingIntentRecord? =
        pendingIntents.values.singleOrNull { it.pendingIntent === pendingIntent }

    init {
        val appFilesDir = File(tempDir, "app-files").apply { mkdirs() }
        Mockito.`when`(appContext.applicationContext).thenReturn(appContext)
        Mockito.`when`(appContext.isDeviceProtectedStorage).thenReturn(true)
        Mockito.`when`(appContext.filesDir).thenReturn(appFilesDir)
        Mockito.`when`(appContext.getSharedPreferences(Settings.PREFS, Context.MODE_PRIVATE))
            .thenReturn(prefs)
        Mockito.`when`(appContext.getSharedPreferences(anyString(), anyInt())).thenReturn(prefs)
        Mockito.`when`(appContext.getSystemService(anyString())).thenAnswer {
            throw IllegalStateException("reminder runtime unavailable in this test")
        }
        Mockito.`when`(notificationManager.notify(anyInt(), any<Notification>())).thenAnswer { inv ->
            notificationNotifyError?.let { throw it }
            notifyCalls += inv.getArgument<Int>(0) to inv.getArgument(1)
            onNotificationNotify?.let { hook ->
                onNotificationNotify = null
                hook()
            }
            Unit
        }
        Mockito.`when`(notificationManager.cancel(anyInt())).thenAnswer { inv ->
            cancelledIds += inv.getArgument<Int>(0)
            Unit
        }
        Mockito.doAnswer { inv ->
            notificationChannelError?.let { throw it }
            val channel = inv.getArgument<NotificationChannel>(0)
            createdChannels += channel.id
            channelImportances += channel.importance
            Unit
        }.`when`(notificationManager).createNotificationChannel(any())

        Mockito.`when`(powerManager.newWakeLock(anyInt(), anyString())).thenAnswer {
            newWakeLockError?.let { throw it }
            newWakeLockHook?.invoke()
            val held = AtomicBoolean(false)
            val acquires = AtomicInteger(0)
            val releases = AtomicInteger(0)
            val lock = Mockito.mock(PowerManager.WakeLock::class.java)
            val index = wakeLocks.size
            Mockito.`when`(lock.isHeld).thenAnswer { wakeLockHeldValue ?: held.get() }
            Mockito.doAnswer {
                wakeLockAcquireError?.let { throw it }
                acquires.incrementAndGet()
                held.set(true)
                Unit
            }.`when`(lock).acquire()
            Mockito.doAnswer {
                releases.incrementAndGet()
                releaseLog += "wakeLock.release#$index"
                held.set(false)
                Unit
            }.`when`(lock).release()
            wakeLocks += lock
            wakeLockReleases += releases
            lock
        }

        clockScope = Mockito.mockStatic(SystemClock::class.java)
        scopes += clockScope
        clockScope.`when`<Any>(verification { SystemClock.elapsedRealtime() })
            .thenAnswer { clock.addAndGet(clockAutoAdvance) }
        pendingIntentScope = installPendingIntents()
        scopes += pendingIntentScope
        scopes += installChannels()

        val handlerScope = Mockito.mockConstruction(Handler::class.java) { mock, _ ->
            mainHandlerRef.set(mock)
            Mockito.`when`(mock.post(any())).thenAnswer { inv ->
                handlerPostError?.let { throw it }
                handlerPosted += inv.getArgument<Runnable>(0)
                true
            }
            Mockito.`when`(mock.postDelayed(any(), anyLong())).thenAnswer { inv ->
                handlerDelayed += inv.getArgument<Long>(1) to inv.getArgument<Runnable>(0)
                true
            }
            Mockito.doAnswer { inv ->
                val runnable = inv.getArgument<Runnable>(0)
                onRemoveCallbacks?.invoke(runnable)
                handlerRemoved += runnable
                handlerPosted.removeIf { it === runnable }
                handlerDelayed.removeIf { it.second === runnable }
                Unit
            }.`when`(mock).removeCallbacks(any())
        }
        scopes += handlerScope

        threadMaker
        val executorNumber = AtomicInteger(1)
        val executorsScope = Mockito.mockStatic(
            java.util.concurrent.Executors::class.java,
            Mockito.CALLS_REAL_METHODS,
        )
        executorsScope.`when`<Any>(verification {
            java.util.concurrent.Executors.newSingleThreadExecutor(any<ThreadFactory>())
        }).thenAnswer { inv ->
            val original = inv.getArgument<ThreadFactory>(0)
            val factory = ThreadFactory { runnable ->
                makerQueue.put(MakerRequest(null, wrapExecutorTask(runnable), original))
                makerResults.poll(8, TimeUnit.SECONDS)
                    ?: throw AssertionError("no se pudo crear hilo del executor")
            }
            val which = executorNumber.getAndIncrement()
            if (which == 1) {
                HookedThreadPoolExecutor({ fileExecutorExecuteHook }, factory)
            } else {
                ThreadPoolExecutor(
                    1,
                    1,
                    0L,
                    TimeUnit.MILLISECONDS,
                    LinkedBlockingQueue(),
                    factory,
                )
            }
        }
        val spy = Mockito.mock(
            WakeWordService::class.java,
            Mockito.withSettings().useConstructor().defaultAnswer(Mockito.CALLS_REAL_METHODS),
        )
        executorsScope.close()
        service = spy
        Mockito.doReturn(appContext).`when`(spy).applicationContext
        Mockito.doReturn(Mockito.mock(android.content.res.AssetManager::class.java)).`when`(spy).assets
        Mockito.doReturn("app.tsukumo.live").`when`(spy).packageName
        Mockito.doAnswer { filesDirOverride ?: tempDir }.`when`(spy).getFilesDir()
        Mockito.doAnswer {
            if (micGranted) android.content.pm.PackageManager.PERMISSION_GRANTED else android.content.pm.PackageManager.PERMISSION_DENIED
        }.`when`(spy).checkSelfPermission(anyString())
        Mockito.doAnswer { resource(it.getArgument(0)) }.`when`(spy).getString(anyInt())
        Mockito.doAnswer { inv ->
            val id = inv.getArgument<Int>(0)
            val args = inv.arguments.drop(1)
            resource(id) + ":" + args.joinToString(",")
        }.`when`(spy).getString(anyInt(), any())
        Mockito.doAnswer {
            systemServiceError?.let { throw it }
            if (it.getArgument<Any>(0) == Context.NOTIFICATION_SERVICE ||
                it.getArgument<Any>(0) == "notification"
            ) {
                notificationManager
            } else {
                powerManager
            }
        }.`when`(spy).getSystemService(anyString())
        Mockito.doAnswer { inv ->
            systemServiceError?.let { throw it }
            inv.getArgument<Class<*>>(0).let { cls ->
                if (cls == NotificationManager::class.java) notificationManager else powerManager
            }
        }.`when`(spy).getSystemService(any<Class<*>>())
        Mockito.doAnswer { inv ->
            val call = startForegroundCalls.size + 1
            val id = inv.getArgument<Int>(0)
            val notif = inv.getArgument<Notification?>(1)
            val type = inv.getArgument<Int>(2)
            startForegroundCalls += Triple(id, notif, type)
            refuseStartForeground?.invoke(call)?.let { throw it }
            Unit
        }.`when`(spy).startForeground(anyInt(), any(), anyInt())
        Mockito.doAnswer { inv ->
            stopForegroundCalls += inv.getArgument<Int>(0)
            Unit
        }.`when`(spy).stopForeground(anyInt())
        Mockito.doAnswer {
            stopSelfCalls.incrementAndGet()
            Unit
        }.`when`(spy).stopSelf()
        Mockito.doAnswer { inv ->
            registerReceiverError?.let { throw it }
            val registration = ReceiverRegistration(
                inv.getArgument(0),
                inv.getArgument(1),
                inv.arguments.getOrNull(2) as? String,
                inv.arguments.getOrNull(4) as? Int,
            )
            receivers += registration
            onRegisterReceiver(registration)
            null
        }.`when`(spy).registerReceiver(any(), any(), any(), any(), anyInt())
        Mockito.doAnswer { inv ->
            registerReceiverError?.let { throw it }
            val registration = ReceiverRegistration(
                inv.getArgument(0),
                inv.getArgument(1),
                inv.arguments.getOrNull(2) as? String,
                null,
            )
            receivers += registration
            onRegisterReceiver(registration)
            null
        }.`when`(spy).registerReceiver(any(), any(), any(), any())
        Mockito.doAnswer { inv ->
            registerReceiverError?.let { throw it }
            val registration = ReceiverRegistration(inv.getArgument(0), inv.getArgument(1), null, null)
            receivers += registration
            onRegisterReceiver(registration)
            null
        }.`when`(spy).registerReceiver(any(), any())
        Mockito.doAnswer { inv ->
            unregisterReceiverError?.let { throw it }
            unregistered += inv.getArgument<BroadcastReceiver>(0)
            Unit
        }.`when`(spy).unregisterReceiver(any())
        Mockito.doAnswer { inv ->
            val intent = inv.getArgument<Intent>(0)
            sendBroadcastFailure?.invoke(intent)?.let { throw it }
            broadcasts += intent
            Unit
        }.`when`(spy).sendBroadcast(any())

        notificationScope = installNotificationBuilders()
        scopes += notificationScope
        actionBuilderScope = installActionBuilders()
        scopes += actionBuilderScope
        intentScope = installIntentMocks()
        scopes += intentScope
        threadScope = installThreadMocks()
        scopes += threadScope
        audioRecordScope = Mockito.mockConstruction(AudioRecord::class.java) { mock, _ ->
            recordConstructionError?.let { throw it }
            val control = RecordControl(mock)
            recordSetup(control)
            val index = recordControls.size
            control.log = { releaseLog += "$it#$index" }
            recordControls += control
        }
        scopes += audioRecordScope
        engineScope = Mockito.mockConstruction(WakeWordEngine::class.java) { mock, ctx ->
            engineConstructionError?.let { throw it }
            val decision = ctx.arguments()[1] as WakeWordDecision
            val control = EngineControl(decision, mock)
            engineSetup(control)
            val index = engineControls.size
            control.log = { releaseLog += "$it#$index" }
            engineControls += control
        }
        scopes += engineScope
        wakeAckScope = Mockito.mockConstruction(WakeAckPlayer::class.java) { mock, _ ->
            wakeAckConstructionError?.let { throw it }
            val control = ToneControl(mock)
            toneSetup(control)
            val index = toneControls.size
            control.log = { releaseLog += "$it#$index" }
            toneControls += control
        }
        scopes += wakeAckScope

        installCoreLink(loader = { null })
    }

    private fun installPendingIntents(): MockedStatic<PendingIntent> {
        val statics = Mockito.mockStatic(PendingIntent::class.java)
        statics.`when`<Any?>(verification {
            PendingIntent.getActivity(any(), anyInt(), any(), anyInt())
        }).thenAnswer { pendingIntent("activity", it.arguments) }
        statics.`when`<Any?>(verification {
            PendingIntent.getService(any(), anyInt(), any(), anyInt())
        }).thenAnswer { pendingIntent("service", it.arguments) }
        statics.`when`<Any?>(verification {
            PendingIntent.getBroadcast(any(), anyInt(), any(), anyInt())
        }).thenAnswer { pendingIntent("broadcast", it.arguments) }
        return statics
    }

    /**
     * El mismo tipo y request code dan el mismo objeto, y NO_CREATE no lo crea.
     * A diferencia de Android, no compara los intents con `filterEquals`.
     */
    private fun pendingIntent(kind: String, arguments: Array<Any?>): PendingIntent? {
        val requestCode = arguments[1] as Int
        val flags = arguments[3] as Int
        val key = kind to requestCode
        val record = if (flags and PendingIntent.FLAG_NO_CREATE != 0) {
            pendingIntents[key] ?: return null
        } else {
            pendingIntents.getOrPut(key) {
                PendingIntentRecord(kind, requestCode, Mockito.mock(PendingIntent::class.java))
            }
        }
        record.intent = arguments[2] as Intent?
        record.flags = flags
        return record.pendingIntent
    }

    private fun installChannels(): MockedConstruction<NotificationChannel> =
        Mockito.mockConstruction(NotificationChannel::class.java) { mock, ctx ->
            Mockito.`when`(mock.id).thenReturn(ctx.arguments()[0] as String)
            Mockito.`when`(mock.importance).thenReturn(ctx.arguments()[2] as Int)
        }

    private fun installNotificationBuilders(): MockedConstruction<Notification.Builder> =
        Mockito.mockConstruction(Notification.Builder::class.java) { mock, _ ->
            val record = NotificationRecord(mock, Mockito.mock(Notification::class.java))
            synchronized(notificationsLock) { notifications += record }
            Mockito.`when`(mock.setSmallIcon(anyInt())).thenAnswer {
                record.smallIcon = it.getArgument(0)
                mock
            }
            Mockito.`when`(mock.setContentTitle(any<CharSequence>())).thenAnswer {
                record.title = it.getArgument<CharSequence?>(0)?.toString()
                mock
            }
            Mockito.`when`(mock.setContentText(any<CharSequence>())).thenAnswer {
                record.text = it.getArgument<CharSequence?>(0)?.toString()
                mock
            }
            Mockito.`when`(mock.setContentIntent(any())).thenAnswer {
                record.contentIntent = it.getArgument(0)
                mock
            }
            Mockito.`when`(mock.setOngoing(anyBoolean())).thenAnswer {
                record.ongoing = it.getArgument(0)
                mock
            }
            Mockito.`when`(mock.setAutoCancel(anyBoolean())).thenAnswer {
                record.autoCancel = it.getArgument(0)
                mock
            }
            Mockito.`when`(mock.addAction(any())).thenAnswer {
                record.actions += it.getArgument<Notification.Action>(0)
                mock
            }
            Mockito.`when`(mock.build()).thenAnswer { record.notification }
        }

    private fun installActionBuilders(): MockedConstruction<Notification.Action.Builder> =
        Mockito.mockConstruction(Notification.Action.Builder::class.java) { mock, ctx ->
            val action = Mockito.mock(Notification.Action::class.java)
            (ctx.arguments()[2] as PendingIntent?)?.let { actionIntents[action] = it }
            Mockito.`when`(mock.build()).thenReturn(action)
        }

    private fun installIntentMocks(): MockedConstruction<Intent> =
        Mockito.mockConstruction(Intent::class.java) { mock, ctx ->
            val first = ctx.arguments().firstOrNull()
            val action = first as? String
            intents.configure(mock, action)
        }

    private fun installThreadMocks(): MockedConstruction<Thread> =
        Mockito.mockConstruction(Thread::class.java) { mock, ctx ->
            val args = ctx.arguments()
            val runnable = args.filterIsInstance<Runnable>().firstOrNull()
            val requestedName = args.filterIsInstance<String>().firstOrNull()
            val real = AtomicReference<Thread?>()
            val wrapped = AtomicBoolean(false)
            Mockito.`when`(mock.name).thenAnswer { real.get()?.name ?: requestedName.orEmpty() }
            Mockito.`when`(mock.isAlive).thenAnswer { real.get()?.isAlive ?: false }
            Mockito.`when`(mock.isDaemon).thenAnswer { true }
            Mockito.`when`(mock.isInterrupted).thenAnswer { real.get()?.isInterrupted ?: false }
            Mockito.doAnswer { Unit }.`when`(mock).setDaemon(anyBoolean())
            Mockito.doAnswer { inv ->
                real.get()?.name = inv.getArgument<String>(0) ?: requestedName.orEmpty()
                Unit
            }.`when`(mock).setName(anyString())
            Mockito.doAnswer { inv ->
                if (!skipThreadJoin) {
                    val timeout = inv.getArgument<Long>(0)
                    real.get()?.join(timeout)
                }
                Unit
            }.`when`(mock).join(anyLong())
            Mockito.doAnswer {
                real.get()?.join()
                Unit
            }.`when`(mock).join()
            Mockito.doAnswer {
                real.get()?.interrupt()
                Unit
            }.`when`(mock).interrupt()
            Mockito.doAnswer {
                threadStartFailure?.let { error ->
                    threadStartFailure = null
                    throw error
                }
                if (runnable != null && wrapped.compareAndSet(false, true)) {
                    val thread = startWrappedThread(requestedName ?: "thread", runnable)
                    real.set(thread)
                }
                Unit
            }.`when`(mock).start()
        }

    private fun wrapExecutorTask(runnable: Runnable): Runnable = Runnable {
        val staticClock = Mockito.mockStatic(SystemClock::class.java)
        staticClock.`when`<Any>(verification { SystemClock.elapsedRealtime() })
            .thenAnswer { clock.addAndGet(clockAutoAdvance) }
        try {
            runnable.run()
        } finally {
            runCatching { staticClock.close() }
        }
    }

    private fun startWrappedThread(name: String, runnable: Runnable): Thread {
        val wrapped = Runnable {
            val staticClock = Mockito.mockStatic(SystemClock::class.java)
            staticClock.`when`<Any>(verification { SystemClock.elapsedRealtime() })
                .thenAnswer { clock.addAndGet(clockAutoAdvance) }
            val runtimeScopes = mutableListOf<AutoCloseable>()
            runtimeScopes += installPendingIntents()
            runtimeScopes += installChannels()
            runtimeScopes += installNotificationBuilders()
            runtimeScopes += installActionBuilders()
            runtimeScopes += installIntentMocks()
            runtimeScopes += installThreadMocks()
            runtimeScopes += installLiveSessionMocks()
            runtimeScopes += installSignalingMocks()
            runtimeScopes += installToneMocks()
            try {
                runnable.run()
            } finally {
                for (scope in runtimeScopes.asReversed()) {
                    runCatching { scope.close() }
                }
                runCatching { staticClock.close() }
            }
        }
        makerQueue.put(MakerRequest(name, wrapped, null))
        val thread = makerResults.poll(8, TimeUnit.SECONDS)
            ?: throw AssertionError("no se pudo crear el hilo $name")
        realThreads += thread
        thread.start()
        return thread
    }

    private fun installToneMocks(): MockedConstruction<ToneGenerator> =
        Mockito.mockConstruction(ToneGenerator::class.java) { mock, _ ->
            Mockito.doAnswer { inv ->
                errorToneTypes += inv.getArgument<Int>(0)
                Unit
            }.`when`(mock).startTone(anyInt(), anyInt())
            Mockito.doAnswer { Unit }.`when`(mock).release()
        }

    fun nackTones(): Int = errorToneTypes.count { it == ToneGenerator.TONE_PROP_NACK }

    private fun installLiveSessionMocks(): MockedConstruction<LiveWebRtcSession> =
        Mockito.mockConstruction(LiveWebRtcSession::class.java) { mock, ctx ->
            val args = ctx.arguments()
            val record = LiveSessionRecord(
                mock = mock,
                context = args[0] as Context,
                config = args[1] as LiveWebRtcSession.Config,
                frameSource = args[2] as Any,
                signalingClient = args[3] as Any,
                stateMachine = args[4] as LiveSessionStateMachine,
                onStopDetector = { (args[5] as () -> Unit).invoke() },
                onStatus = { msg -> (args[6] as (String) -> Unit).invoke(msg) },
            )
            Mockito.`when`(mock.sessionId()).thenAnswer { record.sessionId }
            Mockito.doAnswer { inv ->
                record.closeReasons += inv.getArgument<String>(0).orEmpty()
                Unit
            }.`when`(mock).close(anyString())
            Mockito.doAnswer { inv ->
                record.pendingCloseIds += inv.getArgument<String>(0).orEmpty()
                Unit
            }.`when`(mock).notePendingClose(anyString())
            Mockito.`when`(mock.run()).thenAnswer { liveRun(record).also { liveRunFinished.incrementAndGet() } }
            liveSessions += record
            mock
        }

    private fun installSignalingMocks(): List<AutoCloseable> {
        val stub = Mockito.mockConstruction(StubSignalingClient::class.java) { mock, ctx ->
            ctx.arguments().firstOrNull()?.let { coreClients.stubUrls += it.toString() }
            mock
        }
        val core = Mockito.mockConstruction(CoreSignalingClient::class.java) { mock, ctx ->
            coreClients.coreArgs += ctx.arguments()
            mock
        }
        return listOf(stub, core)
    }

    private fun resource(id: Int): String = "res:$id"

    fun resourceText(id: Int): String = resource(id)

    fun installCoreLink(
        loader: () -> StoredEnrollment? = { null },
        captureEvents: Boolean = false,
        openClient: ((LiveEventsClient.Listener) -> LiveEventsClient)? = null,
    ): CoreCoordinator {
        CoreLink.resetForTest()
        val dir = File(tempDir, "core").apply { mkdirs() }
        val store = object : EnrollmentStore(dir, object : TokenCipher {
            override fun encrypt(plaintext: ByteArray): ByteArray = plaintext
            override fun decrypt(payload: ByteArray): ByteArray = payload
        }) {
            override fun load(): StoredEnrollment? = loader()
        }
        if (openClient != null) {
            return CoreLink.installForTest(
                store = store,
                openClient = { _, listener -> openClient(listener) },
            )
        }
        if (!captureEvents) {
            return CoreLink.installForTest(store = store)
        }
        return CoreLink.installForTest(
            store = store,
            openClient = { _, listener ->
                coreClients.listeners += listener
                Mockito.mock(LiveEventsClient::class.java)
            },
        )
    }

    fun startTestThread(name: String, block: () -> Unit): Thread =
        startWrappedThread(name, Runnable(block))

    fun create() {
        service.onCreate()
    }

    fun intent(action: String? = null): Intent = intents.newIntent(action)

    fun command(intent: Intent?, flags: Int = 0, startId: Int = 1): Int =
        service.onStartCommand(intent, flags, startId)

    fun start(action: String? = null): Int = service.onStartCommand(intent(action), 0, 1)

    fun runPosted() {
        val copy = handlerPosted.toList()
        handlerPosted.clear()
        copy.forEach { it.run() }
    }

    fun runNextPosted(): Boolean {
        val next = handlerPosted.firstOrNull() ?: return false
        handlerPosted.remove(next)
        next.run()
        return true
    }

    fun runPostedUntil(what: String, condition: () -> Boolean) {
        awaitUntil(what) {
            while (runNextPosted()) {
                Unit
            }
            condition()
        }
    }

    fun runDelayed(delay: Long) {
        val matching = handlerDelayed.filter { it.first == delay }.map { it.second }
        handlerDelayed.removeIf { it.first == delay }
        matching.forEach { it.run() }
    }

    fun delayedFor(delay: Long): List<Runnable> =
        handlerDelayed.filter { it.first == delay }.map { it.second }

    fun broadcast(action: String): IntentData? =
        broadcasts.firstOrNull { intents.of(it).action == action }?.let { intents.of(it) }

    fun broadcastsOf(action: String): List<IntentData> =
        broadcasts.filter { intents.of(it).action == action }.map { intents.of(it) }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        service.onDestroy()
    }

    fun configureCoreDetection(detection: Boolean = true) {
        installCoreLink(loader = { enrolled() })
        val firstRecord = AtomicBoolean(false)
        val firstEngine = AtomicBoolean(false)
        recordSetup = { if (firstRecord.compareAndSet(false, true)) it.feed.pushPcm(2560) }
        engineSetup = { control ->
            if (firstEngine.compareAndSet(false, true)) {
                var reads = 0
                control.process = { _, _ ->
                    reads++
                    if (detection && reads == 1) {
                        control.score = 0.9f
                        control.inferenceCounter.incrementAndGet()
                        0.9f
                    } else {
                        null
                    }
                }
            }
        }
    }

    fun artifactDir(prefix: String = "wws-files"): File {
        val dir = Files.createTempDirectory(prefix).toFile()
        filesDirOverride = dir
        return dir
    }

    fun awaitFileExecutorStopped() {
        awaitUntil("hilo de archivos termina") {
            Thread.getAllStackTraces().keys.none {
                it.isAlive && it.name == "audio-files"
            }
        }
    }

    fun stopAndAwaitFileExecutor() {
        destroy()
        awaitFileExecutorStopped()
    }

    fun awaitAmbientControlWaiting() {
        awaitUntil("control ambiente en espera") {
            Thread.getAllStackTraces().entries.any {
                it.key.name == "ambient-control" && it.key.isAlive &&
                    it.key.state == Thread.State.WAITING
            }
        }
    }

    fun resetLiveStates() {
        for (record in liveSessions) {
            runCatching {
                if (record.stateMachine.state != LiveSessionStateMachine.State.IDLE) {
                    record.stateMachine.resetToIdle(null)
                }
                if (ListeningStatus.lastLiveDetail != null) {
                    record.stateMachine.tryBeginTrigger("cleanup")
                    record.stateMachine.resetToIdle(null)
                }
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        val failures = mutableListOf<String>()
        try {
            resetLiveStates()
        } catch (error: Throwable) {
            failures += "resetLiveStates: $error"
        }
        try {
            destroy()
        } catch (error: Throwable) {
            failures += "destroy: $error"
        }
        try {
            awaitThreadsGone()
        } catch (error: Throwable) {
            failures += "awaitThreadsGone: ${error.message}"
        }
        runCatching { CoreLink.resetForTest() }
            .onFailure { failures += "CoreLink.resetForTest: $it" }
        runCatching { threadMaker.interrupt() }
            .onFailure { failures += "threadMaker.interrupt: $it" }
        for (scope in scopes.asReversed()) {
            runCatching { scope.close() }
                .onFailure { failures += "scope.close: $it" }
        }
        runCatching { tempDir.deleteRecursively() }
            .onFailure { failures += "tempDir.delete: $it" }
        val dirty = mutableListOf<String>()
        if (ListeningStatus.isRunning) dirty += "isRunning=true"
        if (ListeningStatus.restartPending) dirty += "restartPending=true"
        if (ListeningStatus.isLiveSessionActive) dirty += "liveActiva"
        if (ListeningStatus.lastLiveDetail != null) dirty += "lastLiveDetail=${ListeningStatus.lastLiveDetail}"
        if (Thread.getAllStackTraces().keys.any { it.isAlive && it.name == "wake-word" }) {
            dirty += "hilo wake-word vivo"
        }
        if (dirty.isNotEmpty()) {
            failures += "estado global sucio tras la prueba: ${dirty.joinToString()}"
        }
        if (failures.isNotEmpty()) {
            throw AssertionError(failures.joinToString("; "))
        }
    }

    private val serviceThreadNames = setOf(
        "wake-word",
        "webrtc-session",
        "webrtc-close",
        "nack",
        "core-state",
        "core-events",
        "core-stop",
        "core-cache",
        "audio-files",
        "ambient-control",
        "ambient",
    )

    private fun awaitThreadsGone() {
        awaitUntil("hilos del servicio terminan") { timeout ->
            val alive = Thread.getAllStackTraces().keys.filter { thread ->
                thread.isAlive && thread.name in serviceThreadNames
            }
            if (alive.isEmpty()) return@awaitUntil true
            false
        }
    }

    private fun awaitUntil(what: String, condition: (Long) -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(closeTimeoutMs)
        while (System.nanoTime() < deadline) {
            if (condition(deadline)) return
            Thread.sleep(5)
        }
        val alive = Thread.getAllStackTraces().keys
            .filter { it.isAlive && it.name in serviceThreadNames }
            .joinToString { "${it.name}:${it.state}" }
        throw AssertionError("timeout esperando $what; vivos=$alive")
    }
}
