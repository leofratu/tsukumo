package app.tsukumo.live.webrtc

import android.os.SystemClock
import app.tsukumo.live.BuildConfig
import app.tsukumo.live.core.JsonMini
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.MockedConstruction
import org.mockito.MockedStatic
import org.mockito.Mockito
import org.webrtc.DataChannel
import org.webrtc.MediaStreamTrack
import org.webrtc.RtpReceiver
import java.io.File
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Qué efecto tiene cada mensaje del canal de datos, y en qué orden.
 *
 * Cada fila parte de una sesión nueva en el estado [Prior], aplica sus pasos y
 * compara la lista ordenada de efectos observables. `gemini` es Core con Gemini
 * (canal `events`); `resto` vale para Core con OpenAI y para el servidor de
 * pruebas local (canal `oai-events`), y ambos se corren. `DEFECTO` marca una
 * conducta de hoy que no se quiere: la fila la fija para que cambie a propósito.
 *
 * Es determinista: los ejecutores corren en línea, el planificador y el reloj
 * avanzan solo con [wait] y solo se anota lo que ocurre en el hilo que entrega
 * el mensaje.
 */
class LiveMessageEffectsTableTest {

    // ---- conexión ------------------------------------------------------------

    @Test
    fun conexionYCapturaDelMicrofono() = table(
        Row(
            "un cuadro de audio sin interaction.connected", Prior.CONNECTED, frame,
            gemini = emptyList(),
            rest = handover,
        ),
        Row(
            "interaction.connected abre el micrófono", Prior.CONNECTED,
            msg("""{"type":"interaction.connected"}"""), frame,
            gemini = listOf("transcripción interaction.connected") + handover,
        ),
        Row(
            "interaction.connected repetido", Prior.LIVE,
            msg("""{"type":"interaction.connected"}"""), frame,
            gemini = listOf("transcripción interaction.connected"),
        ),
    )

    // ---- fin de sesión -------------------------------------------------------

    @Test
    fun finPedidoPorElProveedor() {
        val serverEnd = listOf("estado=CLOSING", "fin motivo=other ok")
        fun ends(name: String, json: String, tail: List<String> = serverEnd) =
            Row(name, Prior.LIVE, msg(json), gemini = tail)
        table(
            ends("session.closed", """{"type":"session.closed"}"""),
            ends("interaction.completed", """{"type":"interaction.completed"}"""),
            ends("interaction.cancelled", """{"type":"interaction.cancelled"}"""),
            ends("status_update completed", statusUpdate("completed")),
            ends("status_update cancelled", statusUpdate("cancelled")),
            ends(
                "status_update failed", statusUpdate("failed"),
                listOf("log error.code=failed", "estado=CLOSING", "fin motivo=other error=failed"),
            ),
            ends(
                "error con código", """{"type":"error","error":{"code":"quota","message":"x"}}""",
                listOf("log error.code=quota", "estado=CLOSING", "fin motivo=other error=quota"),
            ),
            ends(
                "error sin código", """{"type":"error"}""",
                listOf("log error.code=unknown", "estado=CLOSING", "fin motivo=other error=error"),
            ),
            ends(
                "error con código en blanco", """{"type":"error","error":{"code":"  "}}""",
                listOf("log error.code=unknown", "estado=CLOSING", "fin motivo=other error=error"),
            ),
            ends("event_type gana sobre type", """{"event_type":"session.closed","type":"otra.cosa"}"""),
            Row(
                "status_update en curso", Prior.LIVE, msg(statusUpdate("in_progress")),
                gemini = emptyList(),
            ),
            Row(
                "status_update sin status", Prior.LIVE, msg("""{"type":"interaction.status_update"}"""),
                gemini = emptyList(),
            ),
            Row(
                "requires_reconnection", Prior.LIVE, msg("""{"type":"interaction.requires_reconnection"}"""),
                gemini = listOf(cancel, "estado=CLOSING", "fin motivo=reconnection ok pide_reconexión"),
                rest = listOf("estado=CLOSING", "fin motivo=reconnection ok pide_reconexión"),
            ),
            Row(
                "cierre del canal de datos", Prior.LIVE, channelClosed,
                gemini = serverEnd,
            ),
        )
    }

