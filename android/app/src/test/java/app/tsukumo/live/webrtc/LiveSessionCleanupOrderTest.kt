package app.tsukumo.live.webrtc

import android.media.AudioFocusRequest
import android.media.AudioManager
import app.tsukumo.live.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.MediaConstraints
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.RTCStatsCollectorCallback
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Fija la secuencia entera de limpieza de [LiveWebRtcSession]: cada liberación,
 * en orden y con el hilo que la corre (`paso@hilo`).
 */
class LiveSessionCleanupOrderTest {
    private val host = LiveWebRtcSessionJvmTest()

    /** Una sesión con todos sus recursos anotando en un mismo registro. */
    private inner class Caso(
        renovable: Boolean = true,
        maxSegundos: Int = 30,
    ) {
        val registro = CopyOnWriteArrayList<String>()
        val motivo = AtomicReference<String?>()

        /** Nombre del paso que falla al liberarse; null, ninguno. */
        var falla: String? = null
        var conServidorYPista = true
        var esperaCierreEnCore = true

        /** El cierre llega de otro hilo mientras la sesión espera el final. */
        var cierreAsincrono = false

        @Volatile private var enLimpieza = false
        private val cierreEnCore = CountDownLatch(1)
        private val wakelockSuelto = CountDownLatch(1)

        val signaling = LiveWebRtcSessionJvmTest.FakeSignaling(
            usesCore = true,
            renewable = renovable,
            maxSeconds = maxSegundos,
        )
        val rig = host.Rig(
            config = host.baseConfig().copy(
                platformSdkInt = 31,
                onLocalResourcesReleased = { paso("aviso de recursos liberados") },
            ),
            signaling = signaling,
        )
        val canalServidor = LiveWebRtcSessionJvmTest.FakeChannel(currentState = DataChannel.State.OPEN)
        private val pistaRemota = Mockito.mock(MediaStreamTrack::class.java)
        private val receptor = Mockito.mock(RtpReceiver::class.java)

        fun paso(nombre: String) {
            val hilo = Thread.currentThread().name
            registro += "$nombre@${if (hilo == "session-jvm-test") "sesion" else hilo}"
            if (falla == nombre) throw IllegalStateException("falla $nombre")
        }

        private fun alLiberar(nombre: String) = org.mockito.stubbing.Answer<Any?> {
            paso(nombre)
            null
        }

        init {
            rig.setup()
            Mockito.`when`(receptor.track()).thenReturn(pistaRemota)
            Mockito.doAnswer {
                if (enLimpieza && !it.getArgument<Boolean>(0)) paso("pista remota muda")
                true
            }.`when`(pistaRemota).setEnabled(Mockito.anyBoolean())
            Mockito.doAnswer {
                if (!it.getArgument<Boolean>(0)) paso("pista local muda")
                true
            }.`when`(rig.audioTrack).setEnabled(Mockito.anyBoolean())
            Mockito.doAnswer(alLiberar("pista local liberada")).`when`(rig.audioTrack).dispose()
            Mockito.doAnswer(alLiberar("fuente de audio")).`when`(rig.audioSource).dispose()
            Mockito.doAnswer(alLiberar("conexion cerrada")).`when`(rig.pc).close()
            Mockito.doAnswer(alLiberar("conexion liberada")).`when`(rig.pc).dispose()
            Mockito.doAnswer(alLiberar("fabrica")).`when`(rig.factory).dispose()
            Mockito.doAnswer(alLiberar("modulo de audio")).`when`(rig.adm).release()
            Mockito.doAnswer {
                paso("contadores")
                rig.statsBehavior(it.getArgument(0))
                true
            }.`when`(rig.pc).getStats(any(RTCStatsCollectorCallback::class.java))
            Mockito.doAnswer(alLiberar("foco de audio"))
                .`when`(rig.audio).abandonAudioFocusRequest(any(AudioFocusRequest::class.java))
            Mockito.doAnswer(alLiberar("dispositivo de comunicacion"))
                .`when`(rig.audio).clearCommunicationDevice()
            Mockito.doAnswer {
                if (it.getArgument<Int>(0) == AudioManager.MODE_NORMAL) paso("modo de audio")
                null
            }.`when`(rig.audio).setMode(anyInt())
            Mockito.doAnswer {
                try {
                    paso("wakelock")
                } finally {
                    wakelockSuelto.countDown()
                }
                null
            }.`when`(rig.wakeLock).release()
            Mockito.`when`(rig.context.filesDir).thenAnswer {
                if (enLimpieza) paso("reporte guardado")
                rig.tempDir
            }
            rig.clientChannel.onRelease = { canal("cliente", it) }
            canalServidor.onRelease = { canal("servidor", it) }
            signaling.onClose = {
                try {
                    paso("cierre en Core")
                } finally {
                    cierreEnCore.countDown()
                }
            }
            // Un cierre desde otro hilo despierta a la sesión antes de terminar:
            // se espera a que acabe para que el orden sea siempre el mismo.
            signaling.complete = { _, _ ->
                if (cierreAsincrono) assertTrue(wakelockSuelto.await(5, TimeUnit.SECONDS))
                null
            }
            rig.onTransition = {
                if (it.to == LiveSessionStateMachine.State.CLOSING) paso("CLOSING")
                if (it.to == LiveSessionStateMachine.State.IDLE) paso("reposo")
            }
            rig.remoteConnectAction = { observer ->
                if (conServidorYPista) {
                    observer.onDataChannel(canalServidor)
                    observer.onAddTrack(receptor, emptyArray())
                }
                observer.onIceConnectionChange(rig.connectState)
            }
            rig.sessionThreadMocks = { simulacionesDelHilo() }
        }

        private fun canal(rol: String, operacion: String) =
            paso(if (operacion == "dispose") "canal $rol" else "observador del canal $rol")

        private fun simulacionesDelHilo(): List<AutoCloseable> {
            val ejecutores = Mockito.mockStatic(Executors::class.java) { llamada ->
                val fabrica = llamada.arguments.lastOrNull() as? ThreadFactory
                val espia: ExecutorService? = when (fabrica?.newThread {}?.name) {
                    "webrtc-end" -> Programador(fabrica, "ejecutor de fin")
                    "live-renew" -> Grupo(1, fabrica, alApagar = "ejecutor de renovacion")
                    "gemini-tool" -> Grupo(4, fabrica, alApagar = "ejecutor de herramientas")
                    "trial-playout" -> Grupo(1, fabrica, alEsperar = "playout cerrado")
                    "transcript" -> Grupo(1, fabrica, alEsperar = "transcripcion cerrada")
                    else -> null
                }
                espia ?: llamada.callRealMethod()
            }
            val reporte = Mockito.mockConstruction(SessionReport::class.java) { mock, _ ->
                Mockito.doAnswer {
                    if (it.getArgument<String>(0) == "close_reason") {
                        motivo.set(it.getArgument<Any?>(1) as String)
                        enLimpieza = true
                        paso("reporte")
                    }
                    null
                }.`when`(mock).put(anyString(), any())
                Mockito.`when`(mock.snapshot()).thenAnswer {
                    if (enLimpieza && registro.none { p -> p.startsWith("foto del reporte@") }) {
                        // El cierre en Core sale en su propio hilo: se le espera aquí.
                        if (esperaCierreEnCore) cierreEnCore.await(3, TimeUnit.SECONDS)
                        paso("foto del reporte")
                    }
                    org.json.JSONObject()
                }
            }
            val renovacion = Mockito.mockConstruction(SessionRenewal::class.java) { mock, _ ->
                Mockito.doAnswer(alLiberar("renovacion")).`when`(mock).onClosed()
            }
            val relay = Mockito.mockConstruction(ToolRelay::class.java) { mock, _ ->
                Mockito.doAnswer(alLiberar("relay de herramientas")).`when`(mock).close()
            }
            return listOf(ejecutores, reporte, renovacion, relay)
        }

        private inner class Grupo(
            hilos: Int,
            fabrica: ThreadFactory,
            private val alApagar: String? = null,
            private val alEsperar: String? = null,
        ) : ThreadPoolExecutor(hilos, hilos, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue(), fabrica) {
            override fun shutdownNow(): MutableList<Runnable> =
                super.shutdownNow().also { alApagar?.let { paso(it) } }

            override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean =
                super.awaitTermination(timeout, unit).also { alEsperar?.let { paso(it) } }
        }

        private inner class Programador(
            fabrica: ThreadFactory,
            private val alApagar: String,
        ) : ScheduledThreadPoolExecutor(1, fabrica) {
            override fun shutdownNow(): MutableList<Runnable> =
                super.shutdownNow().also { paso(alApagar) }
        }

        /** Corre [accion] en un hilo con nombre y espera a que termine. */
        fun desde(hilo: String, accion: () -> Unit) {
            val error = AtomicReference<Throwable?>()
            Thread({ runCatching(accion).onFailure { error.set(it) } }, hilo).apply {
                start()
                join(5_000)
            }
            error.get()?.let { throw it }
        }

        /** Con la sesión ya conectada y la pista adjunta corre [accion] en [hilo]. */
        fun alAdjuntarPista(hilo: String, accion: Caso.() -> Unit) {
            Mockito.`when`(rig.sender.setTrack(any(AudioTrack::class.java), Mockito.anyBoolean())).thenAnswer {
                desde(hilo) { accion() }
                true
            }
        }

        /** La conversación termina sola: se vacía el audio y pasa un cuadro en vivo. */
        fun terminaSola() = alAdjuntarPista("captura") {
            rig.clientChannel.signalState(DataChannel.State.OPEN)
            rig.clientChannel.deliver("""{"type":"interaction.connected"}""")
            rig.driveOneLiveFrame()
        }

        fun correr(antes: (LiveWebRtcSession) -> Unit = {}): Pair<List<String>, LiveWebRtcSession.SessionResult> =
            hastaElFinal(antes) {
                rig.launchError.get()?.let { throw it }
                registro.toList() to rig.result.get()!!
            }

        /** Para una limpieza que no logra devolver resultado: entrega lo que lanzó `run()`. */
        fun correrHastaElError(): Pair<List<String>, Throwable?> =
            hastaElFinal { registro.toList() to rig.launchError.get() }

        private fun <T> hastaElFinal(antes: (LiveWebRtcSession) -> Unit = {}, leer: () -> T): T {
            try {
                val session = rig.build()
                antes(session)
                rig.launch()
                assertTrue("la sesion no termino: $registro", rig.done.await(10, TimeUnit.SECONDS))
                return leer()
            } finally {
                rig.close()
            }
        }
    }

