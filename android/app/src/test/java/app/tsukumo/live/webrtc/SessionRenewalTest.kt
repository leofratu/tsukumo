package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionRenewalTest {
    private var now = 0L
    private val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
    private val extended = mutableListOf<Int>()
    private val expired = mutableListOf<String>()
    private var renewCalls = 0
    private var outcome: RenewOutcome = RenewOutcome.Extended(240)
    private val queued = ArrayDeque<RenewOutcome>()

    private fun renewal(renewable: Boolean = true, capSeconds: Long = 120): SessionRenewal {
        val controller = SessionRenewal(
            renewable = renewable,
            initialCapSeconds = capSeconds,
            clockMs = { now },
            schedule = { delayMs, task -> scheduled += (now + delayMs) to task },
            dispatchNetwork = { task -> task() },
            renew = {
                renewCalls += 1
                queued.removeFirstOrNull() ?: outcome
            },
            onExtended = { extended += it },
            onExpired = { expired += it },
        )
        controller.start()
        return controller
    }

    private fun runDue(limit: Int = 10) {
        var runs = 0
        while (runs < limit) {
            val due = scheduled.filter { it.first <= now }.minByOrNull { it.first } ?: return
            scheduled.remove(due)
            now = maxOf(now, due.first)
            due.second()
            runs += 1
        }
    }

    @Test
    fun `the server-channel stub never renews`() {
        assertEquals(RenewOutcome.Unsupported, StubSignalingClient("http://127.0.0.1:9").renewSession("live_1"))
    }

    @Test
    fun `without renewable nothing is renewed and the deadline closes as expired`() {
        val controller = renewal(renewable = false)
        now = 60_000
        runDue()
        assertEquals(0, renewCalls)
        assertTrue(extended.isEmpty())
        now = 120_000
        runDue()
        assertEquals(listOf("expired"), expired)
        controller.onClosed()
    }

    @Test
    fun `a renewable session renews each time half of the current segment remains`() {
        queued.addAll(listOf(RenewOutcome.Extended(240), RenewOutcome.Extended(360), RenewOutcome.Extended(480)))
        val controller = renewal()
        now = 59_999
        runDue()
        assertEquals(0, renewCalls)
        now = 60_000
        runDue()
        assertEquals(1, renewCalls)
        assertEquals(listOf(240), extended)

        now = 179_999
        runDue()
        assertEquals(1, renewCalls)
        now = 180_000
        runDue()
        assertEquals(2, renewCalls)
        assertEquals(listOf(240, 360), extended)

        now = 299_999
        runDue()
        assertEquals(2, renewCalls)
        now = 300_000
        runDue()
        assertEquals(3, renewCalls)
        assertEquals(listOf(240, 360, 480), extended)
        assertTrue(expired.isEmpty())
        controller.onClosed()
    }

    @Test
    fun `an idempotent answer keeps the deadline without counting a renewal twice`() {
        outcome = RenewOutcome.Extended(120)
        val controller = renewal()
        now = 60_000
        runDue(limit = 1)
        assertEquals(1, renewCalls)
        assertTrue(extended.isEmpty())
        now = 119_000
        runDue(limit = 3)
        assertTrue(expired.isEmpty())
        now = 120_000
        runDue()
        assertEquals(listOf("expired"), expired)
        assertTrue(extended.isEmpty())
        controller.onClosed()
    }

    @Test
    fun `a budget rejection stops renewing and the session ends at the current deadline`() {
        outcome = RenewOutcome.Budget
        val controller = renewal()
        now = 60_000
        runDue()
        assertEquals(1, renewCalls)
        now = 100_000
        runDue()
        assertEquals(1, renewCalls)
        assertTrue(expired.isEmpty())
        now = 120_000
        runDue()
        assertEquals(listOf("budget"), expired)
        controller.onClosed()
    }

    @Test
    fun `a gone session also stops renewing and expires at the deadline`() {
        outcome = RenewOutcome.NotFound
        val controller = renewal()
        now = 60_000
        runDue()
        assertEquals(1, renewCalls)
        now = 120_000
        runDue()
        assertEquals(listOf("expired"), expired)
        controller.onClosed()
    }

    @Test
    fun `a network failure is retried while time remains and then a recovery renews`() {
        outcome = RenewOutcome.Network
        val controller = renewal()
        now = 60_000
        runDue()
        assertEquals(1, renewCalls)
        assertTrue(expired.isEmpty())
        now = 62_000
        outcome = RenewOutcome.Extended(240)
        runDue()
        assertEquals(2, renewCalls)
        assertEquals(listOf(240), extended)
        assertTrue(expired.isEmpty())
        controller.onClosed()
    }

    @Test
    fun `a network failure that outlasts the deadline expires without renewing`() {
        outcome = RenewOutcome.Network
        val controller = renewal()
        now = 60_000
        runDue()
        assertEquals(1, renewCalls)
        now = 120_000
        runDue()
        assertEquals(listOf("expired"), expired)
        controller.onClosed()
    }

    @Test
    fun `an old expiry firing while the renewed deadline is applied does not close the session`() {
        val controller = SessionRenewal(
            renewable = true,
            initialCapSeconds = 120,
            clockMs = { now },
            schedule = { delayMs, task -> scheduled += (now + delayMs) to task },
            dispatchNetwork = { task -> task() },
            renew = { RenewOutcome.Extended(240) },
            onExtended = {
                extended += it
                // El vencimiento viejo vence justo en esta ventana, antes de
                // que se agende el nuevo.
                now = 120_000
                runDue()
            },
            onExpired = { expired += it },
        )
        controller.start()
        now = 60_000
        runDue()
        assertEquals(listOf(240), extended)
        assertTrue(expired.isEmpty())
        now = 239_999
        runDue()
        assertTrue(expired.isEmpty())
        now = 240_000
        runDue()
        assertEquals(listOf("expired"), expired)
        controller.onClosed()
    }

    @Test
    fun `an extended callback that throws still leaves an expiry and a next renewal`() {
        queued.addAll(listOf(RenewOutcome.Extended(240), RenewOutcome.Unsupported))
        val controller = SessionRenewal(
            renewable = true,
            initialCapSeconds = 120,
            clockMs = { now },
            schedule = { delayMs, task -> scheduled += (now + delayMs) to task },
            dispatchNetwork = { task -> task() },
            renew = {
                renewCalls += 1
                queued.removeFirstOrNull() ?: RenewOutcome.Unsupported
            },
            onExtended = {
                extended += it
                error("onStatus fallo")
            },
            onExpired = { expired += it },
        )
        controller.start()
        now = 60_000
        runDue()
        assertEquals(listOf(240), extended)
        assertTrue(expired.isEmpty())
        now = 239_999
        runDue()
        assertTrue(expired.isEmpty())
        now = 240_000
        runDue()
        assertEquals(listOf("expired"), expired)
        controller.onClosed()
    }

    @Test
    fun `a close during a renewal ignores the late answer and does not expire again`() {        var lateAnswer: (() -> Unit)? = null
        val controller = SessionRenewal(
            renewable = true,
            initialCapSeconds = 120,
            clockMs = { now },
            schedule = { delayMs, task -> scheduled += (now + delayMs) to task },
            dispatchNetwork = { task -> lateAnswer = task },
            renew = {
                renewCalls += 1
                RenewOutcome.Extended(240)
            },
            onExtended = { extended += it },
            onExpired = { expired += it },
        )
        controller.start()
        now = 60_000
        runDue()
        assertEquals(0, renewCalls)
        assertTrue(lateAnswer != null)
        controller.onClosed()
        lateAnswer?.invoke()
        now = 240_000
        runDue()
        assertTrue(extended.isEmpty())
        assertTrue(expired.isEmpty())
    }

    @Test
    fun `a throwing renew or unsupported answer stops the renewal without crashing`() {
        val controller = SessionRenewal(
            renewable = true,
            initialCapSeconds = 120,
            clockMs = { now },
            schedule = { delayMs, task -> scheduled += (now + delayMs) to task },
            dispatchNetwork = { task -> task() },
            renew = { throw IllegalStateException("boom") },
            onExtended = { extended += it },
            onExpired = { expired += it },
        )
        controller.start()
        now = 60_000
        runDue()
        assertTrue(expired.isEmpty())
        controller.onClosed()
        // A late scheduled tick after close must do nothing.
        now = 120_000
        runDue()
        assertTrue(expired.isEmpty())
        assertTrue(extended.isEmpty())
    }

    @Test
    fun `unsupported stops renewal and an early tick reschedules`() {
        outcome = RenewOutcome.Unsupported
        val controller = renewal()
        now = 60_000
        runDue(limit = 1)
        assertEquals(1, renewCalls)
        now = 120_000
        runDue()
        assertEquals(listOf("expired"), expired)
        controller.onClosed()

        now = 0L
        val earlySchedules = mutableListOf<Pair<Long, () -> Unit>>()
        val early = SessionRenewal(
            renewable = true,
            initialCapSeconds = 120,
            clockMs = { now },
            schedule = { delayMs, task -> earlySchedules += (now + delayMs) to task },
            dispatchNetwork = { task -> task() },
            renew = { RenewOutcome.Extended(120) },
            onExtended = { extended += it },
            onExpired = { expired += it },
        )
        early.start()
        // Tick manually at time 0 while more than half the segment remains.
        val tick = earlySchedules.first { it.first > 0 && it.first <= 60_000 }.second
        tick()
        assertTrue(earlySchedules.any { it.first == 60_000L })
        early.onClosed()
    }

    @Test
    fun `a late expiry after close and a closed tick are ignored`() {
        val schedules = mutableListOf<Pair<Long, () -> Unit>>()
        val controller = SessionRenewal(
            renewable = true,
            initialCapSeconds = 120,
            clockMs = { now },
            schedule = { delayMs, task -> schedules += (now + delayMs) to task },
            dispatchNetwork = { task -> task() },
            renew = { RenewOutcome.Extended(240) },
            onExtended = { extended += it },
            onExpired = { expired += it },
        )
        controller.start()
        controller.onClosed()
        now = 120_000
        for (entry in schedules.toList()) entry.second()
        assertTrue(expired.isEmpty())
        assertTrue(extended.isEmpty())
    }

    @Test
    fun `a start already past the renewal moment falls back to the retry delay`() {
        var clock = 0L
        val schedules = mutableListOf<Pair<Long, () -> Unit>>()
        val controller = SessionRenewal(
            renewable = true,
            initialCapSeconds = 10,
            clockMs = { clock },
            schedule = { delayMs, task -> schedules += (clock + delayMs) to task },
            dispatchNetwork = { it() },
            renew = { RenewOutcome.Extended(10) },
            onExtended = { extended += it },
            onExpired = { expired += it },
        )
        clock = 6_000
        controller.start()
        assertTrue(schedules.any { it.first == 8_500L })
        controller.onClosed()
    }

    @Test
    fun `an idempotent renewal after the renew moment schedules a retry`() {
        outcome = RenewOutcome.Extended(10)
        val controller = renewal(capSeconds = 10)
        now = 6_000
        runDue(limit = 1)
        assertEquals(1, renewCalls)
        assertTrue(extended.isEmpty())
        assertTrue(scheduled.any { it.first == 8_500L })
        controller.onClosed()
    }

    @Test
    fun `a second tick while the network request is in flight does nothing`() {
        val tasks = mutableListOf<Pair<Long, () -> Unit>>()
        val network = mutableListOf<() -> Unit>()
        var now = 0L
        var calls = 0
        val controller = SessionRenewal(
            renewable = true,
            initialCapSeconds = 120,
            clockMs = { now },
            schedule = { delayMs, task -> tasks += (now + delayMs) to task },
            dispatchNetwork = { task -> network += task },
            renew = {
                calls++
                RenewOutcome.Extended(240)
            },
            onExtended = { extended += it },
            onExpired = { expired += it },
        )
        controller.start()
        now = 60_000
        val tick = tasks.first { it.first <= now }.second
        tick()
        assertEquals(1, network.size)
        now = 60_001
        tick()
        assertEquals("tick while renewing is ignored", 0, calls)
        network.removeAt(0).invoke()
        assertEquals(listOf(240), extended)
        controller.onClosed()
    }

    @Test
    fun `a tick after close is ignored`() {
        val schedules = mutableListOf<Pair<Long, () -> Unit>>()
        val controller = SessionRenewal(
            renewable = true,
            initialCapSeconds = 120,
            clockMs = { now },
            schedule = { delayMs, task -> schedules += (now + delayMs) to task },
            dispatchNetwork = { it() },
            renew = { RenewOutcome.Extended(240) },
            onExtended = { extended += it },
            onExpired = { expired += it },
        )
        controller.start()
        val tick = schedules.first { it.first == 60_000L }.second
        controller.onClosed()
        tick()
        assertEquals(0, renewCalls)
        assertTrue(extended.isEmpty())
    }

    @Test
    fun `an idempotent renewal before the renew moment keeps the remaining wait`() {
        val controller = renewal(capSeconds = 120)
        val handle = SessionRenewal::class.java.getDeclaredMethod("handle", RenewOutcome::class.java)
        handle.isAccessible = true
        handle.invoke(controller, RenewOutcome.Extended(120))
        assertTrue(extended.isEmpty())
        controller.onClosed()
    }
}