    @Test
    fun mensajesDespuesDelFinOFueraDeOrden() = table(
        Row(
            "dos errores: manda el primero", Prior.LIVE,
            msg("""{"type":"error","error":{"code":"primero"}}"""),
            msg("""{"type":"error","error":{"code":"segundo"}}"""),
            gemini = listOf("log error.code=primero", "estado=CLOSING", "fin motivo=other error=primero"),
        ),
        Row(
            "error después de completed", Prior.LIVE,
            msg("""{"type":"interaction.completed"}"""),
            msg("""{"type":"error","error":{"code":"tarde"}}"""),
            gemini = listOf("estado=CLOSING", "log error.code=tarde", "fin motivo=other error=tarde"),
        ),
        Row(
            "requires_reconnection después de session.closed", Prior.LIVE,
            msg("""{"type":"session.closed"}"""),
            msg("""{"type":"interaction.requires_reconnection"}"""),
            gemini = listOf("estado=CLOSING", "fin motivo=other ok pide_reconexión"),
        ),
        Row(
            "function_call después de session.closed no va a Core", Prior.LIVE,
            msg("""{"type":"session.closed"}"""), msg(call("c1", "luz")),
            gemini = listOf(
                "estado=CLOSING",
                "transcripción function_call luz",
                "transcripción function_result luz error",
                result("c1", "luz", ERROR, error = true),
                "fin motivo=other ok",
                "reporte llamadas=1 resultados=1 no_dirigidas=0",
            ),
            rest = listOf(
                "estado=CLOSING",
                "transcripción function_call luz",
                "fin motivo=other ok",
                "reporte llamadas=1 resultados=0 no_dirigidas=0",
            ),
        ),
        Row(
            "function_call después de cerrar desde la pantalla no va a Core", Prior.LIVE,
            appClose, msg(call("c1", "luz")),
            gemini = listOf(
                cancel,
                "estado=CLOSING",
                "transcripción function_call luz",
                "transcripción function_result luz error",
                result("c1", "luz", ERROR, error = true),
                "fin motivo=screen ok",
                "reporte llamadas=1 resultados=1 no_dirigidas=0",
            ),
            rest = listOf(
                "estado=CLOSING",
                "transcripción function_call luz",
                "fin motivo=screen ok",
                "reporte llamadas=1 resultados=0 no_dirigidas=0",
            ),
        ),
        Row(
            "function_call después del cierre por silencio no va a Core", Prior.LIVE,
            wait(60_000), msg(call("c1", "luz")),
            gemini = listOf(
                cancel,
                "estado=CLOSING",
                "transcripción function_call luz",
                "transcripción function_result luz error",
                result("c1", "luz", ERROR, error = true),
                "fin motivo=idle ok",
                "reporte llamadas=1 resultados=1 no_dirigidas=0",
            ),
            rest = null,
        ),
        Row(
            "error después de cerrar desde la pantalla todavía marca el fallo", Prior.LIVE,
            appClose, msg("""{"type":"error","error":{"code":"tarde"}}"""),
            gemini = listOf(cancel, "estado=CLOSING", "log error.code=tarde", "fin motivo=screen error=tarde"),
            rest = listOf("estado=CLOSING", "log error.code=tarde", "fin motivo=screen error=tarde"),
        ),
    )

    // ---- entradas que no deben hacer nada -------------------------------------

    @Test
    fun entradasDesconocidasORotas() {
        fun nothing(name: String, json: String) = Row(name, Prior.LIVE, msg(json), gemini = emptyList())
        table(
            nothing("tipo desconocido", """{"type":"algo.nuevo","status":"failed"}"""),
            nothing("JSON inválido", """{"type": """),
            nothing("texto que no es JSON", "hola"),
            nothing("vacío", ""),
            nothing("sin tipo", """{"status":"completed"}"""),
            nothing("function_call sin call_id", """{"type":"function_call","name":"luz","arguments":{}}"""),
            nothing("function_call con call_id en blanco", call("  ", "luz")),
        )
    }

    // ---- transcripción y silencio ---------------------------------------------

    @Test
    fun transcripcionYSilencio() {
        val idleEnd = listOf(cancel, "estado=CLOSING", "fin motivo=idle ok")
        table(
            Row(
                "sin actividad, a los 59 s sigue", Prior.LIVE, wait(59_000),
                gemini = emptyList(),
            ),
            Row(
                "sin actividad, a los 60 s cierra", Prior.LIVE, wait(60_000),
                gemini = idleEnd, rest = emptyList(),
            ),
            Row(
                "transcripción del usuario aplaza el silencio", Prior.LIVE,
                wait(50_000), msg(transcript("start", "t1", "user")), wait(59_000),
                gemini = listOf("transcripción output.transcript.start de user"),
            ),
            Row(
                "delta sin source hereda el del transcript_id", Prior.LIVE,
                msg(transcript("start", "t1", "user")), wait(50_000),
                msg(transcript("delta", "t1", null, "hola")), wait(59_000),
                gemini = listOf(
                    "transcripción output.transcript.start de user",
                    "transcripción output.transcript.delta de user",
                ),
            ),
            Row(
                "transcripción del asistente no aplaza", Prior.LIVE,
                wait(50_000), msg(transcript("stop", "t2", "assistant")), wait(10_000),
                gemini = listOf("transcripción output.transcript.stop de assistant") + idleEnd,
                rest = listOf("transcripción output.transcript.stop de assistant"),
            ),
            Row(
                "audio en curso retiene el cierre hasta el stop", Prior.LIVE,
                msg(audio("start", "s1")), wait(70_000), msg(audio("stop", "s1")), wait(59_000), wait(1_000),
                gemini = listOf(
                    "transcripción output.audio.start s1",
                    "transcripción output.audio.stop s1",
                ) + idleEnd,
                rest = listOf(
                    "transcripción output.audio.start s1",
                    "transcripción output.audio.stop s1",
                ),
            ),
            Row(
                "audio sin stop vence a los 120 s", Prior.LIVE,
                msg(audio("start", "s1")), wait(119_000), wait(1_000),
                gemini = listOf("transcripción output.audio.start s1") + idleEnd,
                rest = listOf("transcripción output.audio.start s1"),
            ),
            Row(
                "stop sin start cuenta como actividad", Prior.LIVE,
                wait(50_000), msg(audio("stop", "s9")), wait(59_000),
                gemini = listOf("transcripción output.audio.stop s9"),
            ),
            Row(
                "output.interrupted solo se transcribe", Prior.LIVE,
                wait(50_000), msg("""{"type":"output.interrupted"}"""), wait(10_000),
                gemini = listOf("transcripción output.interrupted") + idleEnd,
                rest = listOf("transcripción output.interrupted"),
            ),
            Row(
                "no_es_para_mi deshace la actividad ajena", Prior.LIVE,
                wait(50_000), msg(transcript("start", "t1", "user")), msg(call("n1", "no_es_para_mi")), wait(10_000),
                gemini = listOf(
                    "transcripción output.transcript.start de user",
                    "transcripción function_call no_es_para_mi",
                ) + idleEnd + "reporte llamadas=1 resultados=0 no_dirigidas=1",
                rest = listOf(
                    "transcripción output.transcript.start de user",
                    "transcripción function_call no_es_para_mi",
                    "reporte llamadas=1 resultados=0 no_dirigidas=0",
                ),
            ),
            Row(
                "transcripción del usuario sin transcript_id aplaza el silencio", Prior.LIVE,
                wait(50_000), msg(transcript("delta", null, "user", "hola")), wait(59_000),
                gemini = listOf("transcripción output.transcript.delta de user"),
            ),
            Row(
                "sin transcript_id ni source no aplaza", Prior.LIVE,
                msg(transcript("start", "t1", "user")), wait(50_000),
                msg(transcript("delta", null, null, "hola")), wait(10_000),
                gemini = listOf(
                    "transcripción output.transcript.start de user",
                    "transcripción output.transcript.delta",
                ) + idleEnd,
                rest = listOf(
                    "transcripción output.transcript.start de user",
                    "transcripción output.transcript.delta",
                ),
            ),
            Row(
                "no_es_para_mi repetido: cada uno cuenta", Prior.LIVE,
                msg(call("n1", "no_es_para_mi")), msg(call("n1", "no_es_para_mi")),
                gemini = listOf(
                    "transcripción function_call no_es_para_mi",
                    "transcripción function_call no_es_para_mi",
                    "reporte llamadas=2 resultados=0 no_dirigidas=2",
                ),
                rest = listOf(
                    "transcripción function_call no_es_para_mi",
                    "transcripción function_call no_es_para_mi",
                    "reporte llamadas=2 resultados=0 no_dirigidas=0",
                ),
            ),
        )
    }

