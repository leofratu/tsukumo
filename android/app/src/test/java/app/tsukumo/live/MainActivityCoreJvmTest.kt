package app.tsukumo.live

import android.content.DialogInterface
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.core.CoreLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito
import org.mockito.Mockito.mockConstruction
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class MainActivityCoreJvmTest {
    private val url = "https://127.0.0.1:8443"
    private val pin = "sha256/" + "A".repeat(43) + "="
    private val token = "ab".repeat(32)

    private fun MainActivityJvmHarness.saveEnrollment() {
        store.save(java.net.URL(url), pin, token)
    }

    @Test
    fun `the screen offers no provider selector`() {
        MainActivityJvmHarness().use { h ->
            h.create()
            assertEquals(0, h.spinnersBuilt)
        }
    }

    @Test
    fun `saved endpoint failure leaves the fields empty and disables unenroll`() {
        MainActivityJvmHarness().use { h ->
            h.saveEnrollment()
            h.armSavedEndpointError()

            h.launch()

            assertEquals("", h.editState(h.editText(h.string(R.string.enroll_url_hint))).editValue)
            assertEquals("", h.editState(h.editText(h.string(R.string.enroll_pin_hint))).editValue)
            val unenroll = h.button(h.string(R.string.unenroll_button))
            assertFalse("sin endpoint legible no se puede desenrolar", h.state(unenroll).enabled)
            assertTrue(h.dialogs.isEmpty())
        }
    }

    @Test
    fun `saved endpoint failure before an unenroll click keeps the dialog closed`() {
        MainActivityJvmHarness().use { h ->
            h.saveEnrollment()
            h.launch()
            assertEquals(
                url,
                h.editState(h.editText(h.string(R.string.enroll_url_hint))).editValue,
            )
            assertEquals(
                pin,
                h.editState(h.editText(h.string(R.string.enroll_pin_hint))).editValue,
            )
            assertTrue(h.state(h.button(h.string(R.string.unenroll_button))).enabled)

            h.armSavedEndpointError()
            h.clickButton(h.string(R.string.unenroll_button))

            assertTrue("sin registro legible no se abre la confirmación", h.dialogs.isEmpty())
        }
    }

    @Test
    fun `unenroll confirmation opens once while it is showing and destroy dismisses it`() {
        MainActivityJvmHarness().use { h ->
            h.saveEnrollment()
            h.launch()

            h.clickButton(h.string(R.string.unenroll_button))
            assertEquals(1, h.dialogs.size)
            val dialog = h.dialogs.single()
            assertTrue(h.dialogState(dialog).showing)

            h.clickButton(h.string(R.string.unenroll_button))
            assertEquals("un doble toque no abre dos diálogos", 1, h.dialogs.size)

            h.destroy()
            assertFalse(h.dialogState(dialog).showing)
            assertEquals(1, h.dialogState(dialog).dismisses)
        }
    }

    @Test
    fun `refresh during an enrollment keeps unenroll disabled until it ends`() {
        MainActivityJvmHarness().use { h ->
            val uiQueue = LinkedBlockingQueue<Runnable>()
            Mockito.doAnswer { invocation ->
                uiQueue.put(invocation.getArgument(0))
                Unit
            }.`when`(h.activity).runOnUiThread(any())
            h.saveEnrollment()
            h.launch()
            uiQueue.clear()
            val unenroll = h.button(h.string(R.string.unenroll_button))

            // La respuesta queda retenida: para la pantalla el registro sigue en curso.
            h.clickButton(h.string(R.string.enroll_button))
            val answer = uiQueue.poll(5, TimeUnit.SECONDS)
            assertNotNull("el registro no respondió", answer)
            h.resume()

            assertFalse("no se desenrola durante un registro", h.state(unenroll).enabled)

            // Primero llega el aviso de fin de CoreLink y después el resultado.
            answer!!.run()
            uiQueue.poll(5, TimeUnit.SECONDS)!!.run()
            assertTrue("al terminar el registro vuelve", h.state(unenroll).enabled)
        }
    }

    @Test
    fun `recreated screen waits for a successful enrollment`() {
        assertRecreatedScreenWaitsForEnrollment { 200 }
    }

    @Test
    fun `recreated screen waits for a rejected enrollment`() {
        assertRecreatedScreenWaitsForEnrollment { 401 }
    }

    @Test
    fun `recreated screen waits for an enrollment that throws`() {
        // Un Error atraviesa los catch de registro: solo un finally limpia la marca.
        assertRecreatedScreenWaitsForEnrollment { throw AssertionError("boom") }
    }

    @Test
    fun `recreated screen waits for an unenrollment`() {
        val entered = CountDownLatch(1)
        val answer = CountDownLatch(1)
        var worker: Thread? = null
        val erase = {
            worker = Thread.currentThread()
            entered.countDown()
            answer.await(20, TimeUnit.SECONDS)
            Unit
        }
        MainActivityJvmHarness(erase = erase).use { h ->
            val uiQueue = h.queueUiThread()
            h.saveEnrollment()
            h.launch()
            h.clickButton(h.string(R.string.unenroll_button))
            val builder = h.dialogState(h.dialogs.single()).builder!!
            Mockito.mockingDetails(builder).invocations
                .first { it.method.name == "setPositiveButton" }
                .getArgument<DialogInterface.OnClickListener>(1)
                .onClick(h.dialogs.single(), DialogInterface.BUTTON_POSITIVE)
            assertTrue("el desenrolado no empezó", entered.await(5, TimeUnit.SECONDS))

            // Sin pausa: erase retiene el candado que pediría un nuevo acquire.
            h.launch()
            val enroll = h.lastButton(R.string.enroll_button)
            assertFalse("no se registra durante un desenrolado", h.state(enroll).enabled)
            val unenroll = h.lastButton(R.string.unenroll_button)
            assertFalse("no se desenrola dos veces", h.state(unenroll).enabled)

            uiQueue.keepOnlyFinalNotice()
            answer.countDown()
            uiQueue.runAfter(worker!!)
            assertTrue("al terminar vuelve «Registrar»", h.state(enroll).enabled)
        }
    }

    @Test
    fun `a failed unenrollment says the record was not deleted`() {
        var worker: Thread? = null
        val started = CountDownLatch(1)
        val erase: () -> Unit = {
            worker = Thread.currentThread()
            started.countDown()
            throw IOException("delete")
        }
        MainActivityJvmHarness(erase = erase).use { h ->
            val uiQueue = h.queueUiThread()
            h.saveEnrollment()
            h.launch()
            h.clickButton(h.string(R.string.unenroll_button))
            val builder = h.dialogState(h.dialogs.single()).builder!!
            Mockito.mockingDetails(builder).invocations
                .first { it.method.name == "setPositiveButton" }
                .getArgument<DialogInterface.OnClickListener>(1)
                .onClick(h.dialogs.single(), DialogInterface.BUTTON_POSITIVE)
            assertTrue("el desenrolado no empezó", started.await(5, TimeUnit.SECONDS))

            uiQueue.runAfter(worker!!)

            assertTrue(h.hasText(h.string(R.string.unenroll_failed)))
        }
    }

    @Test
    fun `final notice of an operation reads the mark already down`() {
        MainActivityJvmHarness().use { h ->
            h.saveEnrollment()
            val seen = mutableListOf<Boolean>()
            CoreLink.addListener { seen.add(CoreLink.busy) }

            CoreLink.enroll(h.activity, "no es una url", "", "")
            assertEquals("tras un rechazo", false, seen.lastOrNull())

            seen.clear()
            CoreLink.unenroll(h.activity)
            assertEquals("tras un desenrolado", false, seen.lastOrNull())
        }
    }

    private fun assertRecreatedScreenWaitsForEnrollment(probe: () -> Int) {
        val entered = CountDownLatch(1)
        val answer = CountDownLatch(1)
        var worker: Thread? = null
        val probeEvents = {
            worker = Thread.currentThread()
            entered.countDown()
            answer.await(20, TimeUnit.SECONDS)
            probe()
        }
        MainActivityJvmHarness(probeEvents = probeEvents).use { h ->
            val uiQueue = h.queueUiThread()
            h.saveEnrollment()
            h.launch()
            h.editText(h.string(R.string.enroll_token_hint)).setText(token)
            h.clickButton(h.string(R.string.enroll_button))
            assertTrue("el registro no empezó", entered.await(5, TimeUnit.SECONDS))

            h.pause()
            h.launch()
            val enroll = h.lastButton(R.string.enroll_button)
            val unenroll = h.lastButton(R.string.unenroll_button)
            assertFalse("no se lanza otro registro", h.state(enroll).enabled)
            assertFalse("no se desenrola durante un registro", h.state(unenroll).enabled)

            uiQueue.keepOnlyFinalNotice()
            answer.countDown()
            uiQueue.runAfter(worker!!)
            assertTrue("al terminar vuelve «Registrar»", h.state(enroll).enabled)
            assertTrue("al terminar vuelve «Desenrolar»", h.state(unenroll).enabled)
        }
    }

    private fun MainActivityJvmHarness.queueUiThread(): LinkedBlockingQueue<Runnable> {
        val uiQueue = LinkedBlockingQueue<Runnable>()
        Mockito.doAnswer { invocation ->
            uiQueue.put(invocation.getArgument(0))
            Unit
        }.`when`(activity).runOnUiThread(any())
        return uiQueue
    }

    /**
     * Atiende lo que ya estaba en cola y descarta lo que llegue con la marca
     * arriba, como si la pantalla lo atendiera en el acto. Así solo el aviso
     * final puede devolver los botones. Va después de `launch`, para quedar
     * detrás del aviso de la pantalla.
     */
    private fun LinkedBlockingQueue<Runnable>.keepOnlyFinalNotice() {
        while (true) (poll() ?: break).run()
        CoreLink.addListener { if (CoreLink.busy) clear() }
    }

    /** Espera a que el hilo publique todo y lo entrega a la pantalla. */
    private fun LinkedBlockingQueue<Runnable>.runAfter(worker: Thread) {
        worker.join(5_000)
        assertFalse("la operación no terminó", worker.isAlive)
        while (true) (poll() ?: return).run()
    }

    private fun MainActivityJvmHarness.lastButton(id: Int) =
        buttonRecords.last { it.second.text?.toString() == string(id) }.first

    @Test
    fun `stub url save normalizes valid input and shows the rejection reason`() {
        MainActivityJvmHarness(stringsFolder = "values-es").use { h ->
            h.launch()
            if (BuildConfig.DEBUG) {
                val urlField = h.editText(Settings.DEFAULT_WEBRTC_STUB_URL)
                urlField.setText("http://127.0.0.1:8765/")
                h.clickButton(h.string(R.string.dev_webrtc_save_url))
                assertTrue(
                    h.hasText(
                        String.format(
                            java.util.Locale.US,
                            h.string(R.string.dev_webrtc_url_saved),
                            "http://127.0.0.1:8765",
                        ),
                    ),
                )
                assertEquals("http://127.0.0.1:8765", h.prefs.values[Settings.KEY_WEBRTC_STUB_URL])

                urlField.setText("http://8.8.8.8")
                h.clickButton(h.string(R.string.dev_webrtc_save_url))
                assertTrue(h.hasText("stub_url solo acepta loopback o RFC1918 (host=8.8.8.8)"))
            } else {
                assertFalse(h.hasText(h.string(R.string.dev_webrtc_save_url)))
            }
        }
    }

    @Test
    fun `invalid stub url without exception message shows the fallback text`() {
        MainActivityJvmHarness().use { h ->
            h.launch()
            if (BuildConfig.DEBUG) {
                h.editText(Settings.DEFAULT_WEBRTC_STUB_URL).setText("not a url")
                val exceptions = mockConstruction(IllegalArgumentException::class.java) { mock, _ ->
                    Mockito.`when`(mock.message).thenReturn(null)
                }
                try {
                    h.clickButton(h.string(R.string.dev_webrtc_save_url))
                } finally {
                    exceptions.close()
                }
                assertTrue(h.hasText(h.string(R.string.dev_webrtc_url_invalid)))
            } else {
                assertFalse(h.hasText(h.string(R.string.dev_webrtc_save_url)))
                assertTrue(h.checkRecords.isEmpty())
            }
        }
    }
}
