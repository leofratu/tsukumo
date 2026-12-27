package app.tsukumo.live.reminders

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import app.tsukumo.live.core.CoreLink
import app.tsukumo.live.core.CorePhase
import app.tsukumo.live.core.LiveEventsClient
import app.tsukumo.live.core.StoredEnrollment
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito
import java.io.File
import java.nio.file.Files
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

private fun runtimeVerification(block: () -> Unit) = object : org.mockito.MockedStatic.Verification {
    override fun apply() = block()
}

private fun <T> mockAnswer(block: (org.mockito.invocation.InvocationOnMock) -> T) =
    org.mockito.stubbing.Answer<T> { invocation -> block(invocation) }

internal class QueueExecutor(
    var autoRun: Boolean = true,
    var failExecute: Boolean = false,
) : AbstractExecutorService() {
    val queue = ArrayDeque<Runnable>()

    override fun execute(command: Runnable) {
        if (failExecute) throw RejectedExecutionException("executor caido")
        if (autoRun) command.run() else queue.addLast(command)
    }

    fun runNext(): Boolean {
        val next = queue.removeFirstOrNull() ?: return false
        next.run()
        return true
    }

    fun clear() {
        queue.clear()
    }

    override fun shutdown() {}
    override fun shutdownNow(): MutableList<Runnable> {
        val list = queue.toMutableList()
        queue.clear()
        return list
    }
    override fun isShutdown(): Boolean = false
    override fun isTerminated(): Boolean = false
    override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true
}

@Suppress("UNCHECKED_CAST")
internal class RuntimeFixture {
    data class Task(val runnable: Runnable, val delay: Long)

    val tempDir: File = Files.createTempDirectory("reminder-runtime").toFile()
    val context: Context = Mockito.mock(Context::class.java)
    val connectivity: ConnectivityManager = Mockito.mock(ConnectivityManager::class.java)
    val looper: Looper = Mockito.mock(Looper::class.java)
    val network: Network = Mockito.mock(Network::class.java)
    val tasks = mutableListOf<Task>()
    val statics = mutableListOf<org.mockito.MockedStatic<*>>()
    val constructions = mutableListOf<org.mockito.MockedConstruction<*>>()

    lateinit var runtime: ReminderRuntime
    lateinit var engine: ReminderEngine
    lateinit var sync: ReminderSync
    lateinit var alertsChanged: (List<ActiveAlert>) -> Unit
    lateinit var conversationActive: () -> Boolean
    lateinit var syncEnrollment: () -> StoredEnrollment?
    lateinit var syncIsListening: () -> Boolean
    var connectivityCallback: ConnectivityManager.NetworkCallback? = null
    var loadedDuringFirstRearm: Boolean? = null
    lateinit var effectError: (Throwable) -> Unit
    lateinit var storeHealth: (Boolean, Throwable?) -> Unit

    var visible: List<ActiveAlert> = emptyList()
    var nextTick: Long? = null
    var nextTickFail = false
    var pollAction: () -> Unit = {}
    var drainAction: () -> Unit = {}
    var tickFail = false
    var handlerRemoveFail = false
    var registerFail = 0
    var unregisterFail = false

    val engineExecutorEvents = mutableListOf<String>()
    val pollCount = AtomicInteger()
    val drainCount = AtomicInteger()
    val rearmCount = AtomicInteger()
    val tickCount = AtomicInteger()
    var configured = false
    var singleFactory: ThreadFactory? = null
    var networkFactory: ThreadFactory? = null
    var broadcastFail = false
    val engineExecutor = QueueExecutor()
    val networkExecutor = QueueExecutor()
    val registered = AtomicInteger()
    val unregistered = AtomicInteger()
    val broadcasts = mutableListOf<Intent>()

