package app.tsukumo.live.wakeword

import app.tsukumo.live.WakeWordService
import app.tsukumo.live.escucha.ListeningStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class WakeWordServiceHarnessTest : WakeWordServiceTestBase() {
    @Test
    fun `harness reports a destroy failure without masking the original test error`() {
        val harness = WakeWordServiceHarness()
        try {
            harness.create()
            val removals = AtomicInteger(0)
            harness.onRemoveCallbacks = {
                if (removals.incrementAndGet() == 2) {
                    throw IllegalStateException("remove fallo")
                }
            }
            val original = assertThrows(IllegalStateException::class.java) {
                harness.use {
                    throw IllegalStateException("error original")
                }
            }
            harness.onRemoveCallbacks = null
            assertEquals("error original", original.message)
            assertTrue(
                original.suppressed.any {
                    it is AssertionError && it.message.orEmpty().contains("destroy:")
                },
            )
            assertTrue(original.suppressed.single().message.orEmpty().contains("remove fallo"))
        } finally {
            harness.onRemoveCallbacks = null
        }
    }

    @Test
    fun `harness close fails when a service thread does not terminate`() {
        val harness = WakeWordServiceHarness()
        val end = CountDownLatch(1)
        var rogue: Thread? = null
        try {
            harness.create()
            harness.closeTimeoutMs = 150L
            rogue = harness.startTestThread("wake-word") {
                assertTrue(end.await(8, TimeUnit.SECONDS))
            }
            val error = assertThrows(AssertionError::class.java) { harness.close() }
            assertTrue(error.message.orEmpty().contains("timeout esperando hilos del servicio terminan"))
            assertTrue(error.message.orEmpty().contains("wake-word"))
        } finally {
            end.countDown()
            rogue?.join(8_000)
        }
        assertTrue(rogue == null || !rogue.isAlive)
        assertTrue(ListeningStatus.isRunning.not())
    }
}