    private class Final(
        val nombre: String,
        val ok: Boolean,
        val faltan: Set<String>,
        val previos: List<String> = emptyList(),
        val motivo: String? = null,
        val renovable: Boolean = true,
        val maxSegundos: Int = 30,
        val antes: (Caso.(LiveWebRtcSession) -> Unit) = {},
        val preparar: Caso.() -> Unit = {},
    )

    private fun esperado(previos: List<String>, faltan: Set<String>): List<String> {
        val soloDebug = setOf("reporte guardado@sesion", "transcripcion cerrada@sesion")
        val limpieza = LIMPIEZA.filter { it !in faltan && (BuildConfig.DEBUG || it !in soloDebug) }
        return previos + limpieza
    }

    private fun comprobar(finales: List<Final>) {
        for (final in finales) {
            val caso = Caso(final.renovable, final.maxSegundos)
            caso.esperaCierreEnCore = "cierre en Core@core-close" !in final.faltan
            final.preparar(caso)
            val (registro, result) = caso.correr { final.antes(caso, it) }
            assertEquals(final.nombre, esperado(final.previos, final.faltan), registro)
            assertEquals("${final.nombre}: ${result.error}", final.ok, result.ok)
            final.motivo?.let { assertEquals(final.nombre, it, caso.motivo.get()) }
        }
    }