    init {
        Mockito.`when`(context.applicationContext).thenReturn(context)
        Mockito.`when`(context.isDeviceProtectedStorage).thenReturn(true)
        Mockito.`when`(context.filesDir).thenReturn(tempDir)
        Mockito.`when`(context.packageName).thenReturn("app.tsukumo.live")
        Mockito.`when`(context.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(connectivity)
        Mockito.doAnswer { inv ->
            if (broadcastFail) throw RuntimeException("broadcast")
            val intent = inv.getArgument<Intent>(0)
            broadcasts += intent
            null
        }.`when`(context).sendBroadcast(any(Intent::class.java), anyString())

        Mockito.doAnswer { inv ->
            val callback = inv.getArgument<ConnectivityManager.NetworkCallback>(0)
            connectivityCallback = callback
            registered.incrementAndGet()
            if (registerFail > 0) {
                registerFail--
                throw RuntimeException("registro de red")
            }
            null
        }.`when`(connectivity).registerDefaultNetworkCallback(any(ConnectivityManager.NetworkCallback::class.java))
        Mockito.doAnswer {
            unregistered.incrementAndGet()
            if (unregisterFail) throw RuntimeException("baja de red")
            null
        }.`when`(connectivity).unregisterNetworkCallback(any(ConnectivityManager.NetworkCallback::class.java))

        val executorsStatic = Mockito.mockStatic(Executors::class.java, Mockito.CALLS_REAL_METHODS)
        executorsStatic.`when`<ExecutorService>(runtimeVerification {
            Executors.newSingleThreadExecutor(any(ThreadFactory::class.java))
        }).thenAnswer { inv ->
            singleFactory = inv.getArgument(0)
            engineExecutor
        }
        executorsStatic.`when`<ExecutorService>(runtimeVerification {
            Executors.newFixedThreadPool(anyInt(), any(ThreadFactory::class.java))
        }).thenAnswer { inv ->
            networkFactory = inv.getArgument(1)
            networkExecutor
        }
        statics += executorsStatic

        val looperStatic = Mockito.mockStatic(Looper::class.java)
        looperStatic.`when`<Looper>(runtimeVerification { Looper.getMainLooper() }).thenReturn(looper)
        statics += looperStatic

        val handlerConstruction = Mockito.mockConstruction(Handler::class.java) { mock, _ ->
            Mockito.`when`(mock.post(any(Runnable::class.java))).thenAnswer { inv ->
                val runnable = inv.getArgument<Runnable>(0)
                runnable.run()
                true
            }
            Mockito.`when`(mock.postDelayed(any(Runnable::class.java), anyLong())).thenAnswer { inv ->
                val runnable = inv.getArgument<Runnable>(0)
                val delay = inv.getArgument<Long>(1)
                tasks += Task(runnable, delay)
                true
            }
            Mockito.doAnswer { inv ->
                if (handlerRemoveFail) throw RuntimeException("remove")
                val runnable = inv.getArgument<Runnable>(0)
                tasks.removeAll { it.runnable === runnable }
                null
            }.`when`(mock).removeCallbacks(any(Runnable::class.java))
        }
        constructions += handlerConstruction

        val storeConstruction = Mockito.mockConstruction(FileReminderStore::class.java)
        constructions += storeConstruction
        val alarmsConstruction = Mockito.mockConstruction(AndroidReminderAlarms::class.java)
        constructions += alarmsConstruction
        val playerConstruction = Mockito.mockConstruction(ReminderTonePlayer::class.java)
        constructions += playerConstruction
        val clientConstruction = Mockito.mockConstruction(app.tsukumo.live.reminders.CoreRemindersClient::class.java)
        constructions += clientConstruction
        val syncConstruction = Mockito.mockConstruction(ReminderSync::class.java) { mock, ctx ->
            sync = mock
            syncEnrollment = ctx.arguments()[2] as () -> StoredEnrollment?
            syncIsListening = ctx.arguments()[3] as () -> Boolean
        }
        constructions += syncConstruction
        val engineConstruction = Mockito.mockConstruction(ReminderEngine::class.java) { mock, ctx ->
            engine = mock
            conversationActive = ctx.arguments()[4] as () -> Boolean
            alertsChanged = ctx.arguments()[5] as (List<ActiveAlert>) -> Unit
            effectError = ctx.arguments()[7] as (Throwable) -> Unit
            storeHealth = ctx.arguments()[8] as (Boolean, Throwable?) -> Unit
            // El rearm inicial es el que publica las alertas guardadas.
            Mockito.doAnswer {
                if (loadedDuringFirstRearm == null) loadedDuringFirstRearm = runtime.isLoaded()
                Unit
            }.`when`(mock).rearm()
        }
        constructions += engineConstruction

        // exercise the companion stopPolling null branch before the singleton exists
        ReminderRuntime.stopPolling()
        ReminderRuntime.testRearmOnBootHook = null
        ReminderRuntime.testOnTimeChangedHook = null
        ReminderRuntime.testUserActionHook = null
        runtime = ReminderRuntime.get(context)
    }

    fun openIntentScope(): org.mockito.MockedConstruction<Intent> =
        Mockito.mockConstruction(Intent::class.java) { mock, _ ->
            Mockito.`when`(mock.setPackage(anyString())).thenAnswer { mock }
            Mockito.`when`(mock.setAction(anyString())).thenAnswer { mock }
            Mockito.`when`(mock.setData(any())).thenAnswer { mock }
            Mockito.`when`(mock.putExtra(anyString(), anyString())).thenAnswer { mock }
            Mockito.`when`(mock.putExtra(anyString(), anyLong())).thenAnswer { mock }
            Mockito.`when`(mock.putExtra(anyString(), anyBoolean())).thenAnswer { mock }
        }

    fun ensureCreated() {
        if (!::engine.isInitialized) {
            runtime.rearmNow { }
            assertTrue("motor no interceptado", ::alertsChanged.isInitialized)
        }
        if (!configured) {
            assertTrue("sync no interceptado", ::sync.isInitialized)
            Mockito.doAnswer(mockAnswer {
                pollCount.incrementAndGet()
                pollAction()
                true
            }).`when`(sync).safePoll()
            Mockito.doAnswer(mockAnswer {
                drainCount.incrementAndGet()
                drainAction()
                true
            }).`when`(sync).safeDrainActions()
            Mockito.`when`(engine.nextTickDelayMs()).thenAnswer {
                if (nextTickFail) throw IllegalStateException("tick")
                nextTick
            }
            Mockito.`when`(engine.visibleAlerts()).thenAnswer { visible }
            Mockito.doAnswer {
                engineExecutorEvents += "wake"
                Unit
            }.`when`(engine).onWakeWordDetected()
            Mockito.doAnswer {
                engineExecutorEvents += "idle"
                Unit
            }.`when`(engine).onConversationIdle()
            Mockito.doAnswer {
                engineExecutorEvents += "reanchor"
                Unit
            }.`when`(engine).reanchorAfterClockChange()
            Mockito.doAnswer {
                engineExecutorEvents += "rearm"
                rearmCount.incrementAndGet()
                Unit
            }.`when`(engine).rearm()
            Mockito.doAnswer {
                engineExecutorEvents += "tick"
                tickCount.incrementAndGet()
                if (tickFail) throw IllegalStateException("tick")
                Unit
            }.`when`(engine).tick()
            configured = true
            clearInvocations()
        }
    }

    fun awaitEngine() {
        runtime.rearmNow { }
    }

    fun clearInvocations() {
        if (::engine.isInitialized) Mockito.clearInvocations(engine)
        if (::sync.isInitialized) Mockito.clearInvocations(sync)
        Mockito.clearInvocations(context)
        Mockito.clearInvocations(connectivity)
        broadcasts.clear()
    }

    fun reset() {
        runtime.stop()
        engineExecutor.autoRun = true
        engineExecutor.failExecute = false
        engineExecutor.clear()
        networkExecutor.autoRun = true
        networkExecutor.failExecute = false
        networkExecutor.clear()
        tasks.clear()
        visible = emptyList()
        nextTick = null
        nextTickFail = false
        pollAction = {}
        drainAction = {}
        tickFail = false
        handlerRemoveFail = false
        registerFail = 0
        unregisterFail = false
        broadcastFail = false
        engineExecutorEvents.clear()
        pollCount.set(0)
        drainCount.set(0)
        rearmCount.set(0)
        tickCount.set(0)
        registered.set(0)
        unregistered.set(0)
        connectivityCallback = null
        ReminderRuntime.testRearmOnBootHook = null
        ReminderRuntime.testOnTimeChangedHook = null
        ReminderRuntime.testUserActionHook = null
        Mockito.clearInvocations(context, connectivity)
        broadcasts.clear()
        if (::engine.isInitialized) Mockito.clearInvocations(engine)
        if (::sync.isInitialized) Mockito.clearInvocations(sync)
    }

    fun closeSetupScopes() {
        constructions.forEach { runCatching { it.close() } }
        constructions.clear()
        statics.forEach { runCatching { it.close() } }
        statics.clear()
    }

}

class ReminderRuntimeLifecycleTest {
    private var intentScope: org.mockito.MockedConstruction<Intent>? = null

