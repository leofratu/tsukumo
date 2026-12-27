package app.tsukumo.live.reminders

class TestStore(initial: ReminderState = ReminderState()) : ReminderStore {
    var state: ReminderState = initial
    var saves = 0
    override fun load(): ReminderState = state
    override fun save(state: ReminderState): Boolean {
        saves++
        this.state = state
        return true
    }
}

class TestAlarms : ReminderAlarms {
    val scheduled = linkedMapOf<ReminderKey, Long>()
    val cancelled = mutableListOf<ReminderKey>()
    var onSchedule: (() -> Unit)? = null
    override fun schedule(key: ReminderKey, triggerAtMillis: Long) {
        scheduled[key] = triggerAtMillis
        onSchedule?.invoke()
    }
    override fun cancel(key: ReminderKey) {
        scheduled.remove(key)
        cancelled += key
    }
}

class TestPlayer : ReminderPlayer {
    val played = mutableListOf<ActiveAlert>()
    var stops = 0
    val quietChanges = mutableListOf<Boolean>()
    var onStop: (() -> Unit)? = null
    override fun play(alert: ActiveAlert) {
        played += alert
    }
    override fun setQuiet(quiet: Boolean) {
        quietChanges += quiet
    }
    override fun stop() {
        stops++
        onStop?.invoke()
    }
}

class TestClock(var now: Long) {
    var linkedElapsed: TestElapsed? = null

    /** Tiempo real: la pared y elapsed avanzan juntos. */
    fun advance(ms: Long) {
        now += ms
        linkedElapsed?.advance(ms)
    }

    /** Salto de reloj de pared sin avanzar el tiempo real (elapsed). */
    fun jump(ms: Long) {
        now += ms
    }
}

class TestElapsed(var now: Long = 0L) {
    fun advance(ms: Long) {
        now += ms
    }
}

const val TEST_BASE_NOW = 1_700_000_000_000L
const val TEST_BASE_SERVER = TEST_BASE_NOW / 1000L

fun testRemote(
    ocurrencia: String = "a",
    tipo: ReminderType = ReminderType.ALARMA,
    texto: String = "despertar",
    vencimiento: Long = TEST_BASE_SERVER + 60,
    estado: ReminderStatus = ReminderStatus.PENDIENTE,
    pospuesto: Boolean = false,
) = RemoteReminder(ocurrencia, tipo, texto, vencimiento, estado, pospuesto)

class EngineFixture(
    state: ReminderState = ReminderState(),
    val store: TestStore = TestStore(state),
    val clock: TestClock = TestClock(TEST_BASE_NOW),
    val elapsed: TestElapsed = TestElapsed(0L),
    conversation: () -> Boolean = { false },
) {
    val alarms = TestAlarms()
    val player = TestPlayer()
    var alertsCallbacks = 0
    val engine: ReminderEngine

    init {
        clock.linkedElapsed = elapsed
        engine = ReminderEngine(
            store = store,
            clock = { clock.now },
            elapsedClock = { elapsed.now },
            alarms = alarms,
            player = player,
            conversationActive = conversation,
            onAlertsChanged = { alertsCallbacks++ },
        )
    }

    fun apply(servidor: Long = TEST_BASE_SERVER, vararg reminders: RemoteReminder) {
        engine.applyPoll(
            engine.beginPoll(),
            RemindersFetch.Ok(ReminderSnapshot(servidor, reminders.toList())),
        )
    }
}

/**
 * Entrega de una alarma local por la ruta del runtime: la consulta corta a
 * Core con [ReminderSync.safeQuickCheck] y después [ReminderRuntimeCore.deliverLocalAlarm].
 */
fun deliverLocalAlarmLikeRuntime(engine: ReminderEngine, sync: ReminderSync, key: ReminderKey) {
    sync.safeQuickCheck(key)
    ReminderRuntimeCore(
        ensureEngine = { engine },
        getSync = { sync },
        publisher = ReminderAlertPublisher({}, {}, {}, {}, {}),
        scheduleTick = {},
        requestDrain = {},
        dispatch = { it() },
    ).deliverLocalAlarm(key) {}
}