    @Test(timeout = 30_000)
    fun `a connected session releases everything in order however it is ended`() {
        fun cierre(
            nombre: String,
            hilo: String,
            motivo: String,
            ok: Boolean = true,
            accion: Caso.() -> Unit,
        ) = Final(
            nombre = nombre,
            ok = ok,
            faltan = setOf("wakelock@sesion"),
            previos = listOf("renovacion@$hilo", "CLOSING@$hilo", "wakelock@$hilo"),
            motivo = motivo,
            preparar = { alAdjuntarPista(hilo, accion) },
        )
        comprobar(
            listOf(
                Final(
                    nombre = "termina sola",
                    ok = true,
                    faltan = emptySet(),
                    previos = listOf("CLOSING@captura"),
                    preparar = { terminaSola() },
                ),
                cierre("usuario", "llamador", classifyCloseReason("manual")) {
                    rig.session!!.close("manual")
                },
                cierre("Core", "llamador", classifyCloseReason("cierre pendiente live_test")) {
                    rig.session!!.notePendingClose("live_test")
                },
                cierre("proveedor cierra el canal", "red", classifyCloseReason("cierre del canal de datos")) {
                    canalServidor.signalState(DataChannel.State.CLOSED)
                },
                cierre("proveedor manda error", "red", classifyCloseReason("quota"), ok = false) {
                    canalServidor.deliver("""{"type":"error","error":{"code":"quota"}}""")
                },
                Final(
                    nombre = "tiempo agotado",
                    ok = true,
                    faltan = setOf("renovacion@sesion", "ejecutor de renovacion@sesion", "wakelock@sesion"),
                    previos = listOf("CLOSING@webrtc-end", "wakelock@webrtc-end"),
                    motivo = classifyCloseReason("max_seconds=1"),
                    renovable = false,
                    maxSegundos = 1,
                    preparar = { cierreAsincrono = true },
                ),
            ),
        )
    }