    private fun getFixture(): RuntimeFixture = ReminderRuntimeTestSupport.fixture

    @Before
    fun setUp() {
        val f = getFixture()
        f.reset()
        f.ensureCreated()
        intentScope = f.openIntentScope()
    }

    @After
    fun tearDown() {
        runCatching { getFixture().runtime.stop() }
        runCatching { intentScope?.close() }
        intentScope = null
        CoreLink.resetForTest()
        ReminderRuntime.testRearmOnBootHook = null
        ReminderRuntime.testOnTimeChangedHook = null
        ReminderRuntime.testUserActionHook = null
    }

    private fun alert(oc: String = "a") =
        ActiveAlert(ReminderKey(oc, 10), ReminderType.ALARMA, "texto", false, 1_000)

    @Test
    fun `start loads the engine schedules polling and handles network registration failures`() {
        val f = getFixture()
        f.ensureCreated()
        f.registerFail = 1
        f.runtime.start()
        // first registration failed: callback is null, stop returns without unregistering
        f.runtime.stop()
        assertEquals(1, f.registered.get())
        assertEquals(0, f.unregistered.get())
        assertTrue(f.drainCount.get() >= 1)

        f.runtime.start()
        assertEquals(2, f.registered.get())
        // start while already started is a no-op
        f.runtime.start()
        assertEquals(2, f.registered.get())
        f.unregisterFail = true
        f.runtime.stop()
        assertEquals(1, f.unregistered.get())
        // stop while already stopped is a no-op
        f.runtime.stop()
        assertEquals(1, f.unregistered.get())
    }

