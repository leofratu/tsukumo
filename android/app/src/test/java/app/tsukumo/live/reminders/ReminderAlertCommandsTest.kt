package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderAlertCommandsTest {
    private val key = ReminderKey("prueba-alarma:7", 7)
    private val alert = ActiveAlert(
        key = key,
        tipo = ReminderType.ALARMA,
        texto = "despertar",
        quiet = false,
        startedAtMillis = 1_700_000_000_000,
    )

    @Test
    fun `an alarm command delivers the key to the engine and shows the resulting alert`() {
        val requested = mutableListOf<ReminderKey>()
        val shown = mutableListOf<ActiveAlert>()
        var noAlert = 0
        val commands = ReminderAlertCommands(
            requestAlarm = { requestedKey, onResult ->
                requested += requestedKey
                onResult(listOf(alert))
            },
            showAlert = { shown += it },
            noAlert = { noAlert++ },
        )

        commands.onAlarm(key)
        assertEquals(listOf(key), requested)
        assertEquals(listOf(alert), shown)
        assertEquals(0, noAlert)
    }

    @Test
    fun `the service alarm path calls onLocalAlarm on the runtime interface`() {
        val requested = mutableListOf<ReminderKey>()
        val shown = mutableListOf<ActiveAlert>()
        val runtime = object : ReminderAlarmRuntime {
            override fun onLocalAlarm(key: ReminderKey, onResult: (List<ActiveAlert>) -> Unit) {
                requested += key
                onResult(listOf(alert))
            }
        }
        val commands = ReminderAlertCommands(
            runtime = runtime,
            showAlert = { shown += it },
            noAlert = {},
        )
        commands.onAlarm(key)
        assertEquals(listOf(key), requested)
        assertEquals(listOf(alert), shown)
    }

    @Test
    fun `an alarm command with no visible alert asks for the discreet notification not a stale one`() {
        val shown = mutableListOf<ActiveAlert>()
        var noAlert = 0
        val commands = ReminderAlertCommands(
            requestAlarm = { _, onResult -> onResult(emptyList()) },
            showAlert = { shown += it },
            noAlert = { noAlert++ },
        )
        commands.onAlarm(key)
        assertTrue(shown.isEmpty())
        assertEquals(1, noAlert)
    }

    @Test
    fun `an alarm command whose engine throws still dismisses without a stale alert`() {
        val shown = mutableListOf<ActiveAlert>()
        var noAlert = 0
        val commands = ReminderAlertCommands(
            requestAlarm = { _, _ -> throw IllegalStateException("boom") },
            showAlert = { shown += it },
            noAlert = { noAlert++ },
        )
        commands.onAlarm(key)
        assertTrue(shown.isEmpty())
        assertEquals(1, noAlert)
    }

    @Test
    fun `an alarm command shows the alert for its key when another is visible`() {
        val other = alert.copy(key = ReminderKey("otro:8", 8), texto = "otro")
        val shown = mutableListOf<ActiveAlert>()
        val commands = ReminderAlertCommands(
            requestAlarm = { _, onResult -> onResult(listOf(other, alert)) },
            showAlert = { shown += it },
            noAlert = {},
        )
        commands.onAlarm(key)
        assertEquals(listOf(alert), shown)
    }
}