    @Test(timeout = 30_000)
    fun `a session closed before connecting releases only what it created`() {
        val cerrado = listOf("CLOSING@llamador", "wakelock@llamador")
        comprobar(
            listOf(
                Final(
                    nombre = "antes de la oferta",
                    ok = true,
                    faltan = RENOVACION + LOCAL + REMOTA + FOCO + CORE + "wakelock@sesion",
                    previos = listOf("CLOSING@llamador"),
                    antes = { session -> desde("llamador") { session.close("manual") } },
                ),
                Final(
                    nombre = "con la oferta en curso",
                    ok = true,
                    faltan = RENOVACION + LOCAL + REMOTA + FOCO + CORE + "wakelock@sesion",
                    previos = cerrado,
                    preparar = {
                        Mockito.`when`(rig.pc.createOffer(any(SdpObserver::class.java), any(MediaConstraints::class.java)))
                            .thenAnswer {
                                desde("llamador") { rig.session!!.close("manual") }
                                null
                            }
                    },
                ),
                Final(
                    nombre = "mientras se espera a Core",
                    ok = true,
                    faltan = RENOVACION + LOCAL + REMOTA + FOCO + "wakelock@sesion",
                    previos = cerrado,
                    renovable = false,
                    preparar = {
                        signaling.exchangeBlock = { desde("llamador") { rig.session!!.close("manual") } }
                    },
                ),
            ),
        )
    }

    @Test(timeout = 60_000)
    fun `an exception at each stage releases only what it created`() {
        val sinConectar = RENOVACION + LOCAL + REMOTA + FOCO + CORE
        val sinConexion = sinConectar + CANAL_CLIENTE + CONEXION
        val sinFabrica = sinConexion + HERRAMIENTAS + "fabrica@sesion"
        val sinRespuesta = LOCAL + REMOTA + FOCO
        fun fallo(
            nombre: String,
            faltan: Set<String>,
            preparar: Caso.() -> Unit,
        ) = Final(nombre = nombre, ok = false, faltan = faltan, preparar = preparar)
        comprobar(
            listOf(
                fallo("modulo de audio", sinFabrica + "modulo de audio@sesion") {
                    rig.createAdmThrows = IllegalStateException("adm")
                },
                fallo("fabrica", sinFabrica) { rig.createFactoryThrows = IllegalStateException("fabrica") },
                fallo("conexion", sinConexion) { rig.createPcThrows = IllegalStateException("pc") },
                fallo("oferta", sinConectar) { rig.offerFailures = 2 },
                fallo("descripcion local", sinConectar) { rig.setLocalFailureMessage = "local" },
                fallo("oferta incompleta", sinConectar) { rig.offerSdp = "v=0\r\n" },
                fallo("Core no responde", sinConectar) {
                    signaling.exchangeError = java.io.IOException("sin respuesta")
                },
                fallo("proveedor distinto", RENOVACION + LOCAL + REMOTA + FOCO) { signaling.provider = "otro" },
                fallo("descripcion remota", sinRespuesta) { rig.setRemoteFailureMessage = "remota" },
                fallo("ICE", sinRespuesta) {
                    conServidorYPista = false
                    rig.connectState = PeerConnection.IceConnectionState.FAILED
                },
                Final(
                    nombre = "plazo de conexion",
                    ok = false,
                    faltan = sinRespuesta,
                    preparar = {
                        // Falla solo la conexión; la respuesta de Core llega.
                        rig.connectedOnRemote = false
                    },
                ),
                fallo("foco de audio", LOCAL + FOCO) {
                    Mockito.`when`(rig.audio.requestAudioFocus(any(AudioFocusRequest::class.java)))
                        .thenThrow(IllegalStateException("foco"))
                },
                fallo("fuente de audio", LOCAL) {
                    Mockito.`when`(rig.factory.createAudioSource(any(MediaConstraints::class.java)))
                        .thenThrow(IllegalStateException("fuente"))
                },
                fallo("pista local", LOCAL - "fuente de audio@sesion") {
                    Mockito.`when`(rig.factory.createAudioTrack(anyString(), any(org.webrtc.AudioSource::class.java)))
                        .thenThrow(IllegalStateException("pista"))
                },
                fallo("adjuntar la pista", emptySet()) { rig.setTrackResult = false },
            ),
        )
    }

