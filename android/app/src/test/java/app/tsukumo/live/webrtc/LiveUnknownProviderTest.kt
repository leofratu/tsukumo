package app.tsukumo.live.webrtc

import app.tsukumo.live.webrtc.dialect.LiveDialects
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Lo que hace hoy la sesión cuando el proveedor no es uno conocido. */
class LiveUnknownProviderTest {

    companion object {
        /**
         * La primera sesión simulada de un JVM frío paga la carga e instrumentación de clases de
         * Mockito: varios segundos, que con la máquina cargada no caben en el plazo de una prueba.
         * Se paga una vez aquí, con su propio plazo.
         */
        @BeforeClass
        @JvmStatic
        fun calentar() {
            val harness = LiveWebRtcSessionJvmTest()
            val rig = harness.Rig(config = harness.baseConfig())
            rig.setup()
            try {
                rig.start()
                assertTrue("la sesion de calentamiento no llego a abrir", rig.awaitRunning(60_000))
            } finally {
                rig.close()
            }
        }
    }

    @Test
    fun `sin canal propio ni espera y con la oferta sin video`() {
        assertEquals("events", LiveDialects.profile(usesCoreCap = true, provider = "otro").clientChannel)
        assertFalse(awaitsInteractionConnected(usesCoreCap = true, liveProvider = "otro"))
        assertFalse(isServerEventsChannel("otro", "events"))
        assertFalse(LiveDialects.includeVideoForProvider("otro"))
    }

    @Test(timeout = 12_000)
    fun `la sesion por Core falla con un error claro sin conectar ni pedir sesion`() {
        val harness = LiveWebRtcSessionJvmTest()
        val signaling = LiveWebRtcSessionJvmTest.FakeSignaling(usesCore = true, provider = "otro")
        val rig = harness.Rig(
            config = harness.baseConfig().copy(liveProvider = "otro", sessionOrigin = SessionOrigin.WAKE_WORD),
            signaling = signaling,
        )
        rig.setup()
        try {
            rig.start()
            assertTrue("la sesion no termino", rig.done.await(8, TimeUnit.SECONDS))
            assertEquals("IllegalStateException: Proveedor de sesión desconocido: otro", rig.result.get()!!.error)
            assertTrue(signaling.exchanges.isEmpty())
            assertNull(rig.observerRef.get())
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `un dialecto que la app no conoce es un error claro sin pedir sesion`() {
        val harness = LiveWebRtcSessionJvmTest()
        val signaling = LiveWebRtcSessionJvmTest.FakeSignaling(usesCore = true, provider = "acme")
        val rig = harness.Rig(
            config = harness.baseConfig().copy(
                liveProvider = "acme",
                liveDialect = "otro",
                sessionOrigin = SessionOrigin.WAKE_WORD,
            ),
            signaling = signaling,
        )
        rig.setup()
        try {
            rig.start()
            assertTrue("la sesion no termino", rig.done.await(8, TimeUnit.SECONDS))
            assertEquals(
                "IllegalStateException: Esta versión de la app no sabe hablar el dialecto \"otro\" de acme. " +
                    "Actualiza la app o cambia el proveedor en Core.",
                rig.result.get()!!.error,
            )
            assertTrue(signaling.exchanges.isEmpty())
            assertNull(rig.observerRef.get())
        } finally {
            rig.close()
        }
    }

    @Test
    fun `la respuesta de Core con otro dialecto que el de la oferta se rechaza`() {
        assertNull(dialectMismatch("acme", offered = "openai", answered = null))
        assertNull(dialectMismatch("acme", offered = "openai", answered = "openai"))
        assertEquals(
            "Core habla el dialecto \"gemini\" y la oferta se armó para \"openai\". Vuelve a intentarlo.",
            dialectMismatch("acme", offered = "openai", answered = "gemini"),
        )
        assertEquals(
            "Proveedor de sesión desconocido: otro",
            dialectMismatch("otro", offered = "openai", answered = "otro"),
        )
    }

    @Test(timeout = 12_000)
    fun `un 201 con un dialecto desconocido corta la sesion y la cierra en Core`() {
        val harness = LiveWebRtcSessionJvmTest()
        val signaling = LiveWebRtcSessionJvmTest.FakeSignaling(usesCore = true, provider = "acme", dialect = "otro")
        val rig = harness.Rig(
            config = harness.baseConfig().copy(
                liveProvider = "acme",
                liveDialect = "openai",
                sessionOrigin = SessionOrigin.WAKE_WORD,
            ),
            signaling = signaling,
        )
        rig.setup()
        try {
            rig.start()
            assertTrue("la sesion no termino", rig.done.await(8, TimeUnit.SECONDS))
            assertEquals(
                "IllegalStateException: Esta versión de la app no sabe hablar el dialecto \"otro\" de acme. " +
                    "Actualiza la app o cambia el proveedor en Core.",
                rig.result.get()!!.error,
            )
            harness.awaitCoreClose()
            assertEquals(listOf("live_test"), signaling.closedIds.toList())
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `la ruta del servidor de prueba abre sesion aunque el proveedor guardado no se conozca`() {
        val harness = LiveWebRtcSessionJvmTest()
        val signaling = LiveWebRtcSessionJvmTest.FakeSignaling(usesCore = false)
        val rig = harness.Rig(
            config = harness.baseConfig().copy(liveProvider = "otro"),
            signaling = signaling,
        )
        rig.setup()
        try {
            rig.start()
            assertTrue("no llego a abrir: ${rig.result.get()?.error}", rig.awaitRunning())
            assertEquals(1, signaling.exchanges.size)
            assertNull(rig.result.get())
        } finally {
            rig.close()
        }
    }
}
