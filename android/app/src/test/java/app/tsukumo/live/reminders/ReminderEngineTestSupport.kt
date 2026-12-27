package app.tsukumo.live.reminders

import app.tsukumo.live.core.CoreHttpResult
import app.tsukumo.live.core.StoredEnrollment
import java.net.URL
import org.junit.Assert.assertTrue

const val T0 = TEST_BASE_NOW
const val S0 = TEST_BASE_SERVER

fun entry(
    oc: String = "a",
    tipo: ReminderType = ReminderType.ALARMA,
    texto: String = "x",
    venc: Long = S0 + 60,
    trigger: Long = T0 + 60_000,
    phase: EntryPhase = EntryPhase.SCHEDULED,
    dueAt: Long = trigger,
    quiet: Boolean = false,
    started: Long = 0L,
    ended: Long = 0L,
    postponed: Long = 0L,
) = ReminderEntry(oc, tipo, texto, venc, trigger, phase, dueAt, quiet, started, ended, postponed)

fun stateOf(
    vararg entries: ReminderEntry,
    pending: List<PendingAction> = emptyList(),
    savedElapsed: Long = -1L,
    offset: Long = 0L,
    paused: Boolean = false,
) = ReminderState(entries.toList(), pending, offset, paused, savedElapsed)

fun action(
    oc: String = "a",
    venc: Long = S0 + 60,
    type: ReminderActionType = ReminderActionType.VISTO,
    minutos: Int = 10,
    queued: Long = T0,
    attempts: Int = 0,
    next: Long = queued,
    target: Long = queued + minutos * 60_000L,
) = PendingAction(ReminderKey(oc, venc), type, minutos, queued, attempts, next, target)

fun EngineFixture.applyList(servidor: Long = S0, vararg reminders: RemoteReminder) {
    engine.applyPoll(
        engine.beginPoll(),
        RemindersFetch.Ok(ReminderSnapshot(servidor, reminders.toList())),
    )
}

fun EngineFixture.scheduledFor(oc: String): ReminderEntry =
    store.state.entries.first { it.ocurrencia == oc }

fun failingStore(throwIt: Boolean): ReminderStore = object : ReminderStore {
    private var state = ReminderState()
    override fun load(): ReminderState = state
    override fun save(state: ReminderState): Boolean {
        if (throwIt) throw IllegalStateException("disco lleno")
        this.state = state
        return false
    }
}

fun duplicateState(trigger: Long): ReminderState = ReminderState(
    entries = listOf(
        entry(oc = "a", venc = S0 - 1, trigger = trigger, phase = EntryPhase.SCHEDULED),
        entry(oc = "a", venc = S0 - 1, trigger = trigger, phase = EntryPhase.SOUNDING, started = T0),
    ),
    savedElapsedRealtimeMs = 1_000_000L,
)

fun expireSound(f: EngineFixture) {
    f.clock.advance(ReminderEngine.MAX_ALERT_MS)
    f.engine.tick()
    assertTrue(f.player.stops >= 1)
}

internal val baseNow = TEST_BASE_NOW

internal val baseServer = TEST_BASE_SERVER

internal val enrollment = StoredEnrollment(
    URL("https://127.0.0.1:8443"),
    "sha256/" + "A".repeat(43) + "=",
    "ab".repeat(32),
    false,
)

internal fun alarm(
    ocurrencia: String = "r",
    vencimiento: Long = baseServer - 1,
    estado: ReminderStatus = ReminderStatus.SONANDO,
    tipo: ReminderType = ReminderType.ALARMA,
) = testRemote(ocurrencia, tipo, "texto", vencimiento, estado)

internal class Transport {
    data class Call(val method: String, val url: String, val timeoutMs: Int, val body: String?)
    val calls = mutableListOf<Call>()
    var responder: (Call) -> CoreHttpResult = {
        CoreHttpResult(200, """{"servidor":1700000000,"recordatorios":[]}""")
    }

    fun client(): CoreRemindersClient =
        CoreRemindersClient { method, url, _, _, body, timeoutMs ->
            val call = Call(method, url.toString(), timeoutMs, body)
            calls += call
            responder(call)
        }
}

internal fun snapshot(servidor: Long, vararg reminders: RemoteReminder): String {
    val items = reminders.joinToString(",") { r ->
        val tipo = when (r.tipo) {
            ReminderType.RECORDATORIO -> "recordatorio"
            ReminderType.ALARMA -> "alarma"
            ReminderType.TEMPORIZADOR -> "temporizador"
        }
        val estado = when (r.estado) {
            ReminderStatus.PENDIENTE -> "pendiente"
            ReminderStatus.SONANDO -> "sonando"
            ReminderStatus.VENCIDO -> "vencido"
        }
        """{"ocurrencia":"${r.ocurrencia}","tipo":"$tipo","texto":"${r.texto}","vencimiento":${r.vencimiento},"estado":"$estado","pospuesto":${r.pospuesto}}"""
    }
    return """{"servidor":$servidor,"recordatorios":[$items]}"""
}

internal fun fixture(
    state: ReminderState = ReminderState(),
    clock: TestClock = TestClock(TEST_BASE_NOW),
    elapsed: TestElapsed = TestElapsed(0),
): EngineFixture = EngineFixture(state = state, clock = clock, elapsed = elapsed)

internal fun EngineFixture.sec() = clock.now / 1000

internal fun EngineFixture.fire() {
    for ((k, t) in alarms.scheduled.toList()) if (t <= clock.now) engine.onLocalAlarm(k)
    engine.tick()
}

internal fun reminderState(
    entries: List<ReminderEntry>,
    pending: List<PendingAction> = emptyList(),
) = ReminderState(
    entries = entries,
    pendingActions = pending,
    savedElapsedRealtimeMs = 0L,
)

internal fun futureScheduledState(key: ReminderKey, triggerAtMillis: Long) = reminderState(
    entries = listOf(
        ReminderEntry(
            ocurrencia = key.ocurrencia,
            tipo = ReminderType.ALARMA,
            texto = "programada",
            vencimiento = key.vencimiento,
            triggerAtMillis = triggerAtMillis,
            phase = EntryPhase.SCHEDULED,
        ),
    ),
    pending = listOf(
        PendingAction(key, ReminderActionType.POSPONER, queuedAtMillis = TEST_BASE_NOW),
    ),
)
