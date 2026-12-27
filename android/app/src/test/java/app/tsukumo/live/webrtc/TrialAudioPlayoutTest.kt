package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class TrialAudioPlayoutTest {
    private fun await(timeoutMs: Long = 2_000L, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(2)
        }
        return condition()
    }

    private fun awaitLast(applied: MutableList<Boolean>, expected: Boolean, timeoutMs: Long = 2_000L) =
        await(timeoutMs) { applied.isNotEmpty() && applied.last() == expected }

    @Test
    fun itCombinesTheFeederWishWithTheGateAtApplyTime() {
        val open = AtomicBoolean(false)
        val playout = TrialAudioPlayout { open.get() }
        val applied = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        playout.setTarget { applied.add(it) }
        playout.setWanted(true)
        assertTrue("aplica el estado vigente, no el pedido solo", awaitLast(applied, false))
        open.set(true)
        playout.refresh()
        assertTrue(awaitLast(applied, true))
        playout.setWanted(false)
        assertTrue(awaitLast(applied, false))
        playout.close()
    }

    @Test
    fun aNewTrackGetsTheCurrentStateAndNotAStaleCalculatedValue() {
        val open = AtomicBoolean(true)
        val playout = TrialAudioPlayout { open.get() }
        playout.setWanted(true)
        val first = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        playout.setTarget { first.add(it) }
        assertTrue(awaitLast(first, true))
        open.set(false)
        // El target cambia sin recalcular fuera del punto serializado.
        val second = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        playout.setTarget { second.add(it) }
        assertTrue("el target nuevo relee el estado, no hereda el viejo", awaitLast(second, false))
        playout.close()
    }

    @Test
    fun aNewTrackIsMutedBeforeOnAddTrackReturnsWhenTheGateIsClosed() {
        val playout = TrialAudioPlayout { false }
        val applied = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        // Deja el carril ocupado para que la única aplicación posible antes de
        // volver sea la directa de onAddTrack.
        playout.setTarget {
            blocked.countDown()
            release.await(3, TimeUnit.SECONDS)
        }
        playout.setWanted(true)
        assertTrue(blocked.await(2, TimeUnit.SECONDS))
        playout.applyToNewTarget { applied.add(it) }
        assertEquals("la aplicación directa ocurre antes de volver", listOf(false), applied.toList())
        release.countDown()
        playout.close(2_000)
    }

    @Test
    fun concurrentTogglesAlwaysConvergeToWantedAndOpen() {
        val open = AtomicBoolean(false)
        val playout = TrialAudioPlayout { open.get() }
        val last = AtomicReference<Boolean?>(null)
        playout.setTarget { last.set(it) }
        val start = CountDownLatch(1)
        val a = Thread {
            start.await()
            repeat(5_000) { playout.setWanted(it % 2 == 0) }
        }
        val b = Thread {
            start.await()
            repeat(5_000) { open.set(it % 2 == 0) }
        }
        val c = Thread {
            start.await()
            repeat(5_000) { playout.refresh() }
        }
        a.start()
        b.start()
        c.start()
        start.countDown()
        a.join(5_000)
        b.join(5_000)
        c.join(5_000)
        playout.setWanted(true)
        open.set(true)
        playout.setWanted(true)
        playout.refresh()
        assertTrue(
            "la pista termina en (pedido && abierta)",
            await(5_000) { last.get() == playout.isEffective() },
        )
        assertTrue(last.get() == true)
        playout.close()
    }

    @Test
    fun theFeederDoesNotWaitWhileTheSignalingThreadRefreshesUnderTheLock() {
        val signaling = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "test-signaling").apply { isDaemon = true }
        }
        val signalingThread = AtomicReference<Thread?>(null)
        val open = AtomicBoolean(true)
        val playout = TrialAudioPlayout { open.get() }
        val applied = AtomicBoolean(false)
        val trackArmed = AtomicBoolean(false)
        val trackEntered = CountDownLatch(1)
        val releaseRefresh = CountDownLatch(1)
        val refreshDone = CountDownLatch(1)
        val feederDone = CountDownLatch(1)
        val track: (Boolean) -> Unit = { value ->
            if (Thread.currentThread() === signalingThread.get()) {
                applied.set(value)
            } else if (trackArmed.get() && value) {
                trackEntered.countDown()
                runCatching { signaling.submit { applied.set(value) }.get(3, TimeUnit.SECONDS) }
            } else {
                applied.set(value)
            }
        }
        try {
            signaling.submit {
                signalingThread.set(Thread.currentThread())
                releaseRefresh.await(3, TimeUnit.SECONDS)
                // El hilo de señalización relee y reaplica mientras el feeder cambia el pedido.
                playout.refresh()
                refreshDone.countDown()
            }
            playout.setTarget(track)
            trackArmed.set(true)
            val feeder = Thread {
                try {
                    playout.setWanted(true)
                } finally {
                    feederDone.countDown()
                }
            }
            feeder.start()
            assertTrue("el feeder llegó a aplicar", trackEntered.await(2, TimeUnit.SECONDS))
            releaseRefresh.countDown()
            assertTrue(
                "el hilo de señalización no puede quedar trabado en refresh",
                refreshDone.await(2, TimeUnit.SECONDS),
            )
            assertTrue("el feeder no espera al hilo de señalización", feederDone.await(2, TimeUnit.SECONDS))
            feeder.join(2_000)
        } finally {
            runCatching { playout.close(1_000) }
            signaling.shutdownNow()
        }
    }

    @Test
    fun aChangeDuringTheDirectApplyIsAppliedAfterwards() {
        val open = AtomicBoolean(false)
        val playout = TrialAudioPlayout { open.get() }
        val applied = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = AtomicBoolean(true)
        playout.setWanted(true)
        val addTrack = Thread {
            playout.applyToNewTarget { value ->
                applied.add(value)
                if (first.compareAndSet(true, false)) {
                    entered.countDown()
                    release.await(3, TimeUnit.SECONDS)
                }
            }
        }
        addTrack.start()
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        // La compuerta cambia mientras la aplicación directa está en vuelo.
        open.set(true)
        release.countDown()
        addTrack.join(2_000)
        assertTrue(
            "tras la aplicación directa se pide una pasada con el valor nuevo",
            await(2_000) { applied.contains(true) },
        )
        playout.close()
    }

    @Test
    fun closingDoesNotApplyAQueuedPassAfterTheTrackIsReleased() {
        val playout = TrialAudioPlayout { true }
        val applied = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        val inFlight = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = AtomicBoolean(true)
        playout.setWanted(true)
        playout.setTarget { value ->
            applied.add(value)
            if (first.compareAndSet(true, false)) {
                inFlight.countDown()
                release.await(3, TimeUnit.SECONDS)
            }
        }
        assertTrue("hay una aplicación en vuelo", inFlight.await(2, TimeUnit.SECONDS))
        // Deja una pasada encolada detrás de la que está en vuelo, con otro
        // valor para que no sea un no-op.
        playout.setWanted(false)
        val closeDone = CountDownLatch(1)
        val closeStarted = AtomicBoolean(false)
        val closer = Thread {
            closeStarted.set(true)
            playout.close(3_000)
            closeDone.countDown()
        }
        closer.start()
        while (!closeStarted.get()) Thread.sleep(2)
        release.countDown()
        assertTrue("el cierre termina", closeDone.await(3, TimeUnit.SECONDS))
        closer.join(2_000)
        assertEquals(
            "ninguna pasada encolada puede aplicar sobre la pista soltada",
            listOf(true, false),
            applied.toList(),
        )
    }

    @Test
    fun closingMutesTheTrackAndStopsApplying() {
        val open = AtomicBoolean(true)
        val playout = TrialAudioPlayout { open.get() }
        val applied = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        playout.setTarget { applied.add(it) }
        playout.setWanted(true)
        assertTrue(awaitLast(applied, true))
        playout.close(2_000)
        val sizeAfterClose = applied.size
        assertEquals("el cierre silencia la pista", false, applied.last())
        playout.setWanted(true)
        playout.refresh()
        playout.setTarget { applied.add(it) }
        Thread.sleep(100)
        assertEquals("después de cerrar no se aplica nada más", sizeAfterClose, applied.size)
    }

    @Test
    fun anApplyThatThrowsDoesNotEscapeTheLaneOrBreakLaterChanges() {
        val uncaught = AtomicReference<Throwable?>(null)
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "test-playout-throws").apply {
                isDaemon = true
                setUncaughtExceptionHandler { _, error -> uncaught.set(error) }
            }
        }
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        val lastApplied = AtomicReference<Boolean?>(null)
        val playout = TrialAudioPlayout(executor) { true }
        // El pedido va antes que el target para que el único intento sea con
        // la pista nueva y el valor que falla.
        playout.setWanted(true)
        playout.setTarget { value ->
            calls.incrementAndGet()
            if (value) throw IllegalStateException("falla de setEnabled")
            lastApplied.set(value)
        }
        assertTrue("el carril intentó aplicar", await { calls.get() >= 1 })
        Thread.sleep(80)
        assertEquals("sin bucle de reintentos", 1, calls.get())
        assertEquals("la excepción no escapa al hilo del carril", null, uncaught.get())
        playout.setWanted(false)
        assertTrue("un cambio posterior vuelve a aplicarse", await { lastApplied.get() == false })
        playout.close()
    }

    @Test
    fun closingInterruptsAnApplicationStuckPastTheTimeout() {
        val playout = TrialAudioPlayout { true }
        val entered = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        playout.setTarget {
            entered.countDown()
            try {
                Thread.sleep(30_000)
            } catch (error: InterruptedException) {
                interrupted.countDown()
            }
        }
        playout.setWanted(true)
        assertTrue("la aplicación entró", entered.await(2, TimeUnit.SECONDS))
        val start = System.nanoTime()
        playout.close(200)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        assertTrue("el cierre no se cuelga", elapsedMs < 3_000)
        assertTrue("al vencer el plazo se interrumpe el carril", interrupted.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun closingWithAnApplicationInFlightDoesNotHang() {
        val playout = TrialAudioPlayout { true }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = AtomicBoolean(true)
        playout.setTarget { value ->
            if (value && first.compareAndSet(true, false)) {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }
        playout.setWanted(true)
        assertTrue("la aplicación en vuelo llegó a entrar", entered.await(2, TimeUnit.SECONDS))
        val start = System.nanoTime()
        playout.close(200)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        assertTrue("el cierre no se cuelga con una aplicación en vuelo", elapsedMs < 3_000)
        release.countDown()
    }

    @Test
    fun applyBeforeCloseAndAfterCloseRespectsTheStateAndClosedFlag() {
        val open = AtomicBoolean(true)
        val executor = Executors.newSingleThreadExecutor()
        val playout = TrialAudioPlayout(executor) { open.get() }
        val applied = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        playout.setWanted(true)
        // La pasada de setWanted corre antes de entregar la pista: si llega a
        // medias de applyToNewTarget aplica el mismo valor otra vez.
        executor.submit {}.get(2, TimeUnit.SECONDS)
        playout.applyToNewTarget { applied.add(it) }
        assertEquals(listOf(true), applied.toList())
        assertTrue(playout.isEffective())
        open.set(false)
        assertFalse(playout.isEffective())
        playout.close(2_000)
        applied.clear()
        playout.applyToNewTarget { applied.add(it) }
        playout.close(2_000)
        assertTrue("a closed playout never applies to new tracks", applied.isEmpty())
    }

    @Test
    fun applyToNewTargetReleasesScheduleWhenSetterThrowsAndWithoutTargetCloseIsSafe() {
        val open = AtomicBoolean(true)
        val playout = TrialAudioPlayout { open.get() }
        playout.setWanted(true)
        var thrown = false
        try {
            playout.applyToNewTarget { throw IllegalStateException("boom") }
        } catch (e: IllegalStateException) {
            thrown = true
        }
        assertTrue(thrown)
        // The scheduled retry applies the current value with a new target.
        val applied = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        playout.setTarget { applied.add(it) }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline && applied.isEmpty()) Thread.sleep(2)
        assertEquals(listOf(true), applied.toList())
        playout.close(2_000)

        val noTarget = TrialAudioPlayout { true }
        noTarget.close(2_000)
        noTarget.close(2_000)
    }

    @Test
    fun applyingToANewTrackWithNoWishSkipsTheGateAndStillAppliesMuted() {
        var gateReads = 0
        val playout = TrialAudioPlayout {
            gateReads++
            true
        }
        val applied = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        playout.applyToNewTarget { applied.add(it) }
        assertEquals(listOf(false), applied.toList())
        assertEquals("wanted false short-circuits the gate", 0, gateReads)
        assertFalse(playout.isEffective())
        playout.close()
    }

    @Test
    fun effectiveStateReadsTheWishOnlyWhileWantedAndOpen() {
        val open = AtomicBoolean(true)
        val playout = TrialAudioPlayout { open.get() }
        assertFalse(playout.isEffective())
        playout.setWanted(true)
        assertTrue(playout.isEffective())
        open.set(false)
        assertFalse(playout.isEffective())
        playout.close()
    }

    @Test
    fun aThrowingNewTrackApplicationStillReleasesThePassAndPropagates() {
        val playout = TrialAudioPlayout { true }
        playout.setWanted(true)
        val error = runCatching {
            playout.applyToNewTarget { throw IllegalStateException("boom") }
        }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        playout.close(500)
    }
}