    @Test
    fun `network availability callback and poll runnable trigger polls`() {
        val f = getFixture()
        f.ensureCreated()
        val pollDone = CountDownLatch(2)
        f.pollAction = { pollDone.countDown() }
        f.runtime.start()
        assertTrue(f.pollCount.get() >= 1)
        val pollTask = f.tasks.last { it.delay == 30_000L }
        pollTask.runnable.run()
        assertTrue("poll por runnable", pollDone.await(5, TimeUnit.SECONDS))
        f.connectivityCallback!!.onAvailable(f.network)
        assertTrue(f.pollCount.get() >= 3)
        assertTrue(f.registered.get() >= 1)
        f.runtime.stop()
        val before = f.pollCount.get()
        pollTask.runnable.run()
        assertEquals(before, f.pollCount.get())
    }

    @Test
    fun `poll and drain errors are guarded and later work still runs`() {
        val f = getFixture()
        f.ensureCreated()
        f.pollAction = { throw IllegalStateException("poll") }
        f.drainAction = { throw IllegalStateException("drain") }
        // engine tick also fails inside guarded
        f.tickFail = true
        f.runtime.start()
        f.connectivityCallback!!.onAvailable(f.network)
        f.awaitEngine()
        f.runtime.stop()
        // the poll of start() failed and the one of the network callback still ran
        assertTrue(f.pollCount.get() >= 2)
        assertTrue(f.drainCount.get() >= 1)
    }

