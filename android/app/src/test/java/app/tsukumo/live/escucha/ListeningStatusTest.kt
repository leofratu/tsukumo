package app.tsukumo.live.escucha

import app.tsukumo.live.webrtc.LiveSessionStateMachine
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class ListeningStatusTest {
    @After
    fun dejarEnReposo() {
        val machine = machine()
        machine.tryBeginTrigger()
        machine.resetToIdle()
    }

    private fun machine(beforeRecording: (LiveSessionStateMachine.Transition) -> Unit = {}) =
        LiveSessionStateMachine { transition ->
            beforeRecording(transition)
            ListeningStatus.recordLiveState(transition)
        }

    @Test
    fun avisoAtrasadoDeClosingNoPisaIdle() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val machine = machine { transition ->
            if (transition.to == LiveSessionStateMachine.State.CLOSING) {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }
        machine.tryBeginTrigger()
        val closer = thread { machine.beginClosing("cierre pedido") }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        machine.resetToIdle("sesion cerrada")
        release.countDown()
        closer.join(5_000)

        assertEquals("IDLE", ListeningStatus.lastLiveState)
        assertEquals("sesion cerrada", ListeningStatus.lastLiveDetail)
        assertFalse(ListeningStatus.isLiveSessionActive)
    }

    @Test
    fun unaSesionNuevaNoPierdeContraLaAnterior() {
        val anterior = machine()
        repeat(3) {
            anterior.tryBeginTrigger("anterior")
            anterior.beginClosing()
            anterior.resetToIdle()
        }

        val nueva = machine()
        nueva.tryBeginTrigger("nueva")
        assertEquals("CREATING_OFFER", ListeningStatus.lastLiveState)
        assertEquals("nueva", ListeningStatus.lastLiveDetail)

        nueva.resetToIdle("fin nueva")
        assertEquals("IDLE", ListeningStatus.lastLiveState)

        anterior.tryBeginTrigger("otra vez")
        assertEquals("otra vez", ListeningStatus.lastLiveDetail)
    }
}