    @Test(timeout = 60_000)
    fun `a resource failing on release does not stop the following ones`() {
        val previos = listOf("CLOSING@captura")
        val pasos = LIMPIEZA.map { it.substringBefore('@') }.distinct() -
            // No son liberaciones: la foto del reporte y la vuelta a reposo.
            setOf("foto del reporte", "reposo")
        for (paso in pasos) {
            val caso = Caso()
            caso.falla = paso
            caso.terminaSola()
            val (registro, result) = caso.correr()
            assertEquals("falla $paso", esperado(previos, emptySet()), registro)
            assertTrue("falla $paso: ${result.error}", result.ok)
            assertEquals("falla $paso", LiveSessionStateMachine.State.IDLE, caso.rig.states.last())
        }
    }

    @Test(timeout = 30_000)
    fun `a failing report snapshot skips saving it but still returns to idle`() {
        val caso = Caso()
        caso.falla = "foto del reporte"
        caso.terminaSola()
        val (registro, error) = caso.correrHastaElError()
        // La foto no tiene contención propia: se pierde el reporte guardado y `run()`
        // lanza, pero la transcripción se cierra y la sesión vuelve a reposo.
        assertEquals(
            esperado(listOf("CLOSING@captura"), pasos("reporte guardado")),
            registro,
        )
        assertEquals("falla foto del reporte", error?.message)
        assertEquals(LiveSessionStateMachine.State.IDLE, caso.rig.states.last())
    }

    private companion object {
        /** La limpieza completa de una sesión conectada que termina sola. */
        val LIMPIEZA = listOf(
            "renovacion@sesion",
            "contadores@sesion",
            "reporte@sesion",
            "pista remota muda@trial-playout",
            "playout cerrado@sesion",
            "pista remota muda@sesion",
            "pista local muda@sesion",
            "pista local liberada@sesion",
            "fuente de audio@sesion",
            "observador del canal cliente@sesion",
            "observador del canal servidor@sesion",
            "relay de herramientas@sesion",
            "ejecutor de herramientas@sesion",
            "canal cliente@sesion",
            "canal servidor@sesion",
            "conexion cerrada@sesion",
            "conexion liberada@sesion",
            "fabrica@sesion",
            "modulo de audio@sesion",
            "foco de audio@sesion",
            "dispositivo de comunicacion@sesion",
            "modo de audio@sesion",
            "ejecutor de renovacion@sesion",
            "ejecutor de fin@sesion",
            "wakelock@sesion",
            "aviso de recursos liberados@sesion",
            "cierre en Core@core-close",
            "foto del reporte@sesion",
            "reporte guardado@sesion",
            "transcripcion cerrada@sesion",
            "reposo@sesion",
        )

        fun pasos(vararg nombres: String) = nombres.mapTo(HashSet()) { nombre ->
            LIMPIEZA.single { it.substringBefore('@') == nombre }
        }

        val RENOVACION = pasos("renovacion", "ejecutor de renovacion")
        val LOCAL = pasos("pista local muda", "pista local liberada", "fuente de audio")
        val REMOTA = LIMPIEZA.filter {
            it.startsWith("pista remota") || "canal servidor" in it
        }.toSet()
        val FOCO = pasos("foco de audio")
        val CORE = pasos("cierre en Core")
        val CANAL_CLIENTE = pasos("observador del canal cliente", "canal cliente")
        val HERRAMIENTAS = pasos("relay de herramientas", "ejecutor de herramientas")
        val CONEXION = pasos("contadores", "conexion cerrada", "conexion liberada")
    }
}