    @Test
    fun `delivery when not listening runs a quick check and returns visible alerts`() {
        val f = getFixture()
        f.ensureCreated()
        val a = alert()
        f.visible = listOf(a)
        val result = AtomicReference<List<ActiveAlert>>()
        val latch = CountDownLatch(1)
        val key = ReminderKey("a", 10)
        f.runtime.onLocalAlarm(key) { alerts ->
            result.set(alerts)
            latch.countDown()
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertEquals(listOf(a), result.get())
        Mockito.verify(f.sync).safeQuickCheck(key)
        Mockito.verify(f.engine).onLocalAlarm(key)
    }

    @Test
    fun `userAction uses the test hook and otherwise delegates and guards failures`() {
        val f = getFixture()
        f.ensureCreated()
        val hooked = mutableListOf<Pair<ReminderKey, ReminderActionType>>()
        ReminderRuntime.testUserActionHook = { key, type -> hooked += key to type }
        f.runtime.userAction(ReminderKey("a", 10), ReminderActionType.POSPONER)
        assertEquals(listOf(ReminderKey("a", 10) to ReminderActionType.POSPONER), hooked)
        Mockito.verify(f.engine, Mockito.never()).userAction(
            ReminderKey("a", 10),
            ReminderActionType.POSPONER,
            10,
        )
        ReminderRuntime.testUserActionHook = null

        val key = ReminderKey("a", 10)
        f.runtime.userAction(key, ReminderActionType.VISTO, 7)
        f.awaitEngine()
        Mockito.verify(f.engine).userAction(key, ReminderActionType.VISTO, 7)

        val failingKey = ReminderKey("b", 10)
        Mockito.doThrow(IllegalStateException("user")).`when`(f.engine)
            .userAction(failingKey, ReminderActionType.POSPONER, 10)
        f.runtime.userAction(failingKey, ReminderActionType.POSPONER)
        f.awaitEngine()
        Mockito.verify(f.engine).userAction(failingKey, ReminderActionType.POSPONER, 10)
    }

    @Test
    fun `runtime is not loaded until the first rearm has published the alerts`() {
        val f = getFixture()
        f.ensureCreated()
        assertEquals(false, f.loadedDuringFirstRearm)
        assertTrue(f.runtime.isLoaded())
    }

    @Test
    fun `an engine effect error is logged by type without its message`() {
        val f = getFixture()
        f.ensureCreated()
        val logged = mutableListOf<String>()
        Mockito.mockStatic(android.util.Log::class.java) { call ->
            logged += call.arguments.joinToString(" ") { it.toString() }
            0
        }.use {
            f.effectError(IllegalStateException("texto del recordatorio"))
        }
        val line = logged.single()
        assertTrue(line.contains("java.lang.IllegalStateException"))
        assertFalse(line.contains("texto del recordatorio"))
    }

    @Test
    fun `the engine store health is logged without the error message`() {
        val f = getFixture()
        f.ensureCreated()
        val logged = mutableListOf<String>()
        Mockito.mockStatic(android.util.Log::class.java) { call ->
            logged += call.method.name + " " + call.arguments.joinToString(" ") { it.toString() }
            0
        }.use {
            f.storeHealth(false, java.io.IOException("texto del recordatorio"))
            f.storeHealth(false, null)
            f.storeHealth(true, null)
        }
        assertEquals(listOf("e", "e", "i"), logged.map { it.substringBefore(' ') })
        assertTrue(logged[0].contains("no se pudo guardar") && logged[0].contains("java.io.IOException"))
        assertTrue(logged[1].contains("no se pudo guardar"))
        assertTrue(logged[2].contains("guardado de nuevo"))
        assertFalse(logged.any { it.contains("texto del recordatorio") })
    }

    @Test
    fun `a failed publish or cancel of a notification is logged without reminder data`() {
        val f = getFixture()
        f.ensureCreated()
        Mockito.`when`(f.context.getSystemService(Context.NOTIFICATION_SERVICE))
            .thenThrow(SecurityException("texto privado"))
        val logged = mutableListOf<String>()
        Mockito.mockStatic(android.util.Log::class.java) { call ->
            logged += call.arguments.joinToString(" ") { it.toString() }
            0
        }.use {
            f.alertsChanged(listOf(alert("id-privado"), alert("otro-privado")))
            f.alertsChanged(emptyList())
        }
        listOf("no se pudo publicar el aviso", "no se pudo cancelar el aviso").forEach { place ->
            val lines = logged.filter { it.contains(place) }
            assertTrue(place, lines.isNotEmpty())
            assertTrue(lines.all { it.contains("java.lang.SecurityException") })
        }
        assertFalse(logged.any { it.contains("privado") })
    }

    @Test
    fun `alert state is sent with the permission of the installed application id`() {
        val f = getFixture()
        Mockito.`when`(f.context.packageName).thenReturn("com.example.otra")
        try {
            f.runtime.requestState()
            f.awaitEngine()
            Mockito.verify(f.context).sendBroadcast(
                any(Intent::class.java),
                Mockito.eq("com.example.otra.permission.REMINDER_INTERNAL"),
            )
        } finally {
            Mockito.`when`(f.context.packageName).thenReturn("app.tsukumo.live")
        }
    }

    @Test
    fun `wake word, conversation idle, time change and request state go through the engine`() {
        val f = getFixture()
        f.ensureCreated()
        val a = alert()
        f.visible = listOf(a)
        f.runtime.onWakeWordDetected()
        f.runtime.onConversationIdle()
        f.runtime.onTimeChanged()
        f.runtime.requestState()
        f.awaitEngine()
        assertTrue(f.engineExecutorEvents.contains("wake"))
        assertTrue(f.engineExecutorEvents.contains("idle"))
        assertTrue(f.engineExecutorEvents.contains("reanchor"))
        assertEquals(listOf(a), f.runtime.visibleAlerts())
        assertTrue(f.runtime.isLoaded())
        assertTrue(f.broadcasts.isNotEmpty())
        val permission = ReminderRuntime.alertPermission(f.context)
        Mockito.verify(f.context, Mockito.atLeastOnce()).sendBroadcast(any(Intent::class.java), Mockito.eq(permission))

        f.visible = emptyList()
        f.broadcasts.clear()
        f.runtime.requestState()
        f.awaitEngine()
        assertTrue(f.broadcasts.isNotEmpty())
        assertEquals(1, f.broadcasts.size)
    }

    @Test
    fun `engine alert changes publish, cancel and broadcast alerts through the publisher`() {
        val f = getFixture()
        f.ensureCreated()
        val a = alert("a")
        val b = alert("b")
        f.alertsChanged(listOf(a, b))
        assertTrue(f.broadcasts.isNotEmpty())
        assertEquals(listOf(a, b), f.runtime.visibleAlerts())
        f.broadcasts.clear()
        f.alertsChanged(emptyList())
        assertTrue(f.broadcasts.isNotEmpty())
        assertEquals(emptyList<ActiveAlert>(), f.runtime.visibleAlerts())
    }

    @Test
    fun `schedule tick posts delays including zero and null results`() {
        val f = getFixture()
        f.ensureCreated()
        f.nextTick = 60_000L
        val done1 = CountDownLatch(1)
        f.runtime.rearmNow { done1.countDown() }
        assertTrue(done1.await(5, TimeUnit.SECONDS))
        assertTrue(f.tasks.any { it.delay == 60_000L })
        val tickTask = f.tasks.first { it.delay == 60_000L }
        val ticksBefore = f.tickCount.get()
        tickTask.runnable.run()
        assertTrue(f.tickCount.get() > ticksBefore)
        assertTrue(f.engineExecutorEvents.contains("tick"))

        f.tasks.clear()
        f.nextTick = 0L
        val done2 = CountDownLatch(1)
        f.runtime.rearmNow { done2.countDown() }
        assertTrue(done2.await(5, TimeUnit.SECONDS))
        assertTrue(f.tasks.any { it.delay == 5_000L })

        f.tasks.clear()
        f.nextTick = null
        val done3 = CountDownLatch(1)
        f.runtime.rearmNow { done3.countDown() }
        assertTrue(done3.await(5, TimeUnit.SECONDS))
        assertTrue(f.tasks.isEmpty())

        f.tasks.clear()
        f.nextTickFail = true
        val done4 = CountDownLatch(1)
        f.runtime.rearmNow { done4.countDown() }
        assertTrue(done4.await(5, TimeUnit.SECONDS))
        assertTrue(f.tasks.isEmpty())
    }

    @Test
    fun `rearm schedules a tick and invokes rearm callbacks`() {
        val f = getFixture()
        f.ensureCreated()
        f.nextTick = 120_000L
        val rearmsBefore = f.rearmCount.get()
        val done = CountDownLatch(1)
        f.runtime.rearmNow { done.countDown() }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(rearmsBefore + 1, f.rearmCount.get())
        assertTrue(f.tasks.any { it.delay == 120_000L })
    }

    @Test
    fun `companion polling and boot hooks call the runtime and log failures`() {
        val f = getFixture()
        f.ensureCreated()
        // rearmOnBoot hook success and failure
        val calls = AtomicInteger()
        val doneCalls = AtomicInteger()
        ReminderRuntime.testRearmOnBootHook = { calls.incrementAndGet() }
        ReminderRuntime.rearmOnBoot(f.context) { doneCalls.incrementAndGet() }
        assertEquals(1, calls.get())
        assertEquals(1, doneCalls.get())

        ReminderRuntime.testRearmOnBootHook = { throw IllegalStateException("boot") }
        ReminderRuntime.rearmOnBoot(f.context) { doneCalls.incrementAndGet() }
        assertEquals(2, doneCalls.get())

        // real boot path schedules rearm
        ReminderRuntime.testRearmOnBootHook = null
        val done = CountDownLatch(1)
        ReminderRuntime.rearmOnBoot(f.context) { done.countDown() }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertTrue(f.rearmCount.get() >= 1)

        // onTimeChanged hook and real path
        var changed = 0
        ReminderRuntime.testOnTimeChangedHook = { changed++ }
        ReminderRuntime.onTimeChanged(f.context)
        assertEquals(1, changed)
        ReminderRuntime.testOnTimeChangedHook = null
        ReminderRuntime.onTimeChanged(f.context)
        f.awaitEngine()
        assertTrue(f.engineExecutorEvents.contains("reanchor"))

        // startPolling failure through a throwing handler, then success and stopPolling
        val registeredBefore = f.registered.get()
        val unregisteredBefore = f.unregistered.get()
        f.handlerRemoveFail = true
        ReminderRuntime.startPolling(f.context)
        f.handlerRemoveFail = false
        assertEquals(registeredBefore + 1, f.registered.get())
        assertEquals(unregisteredBefore, f.unregistered.get())
        f.runtime.stop()
        assertEquals(unregisteredBefore + 1, f.unregistered.get())

        val pollsBefore = f.pollCount.get()
        ReminderRuntime.startPolling(f.context)
        assertEquals(registeredBefore + 2, f.registered.get())
        assertTrue(f.pollCount.get() > pollsBefore)
        ReminderRuntime.stopPolling()
        assertEquals(unregisteredBefore + 2, f.unregistered.get())
        assertTrue(f.tasks.none { it.delay == 30_000L })
    }

    @Test
    fun `executor thread factories name and daemonize their threads`() {
        val f = getFixture()
        f.ensureCreated()
        val engineThread = f.singleFactory!!.newThread {}
        val networkThread = f.networkFactory!!.newThread {}
        assertEquals("reminders-engine", engineThread.name)
        assertEquals("reminders-net", networkThread.name)
        assertTrue(engineThread.isDaemon)
        assertTrue(networkThread.isDaemon)
    }

    @Test
    fun `delivery errors reach onError and a failing broadcast is swallowed`() {
        val f = getFixture()
        f.ensureCreated()
        val key = ReminderKey("err", 10)
        Mockito.doThrow(IllegalStateException("local")).`when`(f.engine).onLocalAlarm(key)
        val result = AtomicReference<List<ActiveAlert>>()
        f.runtime.onLocalAlarm(key) { alerts -> result.set(alerts) }
        f.awaitEngine()
        assertEquals(emptyList<ActiveAlert>(), result.get())
        Mockito.verify(f.engine).onLocalAlarm(key)

        f.broadcastFail = true
        f.alertsChanged(listOf(alert()))
        f.awaitEngine()
        assertTrue(f.broadcasts.isEmpty())
        f.broadcastFail = false
    }

    @Test
    fun `call engine returning null skips quick check and poll work`() {
        val f = getFixture()
        f.ensureCreated()
        f.runtime.start()
        f.pollCount.set(0)
        f.drainCount.set(0)
        f.clearInvocations()
        f.engineExecutor.failExecute = true
        f.connectivityCallback!!.onAvailable(f.network)
        f.runtime.stop()
        assertTrue(f.pollCount.get() == 0)
        var rejected = false
        try {
            f.runtime.onLocalAlarm(ReminderKey("a", 10)) { }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            rejected = true
        }
        assertTrue(rejected)
        Mockito.verify(f.sync, Mockito.never()).safeQuickCheck(ReminderKey("a", 10))
        Mockito.verify(f.sync, Mockito.never()).safePoll()
        f.engineExecutor.failExecute = false
        f.awaitEngine()

        // a queued drain task hits the same null callEngine branch
        f.networkExecutor.autoRun = false
        val key = ReminderKey("drain", 10)
        f.runtime.userAction(key, ReminderActionType.VISTO)
        val queuedDrain = f.networkExecutor.queue.isNotEmpty()
        assertTrue(queuedDrain)
        f.engineExecutor.failExecute = true
        assertTrue(f.networkExecutor.runNext())
        assertEquals(0, f.drainCount.get())
        f.engineExecutor.failExecute = false
        f.networkExecutor.autoRun = true
        f.awaitEngine()
    }

    @Test
    fun `poll and drain loops cover reentrant requests and started false exit`() {
        val f = getFixture()
        f.ensureCreated()
        f.networkExecutor.autoRun = false
        var firstPoll = true
        f.pollAction = {
            if (firstPoll) {
                firstPoll = false
                f.connectivityCallback!!.onAvailable(f.network)
            }
        }
        var firstDrain = true
        f.drainAction = {
            if (firstDrain) {
                firstDrain = false
                f.runtime.userAction(ReminderKey("a", 10), ReminderActionType.VISTO)
            }
        }
        f.runtime.start()
        // one poll task and one drain task were queued
        assertTrue(f.networkExecutor.runNext())
        assertTrue(f.networkExecutor.runNext())
        assertEquals(2, f.pollCount.get())
        assertEquals(2, f.drainCount.get())
        f.runtime.stop()
        f.networkExecutor.clear()

        // a network callback that arrives late, already stopped: started false
        // makes the loop and the finally condition exit early
        var reentrantPoll = true
        f.pollAction = {
            if (reentrantPoll) {
                reentrantPoll = false
                f.connectivityCallback!!.onAvailable(f.network)
            }
        }
        f.connectivityCallback!!.onAvailable(f.network)
        assertTrue(f.networkExecutor.runNext())
        assertEquals(3, f.pollCount.get())

        var reentrantDrain = true
        f.drainAction = {
            if (reentrantDrain) {
                reentrantDrain = false
                f.runtime.userAction(ReminderKey("b", 10), ReminderActionType.VISTO)
            }
        }
        f.runtime.userAction(ReminderKey("b", 10), ReminderActionType.VISTO)
        assertTrue(f.networkExecutor.runNext())
        f.networkExecutor.autoRun = true
    }

    @Test
    fun `companion boot and time failures still call onDone and leave the runtime usable`() {
        val f = getFixture()
        f.ensureCreated()
        var hookCalls = 0
        ReminderRuntime.testRearmOnBootHook = { hookCalls++ }
        ReminderRuntime.rearmOnBoot(f.context)
        assertEquals(1, hookCalls)
        ReminderRuntime.testRearmOnBootHook = null
        f.engineExecutor.failExecute = true
        val done = AtomicInteger()
        ReminderRuntime.rearmOnBoot(f.context) { done.incrementAndGet() }
        assertEquals(1, done.get())
        ReminderRuntime.onTimeChanged(f.context)
        f.engineExecutor.failExecute = false
        ReminderRuntime.onTimeChanged(f.context)
        f.awaitEngine()
        Mockito.verify(f.engine, Mockito.times(1)).reanchorAfterClockChange()
    }

    @Test
    fun `get returns the same instance and stop polling is safe`() {
        val f = getFixture()
        val first = ReminderRuntime.get(f.context)
        val second = ReminderRuntime.get(f.context)
        assertTrue(first === second)
        ReminderRuntime.stopPolling()
        assertTrue(first === ReminderRuntime.get(f.context))
        assertEquals(first, ReminderRuntime.get(f.context))
    }
    @Test
    fun `core connected phase requests a poll and other phases do not`() {
        val f = getFixture()
        f.ensureCreated()
        val captured = AtomicReference<LiveEventsClient.Listener>()
        CoreLink.installForTest(
            store = enrolledSnapshot(),
            openClient = { _, listener ->
                captured.set(listener)
                Mockito.mock(LiveEventsClient::class.java)
            },
        )
        try {
            CoreLink.acquire(f.context)
            f.runtime.start()
            val pollsAfterStart = f.pollCount.get()
            captured.get().onConnected()
            assertEquals(CorePhase.CONNECTED, CoreLink.phase)
            assertEquals(pollsAfterStart + 1, f.pollCount.get())

            captured.get().onReconnecting(500L)
            assertEquals(CorePhase.RECONNECTING, CoreLink.phase)
            assertEquals(pollsAfterStart + 1, f.pollCount.get())
        } finally {
            runCatching { CoreLink.release() }
            CoreLink.resetForTest()
            f.runtime.stop()
        }
    }

    @Test
    fun `engine and synchronizer callbacks read the service and CoreLink state`() {
        val f = getFixture()
        f.ensureCreated()
        val store = enrolledSnapshot(token = "cd".repeat(32))
        CoreLink.installForTest(store = store)
        try {
            assertFalse(f.conversationActive!!())
            assertEquals("cd".repeat(32), f.syncEnrollment!!()?.token)
            assertFalse(f.syncIsListening!!())
        } finally {
            CoreLink.resetForTest()
        }
    }
}