    // ---- herramientas ----------------------------------------------------------

    @Test
    fun herramientasQueVanACore() {
        val sent1 = "reporte llamadas=1 resultados=1 no_dirigidas=0"
        val ignored = "reporte llamadas=1 resultados=0 no_dirigidas=0"
        fun relay(name: String, json: String, tool: String, args: String, core: Core = Core.OK, message: String = "listo") =
            Row(
                name, Prior.LIVE, msg(json), core = core,
                gemini = listOf(
                    "transcripción function_call $tool",
                    "core $tool c1 $args",
                    "transcripción function_result $tool" + if (core == Core.OK) "" else " error",
                    result("c1", tool, message, error = core != Core.OK),
                    sent1,
                ),
                rest = listOf("transcripción function_call $tool", ignored),
            )
        fun rejected(name: String, json: String) = Row(
            name, Prior.LIVE, msg(json),
            gemini = listOf(
                "transcripción function_call luz",
                "transcripción function_result luz error",
                result("c1", "luz", ERROR, error = true),
                sent1,
            ),
            rest = listOf("transcripción function_call luz", ignored),
        )
        table(
            relay("objeto como argumentos", call("c1", "luz", """{"a":1}"""), "luz", """{"a":1}"""),
            relay("argumentos como texto JSON", call("c1", "luz", """"{\"a\":1}""""), "luz", """{"a":1}"""),
            relay("prefijo google:", call("c1", "google:luz"), "luz", "{}"),
            relay("herramienta desconocida", call("c1", "inventada"), "inventada", "{}"),
            relay("Core responde error", call("c1", "luz"), "luz", "{}", Core.ERROR, "no"),
            relay("Core lanza", call("c1", "luz"), "luz", "{}", Core.THROWS, ERROR),
            rejected("argumentos que no son objeto", call("c1", "luz", "[1]")),
            rejected("sin argumentos", """{"type":"function_call","call_id":"c1","name":"luz"}"""),
            Row(
                "sin nombre", Prior.LIVE, msg("""{"type":"function_call","call_id":"c1","arguments":{}}"""),
                gemini = listOf("transcripción function_call ", result("c1", "", ERROR, error = true), sent1),
                rest = listOf("transcripción function_call ", ignored),
            ),
            Row(
                "call_id repetido", Prior.LIVE, msg(call("c1", "luz")), msg(call("c1", "luz")),
                gemini = listOf(
                    "transcripción function_call luz",
                    "core luz c1 {}",
                    "transcripción function_result luz",
                    result("c1", "luz", "listo"),
                    "transcripción function_call luz",
                    "reporte llamadas=2 resultados=1 no_dirigidas=0",
                ),
                rest = listOf(
                    "transcripción function_call luz",
                    "transcripción function_call luz",
                    "reporte llamadas=2 resultados=0 no_dirigidas=0",
                ),
            ),
            Row(
                "call_id repetido con la primera en vuelo", Prior.LIVE,
                duringCore(call("c1", "luz")), msg(call("c1", "luz")), wait(60_000),
                gemini = listOf(
                    "transcripción function_call luz",
                    "core luz c1 {}",
                    "transcripción function_call luz",
                    "transcripción function_result luz",
                    result("c1", "luz", "listo"),
                    cancel,
                    "estado=CLOSING",
                    "fin motivo=idle ok",
                    "reporte llamadas=2 resultados=1 no_dirigidas=0",
                ),
                rest = listOf("transcripción function_call luz", ignored),
            ),
            // El silencio previo hace que solo el registro de la herramienta evite el cierre.
            relay("una herramienta en vuelo retiene el silencio", call("c1", "luz"), "luz", "{}")
                .after(wait(50_000), duringCore(waitStep = 20_000)),
            // Con un silencio menor que el tope de la herramienta, registrarla no basta: tiene que retener.
            relay("en vuelo más allá del silencio configurado sigue abierta", call("c1", "luz"), "luz", "{}")
                .after(duringCore(waitStep = 45_000), idleMs = 30_000),
            Row(
                "no_es_para_mi se queda en la app", Prior.LIVE, msg(call("n1", "no_es_para_mi")),
                gemini = listOf(
                    "transcripción function_call no_es_para_mi",
                    "reporte llamadas=1 resultados=0 no_dirigidas=1",
                ),
                rest = listOf("transcripción function_call no_es_para_mi", ignored),
            ),
        )
    }

    @Test
    fun despedida() {
        val bye = listOf(
            "transcripción function_call terminar_conversacion",
            "transcripción function_result terminar_conversacion",
            result("g1", "terminar_conversacion", "Hasta luego."),
        )
        val end = listOf(cancel, "estado=CLOSING", "fin motivo=goodbye ok", "reporte llamadas=1 resultados=1 no_dirigidas=0")
        val ignored = listOf(
            "transcripción function_call terminar_conversacion",
            "reporte llamadas=1 resultados=0 no_dirigidas=0",
        )
        val goodbye = msg(call("g1", "terminar_conversacion"))
        val luz = listOf(
            "transcripción function_call luz",
            "core luz c1 {}",
            "transcripción function_result luz",
            result("c1", "luz", "listo"),
        )
        val end2 = listOf(cancel, "estado=CLOSING", "fin motivo=goodbye ok", "reporte llamadas=2 resultados=2 no_dirigidas=0")
        table(
            Row(
                "responde y todavía no cierra", Prior.LIVE, goodbye, wait(2_900),
                gemini = bye + "reporte llamadas=1 resultados=1 no_dirigidas=0", rest = ignored,
            ),
            Row(
                "sin audio cierra a los 3 s", Prior.LIVE, goodbye, wait(3_000),
                gemini = bye + end, rest = ignored,
            ),
            Row(
                "con audio espera al stop", Prior.LIVE,
                goodbye, msg(audio("start", "s1")), wait(5_000), msg(audio("stop", "s1")), wait(100),
                gemini = bye + "transcripción output.audio.start s1" + "transcripción output.audio.stop s1" + end,
                rest = listOf(
                    "transcripción function_call terminar_conversacion",
                    "transcripción output.audio.start s1",
                    "transcripción output.audio.stop s1",
                    "reporte llamadas=1 resultados=0 no_dirigidas=0",
                ),
            ),
            Row(
                "audio sin stop: tope de 8 s", Prior.LIVE,
                goodbye, msg(audio("start", "s1")), wait(7_900), wait(100),
                gemini = bye + "transcripción output.audio.start s1" + end,
                rest = listOf(
                    "transcripción function_call terminar_conversacion",
                    "transcripción output.audio.start s1",
                    "reporte llamadas=1 resultados=0 no_dirigidas=0",
                ),
            ),
            Row(
                "una herramienta después de la despedida sí va a Core", Prior.LIVE,
                goodbye, wait(1_000), msg(call("c1", "luz")), wait(2_000),
                gemini = bye + luz + end2,
                rest = listOf(
                    "transcripción function_call terminar_conversacion",
                    "transcripción function_call luz",
                    "reporte llamadas=2 resultados=0 no_dirigidas=0",
                ),
            ),
            Row(
                "despedida y luz seguidas: la luz sale una vez y todavía no cierra", Prior.LIVE,
                goodbye, msg(call("c1", "luz")), wait(2_900),
                gemini = bye + luz + "reporte llamadas=2 resultados=2 no_dirigidas=0",
                rest = listOf(
                    "transcripción function_call terminar_conversacion",
                    "transcripción function_call luz",
                    "reporte llamadas=2 resultados=0 no_dirigidas=0",
                ),
            ),
            Row(
                "despedida y luz seguidas: cierra a los 3 s", Prior.LIVE,
                goodbye, msg(call("c1", "luz")), wait(3_000),
                gemini = bye + luz + end2,
                rest = listOf(
                    "transcripción function_call terminar_conversacion",
                    "transcripción function_call luz",
                    "reporte llamadas=2 resultados=0 no_dirigidas=0",
                ),
            ),
            Row(
                "la despedida vence con la orden en vuelo: cierra a su hora y registra el resultado", Prior.LIVE,
                goodbye, duringCore(waitStep = 3_000), msg(call("c1", "luz")),
                gemini = bye + luz.take(2) + cancel + "estado=CLOSING" + luz.drop(2) +
                    "fin motivo=goodbye ok" + "reporte llamadas=2 resultados=2 no_dirigidas=0",
                rest = listOf(
                    "transcripción function_call terminar_conversacion",
                    "transcripción function_call luz",
                    "reporte llamadas=2 resultados=0 no_dirigidas=0",
                ),
            ),
            Row(
                "repetida: responde una vez y cierra una", Prior.LIVE, goodbye, goodbye, wait(3_000),
                gemini = bye + "transcripción function_call terminar_conversacion" + cancel + "estado=CLOSING" +
                    "fin motivo=goodbye ok" + "reporte llamadas=2 resultados=1 no_dirigidas=0",
                rest = listOf(
                    "transcripción function_call terminar_conversacion",
                    "transcripción function_call terminar_conversacion",
                    "reporte llamadas=2 resultados=0 no_dirigidas=0",
                ),
            ),
        )
    }

    // ---- canal propio del servidor ---------------------------------------------

    @Test
    fun canalDelServidor() = table(
        Row(
            "un canal del servidor con otra etiqueta se ignora", Prior.LIVE,
            Step.ServerChannel(label = "otro-canal"),
            gemini = listOf("canal del servidor ignorado"),
        ),
        Row(
            "la respuesta sale por el canal del servidor", Prior.LIVE,
            serverChannel, serverMsg(call("c1", "luz")),
            gemini = listOf(
                "transcripción function_call luz",
                "core luz c1 {}",
                "transcripción function_result luz",
                "servidor " + result("c1", "luz", "listo"),
                "reporte llamadas=1 resultados=1 no_dirigidas=0",
            ),
            rest = listOf("canal del servidor ignorado"),
        ),
        Row(
            "su cierre termina la sesión aunque el del cliente siga", Prior.LIVE,
            serverChannel, serverChannelClosed,
            gemini = listOf("estado=CLOSING", "fin motivo=other ok"),
            rest = listOf("canal del servidor ignorado"),
        ),
    )

    // ---- prueba de la palabra clave ---------------------------------------------

    @Test
    fun audioRemotoDuranteLaPruebaDeLaPalabraClave() {
        val start = msg(audio("start", "s1"))
        val started = "transcripción output.audio.start s1"
        val stop = msg(audio("stop", "s1"))
        val stopped = "transcripción output.audio.stop s1"
        fun userSays(text: String) = msg(transcript("delta", "t1", "user", text))
        val heard = "transcripción output.transcript.delta de user"
        val silentEnd = listOf(cancel, "estado=CLOSING", "fin motivo=not_addressed ok")
        fun row(name: String, vararg steps: Step, expected: List<String>) =
            Row(name, Prior.WAKE_WORD, *steps, gemini = expected, rest = null)
        table(
            row("respuesta en duda: muda hasta los 700 ms", start, wait(600), expected = listOf(started)),
            row(
                "respuesta en duda: suena a los 700 ms", start, wait(700),
                expected = listOf(started, "audio remoto=on"),
            ),
            row(
                "llamar por la palabra de activación abre de inmediato",
                userSays("${BuildConfig.WAKE_WORD.lowercase()} "),
                expected = listOf(heard, "audio remoto=on"),
            ),
            row(
                "hablar de otra cosa deja muda la respuesta", userSays("pongan las noticias ahora "), start, wait(700),
                expected = listOf(heard, started),
            ),
            row(
                "no_es_para_mi antes del audio lo silencia", msg(call("n1", "no_es_para_mi")), start, wait(700),
                expected = listOf(
                    "transcripción function_call no_es_para_mi",
                    started,
                    "reporte llamadas=1 resultados=0 no_dirigidas=1",
                ),
            ),
            row(
                "una herramienta abre antes de ir a Core", msg(call("c1", "luz")),
                expected = listOf(
                    "transcripción function_call luz",
                    "audio remoto=on",
                    "core luz c1 {}",
                    "transcripción function_result luz",
                    result("c1", "luz", "listo"),
                    "reporte llamadas=1 resultados=1 no_dirigidas=0",
                ),
            ),
            row(
                "la despedida abre antes de responder", msg(call("g1", "terminar_conversacion")),
                expected = listOf(
                    "transcripción function_call terminar_conversacion",
                    "audio remoto=on",
                    "transcripción function_result terminar_conversacion",
                    result("g1", "terminar_conversacion", "Hasta luego."),
                    "reporte llamadas=1 resultados=1 no_dirigidas=0",
                ),
            ),
            row("sin respuesta dirigida, a los 14 s sigue", wait(14_750), expected = emptyList()),
            row("sin respuesta dirigida, a los 15 s cierra", wait(15_000), expected = silentEnd),
            row(
                "sin stop de la transcripción la última palabra no cuenta",
                userSays("pongan las noticias"), start, wait(700),
                expected = listOf(heard, started, "audio remoto=on"),
            ),
            row(
                "el stop de la transcripción completa la frase ajena y deja muda la respuesta",
                userSays("pongan las noticias"), msg(transcript("stop", "t1", null)), start, wait(700),
                expected = listOf(heard, "transcripción output.transcript.stop de user", started),
            ),
            row(
                "una transcripción ajena sin transcript_id deja muda la respuesta",
                msg(transcript("delta", null, "user", "pongan las noticias ahora ")), start, wait(700),
                expected = listOf(heard, started),
            ),
            row(
                "la transcripción del usuario extiende el plazo de 15 s",
                wait(14_000), msg(transcript("start", "t1", "user")), wait(5_750),
                expected = listOf("transcripción output.transcript.start de user"),
            ),
            row(
                "vencida la extensión cierra a los 20 s",
                wait(14_000), msg(transcript("start", "t1", "user")), wait(6_000),
                expected = listOf("transcripción output.transcript.start de user") + silentEnd,
            ),
            row(
                "respuesta cortada antes de los 700 ms no supera la prueba",
                start, wait(600), stop, wait(14_400),
                expected = listOf(started, stopped) + silentEnd,
            ),
            row(
                "el stop de una respuesta que sonó supera la prueba y suelta el silencio",
                start, wait(700), stop, wait(61_000),
                expected = listOf(
                    started,
                    "audio remoto=on",
                    stopped,
                    cancel,
                    "estado=CLOSING",
                    "fin motivo=idle ok",
                ),
            ),
        )
    }

    // ---- la tabla ----------------------------------------------------------------

    private enum class Provider(val core: Boolean, val liveProvider: String) {
        GEMINI(true, "gemini"),
        OPENAI(true, "openai"),
        STUB(false, "gemini"),
    }

    private enum class Prior {
        /** Canal abierto e ICE conectado; sin `interaction.connected` ni audio. */
        CONNECTED,

        /** Conversación abierta desde la pantalla, con el micrófono en vivo. */
        LIVE,

        /** Como [LIVE], abierta por la palabra clave. */
        WAKE_WORD,
    }

    private enum class Core { OK, ERROR, THROWS }

    private sealed interface Step {
        class Message(val json: String, val fromServer: Boolean) : Step
        object Frame : Step
        class Wait(val ms: Long) : Step
        class ChannelClosed(val fromServer: Boolean) : Step
        class ServerChannel(val label: String?) : Step
        object AppClose : Step
        class DuringCore(val json: String?, val waitMs: Long) : Step
    }

    private fun msg(json: String): Step = Step.Message(json, fromServer = false)
    private fun serverMsg(json: String): Step = Step.Message(json, fromServer = true)
    private fun wait(ms: Long): Step = Step.Wait(ms)
    private val frame: Step = Step.Frame
    private val channelClosed: Step = Step.ChannelClosed(fromServer = false)
    private val serverChannel: Step = Step.ServerChannel(label = null)
    private val appClose: Step = Step.AppClose
    private val serverChannelClosed: Step = Step.ChannelClosed(fromServer = true)

    /** Arma lo que pasa mientras Core atiende la siguiente herramienta. */
    private fun duringCore(json: String? = null, waitStep: Long = 0): Step = Step.DuringCore(json, waitStep)

    private fun call(id: String, name: String, arguments: String = "{}") =
        """{"type":"function_call","call_id":"$id","name":"$name","arguments":$arguments}"""

    private fun transcript(kind: String, id: String?, source: String?, text: String? = null) =
        """{"type":"output.transcript.$kind"""" +
            (id?.let { ""","transcript_id":"$it"""" } ?: "") +
            (source?.let { ""","source":"$it"""" } ?: "") +
            (text?.let { ""","text":"$it"""" } ?: "") + "}"

    private fun audio(kind: String, stream: String) = """{"type":"output.audio.$kind","stream_id":"$stream"}"""

    private fun statusUpdate(status: String) = """{"type":"interaction.status_update","status":"$status"}"""

    private val cancel = """envía {"event_type":"interaction.cancel"}"""

    private fun result(id: String, name: String, message: String, error: Boolean = false) =
        """envía {"event_type":"function_result","call_id":"$id","name":"$name","is_error":$error,""" +
            """"result":{"mensaje":"$message"}}"""

    private val handover = listOf(
        "detector detenido",
        "estado=HANDOVER",
        "micrófono=on",
        "estado=LIVE",
        "parlante=abierto",
        "audio remoto=on",
    )

    /** `rest == null`: la fila solo existe con Gemini. Sin indicar, es igual que `gemini`. */
    private class Row(
        val name: String,
        val prior: Prior,
        vararg val steps: Step,
        val gemini: List<String>,
        val rest: List<String>? = gemini,
        val core: Core = Core.OK,
        /** Silencio configurado; null deja el de la sesión. */
        val idleMs: Long? = null,
    ) {
        /** La misma fila con [before] delante de sus pasos. */
        fun after(vararg before: Step, idleMs: Long? = null) =
            Row(name, prior, *before, *steps, gemini = gemini, rest = rest, core = core, idleMs = idleMs)
    }

    private fun table(vararg rows: Row) {
        val failures = StringBuilder()
        for (row in rows) {
            for (provider in Provider.values()) {
                val listed = (if (provider == Provider.GEMINI) row.gemini else row.rest) ?: continue
                val expected = listed.filter { BuildConfig.DEBUG || !it.startsWith(TRANSCRIPT) }
                val actual = Session(provider, row).use { it.play() }
                if (actual != expected) {
                    failures.append("\n[$provider] ${row.name}\n  esperado: $expected\n  obtenido: $actual")
                }
            }
        }
        assertTrue(failures.toString(), failures.isEmpty())
    }

    private inner class Session(private val provider: Provider, private val row: Row) : AutoCloseable {
        private val harness = LiveWebRtcSessionJvmTest()
        private val clock = AtomicLong(START_MS)
        private val scheduler = ManualScheduler(clock)
        private val delivering = Thread.currentThread()
        private val effects = mutableListOf<String>()
        private val release = CountDownLatch(1)
        private var transcriptLines = 0
        private var lastMessage = ""
        private var duringCore: Step.DuringCore? = null
        private val report = ConcurrentHashMap<Any, Any>()

        private val signaling = LiveWebRtcSessionJvmTest.FakeSignaling(
            usesCore = provider.core,
            maxSeconds = 3_600,
            provider = provider.liveProvider,
            // Retiene la limpieza, con los tres proveedores, para que los pasos
            // posteriores al fin no compitan con ella.
            complete = { _, _ ->
                release.await(10, TimeUnit.SECONDS)
                null
            },
        )
        private val rig = harness.Rig(
            config = harness.baseConfig().copy(
                idleMs = row.idleMs ?: harness.baseConfig().idleMs,
                liveDurationMs = null,
                liveProvider = provider.liveProvider,
                sessionOrigin = if (row.prior == Prior.WAKE_WORD) SessionOrigin.WAKE_WORD else SessionOrigin.SCREEN,
            ),
            signaling = signaling,
        )
        /** La etiqueta con la que cada proveedor abriría su canal del servidor. */
        private val serverLabel = if (provider == Provider.OPENAI || provider == Provider.STUB) "oai-events" else "events"
        private var server = serverChannelNamed(serverLabel)

        private fun serverChannelNamed(label: String) =
            LiveWebRtcSessionJvmTest.FakeChannel(label, DataChannel.State.OPEN).also { channel ->
                channel.onSend = { note("servidor envía $it") }
            }

        fun play(): List<String> {
            val systemClock = mockClock()
            // Los mensajes se entregan en este hilo y sus líneas de log también.
            val log = mockLog()
            try {
                prepare()
                effects.clear()
                row.steps.forEach(::apply)
                val ended = LiveSessionStateMachine.State.CLOSING in rig.states
                val seen = effects.toList()
                return seen + finish(ended)
            } finally {
                log.close()
                systemClock.close()
            }
        }

        private fun prepare() {
            rig.setup()
            rig.clockStartMs = START_MS
            rig.sessionThreadMocks = { listOf(mockExecutors(), mockReport(), mockStats()) }
            rig.onTransition = { note("estado=${it.to}") }
            rig.onStopDetector = { note("detector detenido") }
            signaling.tool = ::core
            rig.clientChannel.onSend = { note("envía $it") }
            Mockito.doAnswer { note("micrófono=" + onOff(it.getArgument(0))) }
                .`when`(rig.adm).setAudioRecordEnabled(anyBoolean())
            Mockito.doAnswer { note("parlante=" + if (it.getArgument(0)) "mudo" else "abierto") }
                .`when`(rig.adm).setSpeakerMute(anyBoolean())
            // El guard de envíos se crea con la sesión, en este hilo.
            mockExecutors().use { rig.build() }
            rig.launch()
            assertTrue("la sesión no arrancó: ${rig.statuses}", rig.awaitRunning())
            rig.clientChannel.signalState(DataChannel.State.OPEN)
            addRemoteTrack()
            if (row.prior == Prior.CONNECTED) return
            if (provider == Provider.GEMINI) deliver("""{"type":"interaction.connected"}""", rig.clientChannel)
            rig.driveOneLiveFrame()
            assertTrue("sin audio en vivo: ${rig.states}", LiveSessionStateMachine.State.LIVE in rig.states)
        }

        private fun apply(step: Step) {
            when (step) {
                is Step.Message -> deliver(step.json, if (step.fromServer) server else rig.clientChannel)
                is Step.Frame -> rig.driveOneLiveFrame()
                is Step.Wait -> scheduler.advance(step.ms)
                is Step.ChannelClosed ->
                    (if (step.fromServer) server else rig.clientChannel).signalState(DataChannel.State.CLOSED)
                is Step.AppClose -> rig.session!!.close("cierre manual")
                is Step.ServerChannel -> {
                    step.label?.let { server = serverChannelNamed(it) }
                    rig.observerRef.get()!!.onDataChannel(server)
                    if (server.observer == null) note("canal del servidor ignorado")
                }
                is Step.DuringCore -> duringCore = step
            }
        }

        private fun deliver(json: String, channel: LiveWebRtcSessionJvmTest.FakeChannel) {
            lastMessage = json
            channel.deliver(json)
        }

        private fun core(): LiveToolOutcome {
            val (_, callId, name, arguments) = signaling.tools.last().split("|", limit = 4)
            note("core $name $callId $arguments")
            duringCore?.let { during ->
                duringCore = null
                during.json?.let { deliver(it, rig.clientChannel) }
                scheduler.advance(during.waitMs)
            }
            return when (row.core) {
                Core.OK -> LiveToolOutcome(isError = false, result = "listo", httpStatus = 200)
                Core.ERROR -> LiveToolOutcome(isError = true, result = "no", httpStatus = 500)
                Core.THROWS -> throw IllegalStateException("sin red")
            }
        }

        /** Deja terminar la sesión y lee lo que solo se ve en el reporte. */
        private fun finish(ended: Boolean): List<String> {
            if (!ended) rig.session!!.close("fin test")
            release.countDown()
            assertTrue("la sesión no terminó", rig.done.await(10, TimeUnit.SECONDS))
            val result = rig.result.get()!!
            val tail = mutableListOf<String>()
            if (ended) {
                val outcome = if (result.ok) "ok" else "error=" + result.error
                val reconnect = if (report["requires_reconnection"] == true) " pide_reconexión" else ""
                tail += "fin motivo=${report["close_reason"]} $outcome$reconnect"
            }
            val calls = report["function_call_received"] as Int
            if (calls > 0) {
                tail += "reporte llamadas=$calls resultados=${report["function_result_sent"]} " +
                    "no_dirigidas=${report["not_addressed_tool_received"]}"
            }
            return tail
        }

        private fun addRemoteTrack() {
            val track = Mockito.mock(org.webrtc.AudioTrack::class.java)
            var enabled = false
            Mockito.`when`(track.setEnabled(anyBoolean())).thenAnswer {
                val value = it.getArgument<Boolean>(0)
                if (value != enabled) note("audio remoto=" + onOff(value))
                enabled = value
                true
            }
            val receiver = Mockito.mock(RtpReceiver::class.java)
            Mockito.`when`(receiver.track()).thenReturn(track as MediaStreamTrack)
            rig.observerRef.get()!!.onAddTrack(receiver, emptyArray())
        }

        private fun note(effect: String) {
            if (Thread.currentThread() === delivering) effects += effect
        }

        private fun onOff(value: Boolean) = if (value) "on" else "off"

        private fun noteTranscript() {
            val file = File(rig.tempDir, "transcripts").listFiles()?.singleOrNull() ?: return
            val lines = file.readLines()
            for (line in lines.drop(transcriptLines)) {
                val type = JsonMini.stringValue(line, "type").orEmpty()
                if (type == "close") continue
                val raw = JsonMini.stringValue(line, "event")
                note(
                    TRANSCRIPT + type +
                        (JsonMini.stringValue(line, "name")?.let { " $it" } ?: "") +
                        (JsonMini.stringValue(line, "source")?.let { " de $it" } ?: "") +
                        (JsonMini.stringValue(line, "stream_id")?.let { " $it" } ?: "") +
                        (if (JsonMini.boolField(line, "is_error") == true) " error" else "") +
                        (if (raw != null && raw != lastMessage) " (crudo distinto)" else ""),
                )
            }
            transcriptLines = lines.size
        }

        /**
         * En JVM `org.json` es un esqueleto: el reporte se lee del mapa con
         * el que la sesión construye su JSON final.
         */
        private fun mockReport(): MockedConstruction<JSONObject> =
            Mockito.mockConstruction(JSONObject::class.java) { _, context ->
                val values = context.arguments().singleOrNull() as? Map<*, *>
                if (values != null && "close_reason" in values) {
                    values.forEach { (key, value) -> report[key!!] = value!! }
                }
            }

        private fun mockLog(): MockedStatic<android.util.Log> =
            Mockito.mockStatic(android.util.Log::class.java) { call ->
                // Se anota solo la línea del fallo: fija que se registra antes de cerrar.
                (call.arguments.getOrNull(1) as? String)
                    ?.takeIf { it.startsWith("error.code=") }
                    ?.let { note("log $it") }
                Mockito.RETURNS_DEFAULTS.answer(call)
            }

        /**
         * En JVM `JSONObject.NULL` vale null: sin ritmo de anillo (OpenAI y stub)
         * `statsToJson` lanza un NPE que en un dispositivo no existe. Se sustituye
         * solo esa función, para que el resultado de la sesión se lea de verdad y
         * la limpieza llegue a `completeSession`.
         */
        private fun mockStats(): MockedStatic<*> {
            val stats = Mockito.mock(JSONObject::class.java)
            val owner = Class.forName(LiveWebRtcSession::class.java.name.substringBeforeLast('.') + ".SessionStatsKt")
            return Mockito.mockStatic(owner) { call ->
                if (call.method.name == "statsToJson") stats else call.callRealMethod()
            }
        }

        private fun mockClock(): MockedStatic<SystemClock> {
            val mocked = Mockito.mockStatic(SystemClock::class.java)
            mocked.`when`<Any>(verification { SystemClock.elapsedRealtime() }).thenAnswer { clock.get() }
            return mocked
        }

        /** Todo ejecutor creado por la sesión corre en línea; el planificador es manual. */
        private fun mockExecutors(): MockedStatic<Executors> {
            val mocked = Mockito.mockStatic(Executors::class.java, Mockito.CALLS_REAL_METHODS)
            fun inline(factory: ThreadFactory): InlineExecutor {
                val transcript = factory.newThread {}.name == "transcript"
                return InlineExecutor(after = if (transcript) ::noteTranscript else ({}))
            }
            mocked.`when`<Any>(verification { Executors.newSingleThreadExecutor(Mockito.any<ThreadFactory>()) })
                .thenAnswer { inline(it.getArgument(0)) }
            mocked.`when`<Any>(verification { Executors.newFixedThreadPool(anyInt(), Mockito.any<ThreadFactory>()) })
                .thenAnswer { inline(it.getArgument(1)) }
            mocked.`when`<Any>(
                verification { Executors.newSingleThreadScheduledExecutor(Mockito.any<ThreadFactory>()) },
            ).thenAnswer { scheduler.executor }
            return mocked
        }

        override fun close() {
            release.countDown()
            rig.close()
        }
    }

    private class InlineExecutor(private val after: () -> Unit) : AbstractExecutorService() {
        @Volatile private var down = false
        override fun execute(command: Runnable) {
            if (down) throw RejectedExecutionException()
            command.run()
            after()
        }
        override fun shutdown() {
            down = true
        }
        override fun shutdownNow(): MutableList<Runnable> {
            down = true
            return mutableListOf()
        }
        override fun isShutdown() = down
        override fun isTerminated() = down
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
    }

    private class ManualScheduler(private val clock: AtomicLong) {
        private class Job(var dueMs: Long, val periodMs: Long?, val task: Any)

        private val jobs = mutableListOf<Job>()

        val executor: ScheduledExecutorService = Mockito.mock(ScheduledExecutorService::class.java) { invocation ->
            when (invocation.method.name) {
                "schedule" -> add(invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2), null)
                "scheduleAtFixedRate", "scheduleWithFixedDelay" -> add(
                    invocation.getArgument(0),
                    invocation.getArgument(1),
                    invocation.getArgument(3),
                    invocation.getArgument<Long>(2),
                )
                else -> Mockito.RETURNS_DEFAULTS.answer(invocation)
            }
        }

        private fun add(task: Any, delay: Long, unit: TimeUnit, period: Long?): ScheduledFuture<*> {
            synchronized(jobs) {
                jobs += Job(clock.get() + unit.toMillis(delay), period?.let(unit::toMillis), task)
            }
            return Mockito.mock(ScheduledFuture::class.java)
        }

        /** Avanza el reloj corriendo, en orden, lo que venza. */
        fun advance(ms: Long) {
            val end = clock.get() + ms
            while (true) {
                val job = synchronized(jobs) { jobs.filter { it.dueMs <= end }.minByOrNull { it.dueMs } } ?: break
                clock.set(maxOf(clock.get(), job.dueMs))
                synchronized(jobs) {
                    if (job.periodMs == null) jobs.remove(job) else job.dueMs += job.periodMs
                }
                when (val task = job.task) {
                    is Runnable -> task.run()
                    is Callable<*> -> task.call()
                }
            }
            clock.set(end)
        }
    }

    private fun verification(block: () -> Unit) = object : MockedStatic.Verification {
        override fun apply() = block()
    }

    private companion object {
        const val START_MS = 10_000L
        const val ERROR = "No pude usar la herramienta."
        const val TRANSCRIPT = "transcripción "
    }
}
