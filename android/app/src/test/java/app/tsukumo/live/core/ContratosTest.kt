package app.tsukumo.live.core

import app.tsukumo.live.reminders.CoreRemindersClient
import app.tsukumo.live.reminders.ReminderActionOutcome
import app.tsukumo.live.reminders.RemindersFetch
import app.tsukumo.live.webrtc.CoreSignalingClient
import app.tsukumo.live.webrtc.CoreSignalingException
import app.tsukumo.live.webrtc.OfferMetadata
import app.tsukumo.live.webrtc.RenewOutcome
import app.tsukumo.live.webrtc.idioma.IDIOMA_VOZ_ES
import app.tsukumo.live.webrtc.quotaMessage
import app.tsukumo.live.webrtc.classifyCloseReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import java.net.URLEncoder
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/**
 * Los clientes reales de la app, contra un servidor que contesta los ejemplos de
 * `contratos/app/`. Core produce esos mismos ejemplos en `test_contratos.py`.
 */
class ContratosTest {
    private val token = "ab".repeat(32)

    @Test
    fun `health`() = contrato("health") { caso ->
        when (caso.nombre) {
            "sano", "registrado" -> CoreHttpClient().checkHealth(caso.base, caso.pin)
            else -> caso.desconocido()
        }
        caso.comprobarPeticion(autorizada = false)
    }

    @Test
    fun `events`() = contrato("eventos") { caso ->
        fun leer(): List<SseItem> {
            val fuente = CoreHttpClient().openEvents(caso.base, caso.pin, token)
            try {
                val parser = SseParser()
                return generateSequence { fuente.readLine() }.mapNotNull { parser.push(it) }.toList()
            } finally {
                fuente.close()
            }
        }
        fun evento() = (leer().single() as SseItem.Event).event
        fun senal() = sseSessionSignal(evento(), "sesion-de-ejemplo")
        fun motivo() = classifyCloseReason(sseCloseSource(evento()))
        when (caso.nombre) {
            "latido" -> assertEquals(listOf(SseItem.Heartbeat), leer())
            "voz" -> {
                val evento = (leer().single() as SseItem.Event).event
                assertEquals("voice", evento.name)
                assertEquals(CoreVoice("gemini", "gemini"), CoreVoice.from(evento.data))
                // Para la sesión en curso, y para una app anterior, no es ninguna señal.
                assertEquals(
                    SseSessionSignal(false, false, null, false),
                    sseSessionSignal(evento, "sesion-de-ejemplo"),
                )
            }
            "cierre", "vencido", "detenido" -> assertEquals(SseSessionSignal(true, false, null, false), senal())
            "revocado" -> assertEquals(SseSessionSignal(true, false, null, true), senal())
            "sin_registro" -> assertThrows(CoreUnauthorized::class.java) { leer() }
            else -> caso.desconocido()
        }
        val esperado = mapOf(
            "cierre" to "other", "revocado" to "revoked", "vencido" to "expired", "detenido" to "core_stopped",
        )[caso.nombre]
        if (esperado != null) assertEquals(esperado, motivo())
        caso.comprobarPeticion()
    }

    @Test
    fun `open session`() = contrato("sesion") { caso ->
        val peticion = caso.peticion!!
        val rechazados = mutableListOf<String>()
        val cliente = CoreSignalingClient(
            base = caso.base,
            pin = caso.pin,
            token = token,
            clientVersion = peticion["client_version"] as String,
            liveProvider = peticion["provider"] as String,
            onUnauthorized = { rechazados += it },
            quotaText = { quotaMessage() },
            idioma = IDIOMA_VOZ_ES,
        )
        fun abrir() = cliente.exchangeOffer(
            peticion["offer_sdp"] as String,
            OfferMetadata(mode = peticion["mode"] as String),
        )
        fun rechazo(): CoreSignalingException {
            val error = assertThrows(CoreSignalingException::class.java) { abrir() }
            assertEquals(caso.estado, error.httpStatus)
            return error
        }
        when (caso.nombre) {
            "abre" -> {
                val abierta = abrir()
                val respuesta = caso.respuesta!!
                assertEquals(respuesta["session_id"], abierta.sessionId)
                assertEquals(respuesta["answer_sdp"], abierta.answerSdp)
                assertEquals(respuesta["max_seconds"], abierta.maxSeconds?.toLong())
                // La app aborta la sesión si no vuelve el proveedor que pidió.
                assertEquals(peticion["provider"], abierta.provider)
                assertEquals(respuesta["renewable"], abierta.renewable)
            }
            "sin_registro" -> {
                rechazo()
                assertEquals(listOf(token), rechazados)
            }
            "sin_cuota_del_proveedor" -> assertEquals(quotaMessage(), rechazo().message)
            "otro_proveedor", "ocupado", "demasiadas_aperturas", "sin_presupuesto", "proveedor_caido" ->
                assertNotEquals(quotaMessage(), rechazo().message)
            else -> caso.desconocido()
        }
        caso.comprobarPeticion()
    }

    @Test
    fun `tool`() = contrato("sesion_herramienta") { caso ->
        val peticion = caso.peticion!!
        val resultado = senalizacion(caso).submitTool(
            caso.parametros.getValue("sesion"),
            peticion["call_id"] as String,
            peticion["name"] as String,
            Json.escribir(peticion["arguments"]),
            peticion["hubo_voz"] as Boolean?,
        )
        assertEquals(caso.estado, resultado.httpStatus)
        when (caso.nombre) {
            "responde", "confirma_con_voz", "repregunta_sin_voz", "confirma_app_anterior" -> {
                assertEquals(caso.respuesta!!["result"], resultado.result)
                assertEquals(caso.respuesta["is_error"], resultado.isError)
            }
            "sin_registro", "sesion_desconocida", "sesion_vencida", "sesion_vencida_retirada" -> assertTrue(resultado.isError)
            else -> caso.desconocido()
        }
        caso.comprobarPeticion()
    }

    @Test
    fun `renew`() = contrato("sesion_renovar") { caso ->
        val resultado = senalizacion(caso).renewSession(caso.parametros.getValue("sesion"))
        val esperado = when (caso.nombre) {
            "extiende" -> RenewOutcome.Extended((caso.respuesta!!["max_seconds"] as Long).toInt())
            "sin_registro", "sesion_desconocida", "sesion_vencida", "sesion_vencida_retirada" -> RenewOutcome.NotFound
            "sin_presupuesto" -> RenewOutcome.Budget
            else -> caso.desconocido()
        }
        assertEquals(esperado, resultado)
        caso.comprobarPeticion()
    }

    @Test
    fun `close session`() = contrato("sesion_cerrar") { caso ->
        fun cerrar() = senalizacion(caso).closeLiveSession(caso.parametros.getValue("sesion"))
        when (caso.nombre) {
            "cierra" -> cerrar()
            "sin_registro" -> assertEquals(
                caso.estado,
                assertThrows(CoreSignalingException::class.java) { cerrar() }.httpStatus,
            )
            else -> caso.desconocido()
        }
        caso.comprobarPeticion()
    }

    @Test
    fun `reminder list`() = contrato("recordatorios_lista") { caso ->
        val resultado = CoreRemindersClient().fetch(registro(caso))
        when (caso.nombre) {
            "con_datos" -> {
                val lista = (resultado as RemindersFetch.Ok).snapshot
                val respuesta = caso.respuesta!!
                assertEquals(respuesta["servidor"], lista.servidor)
                val uno = objeto((respuesta["recordatorios"] as List<*>).single())
                val leido = lista.recordatorios.single()
                assertEquals(uno["ocurrencia"], leido.ocurrencia)
                assertEquals(uno["tipo"], leido.tipo.name.lowercase())
                assertEquals(uno["texto"], leido.texto)
                assertEquals(uno["vencimiento"], leido.vencimiento)
                assertEquals(uno["estado"], leido.estado.name.lowercase())
                assertEquals(uno["pospuesto"], leido.pospuesto)
                val cerrado = objeto((respuesta["cerrados"] as List<*>).single())
                val cierre = lista.cerrados.single()
                assertEquals(cerrado["ocurrencia"], cierre.ocurrencia)
                assertEquals(cerrado["vencimiento"], cierre.vencimiento)
                assertEquals(cerrado["revision"], cierre.revision)
                assertEquals(cerrado["motivo"], cierre.motivo.name.lowercase())
            }
            "sin_registro" -> assertEquals(RemindersFetch.Unauthorized, resultado)
            "credencial_de_otro_rol", "apagado", "archivo_ilegible" ->
                assertEquals(RemindersFetch.Unavailable, resultado)
            else -> caso.desconocido()
        }
        caso.comprobarPeticion()
    }

    @Test
    fun `reminder seen`() = contrato("recordatorio_visto") { caso ->
        val resultado = CoreRemindersClient().visto(registro(caso), caso.parametros.getValue("ocurrencia"))
        val esperado = when (caso.nombre) {
            "marcado" -> ReminderActionOutcome.Done(null)
            else -> accionRechazada(caso)
        }
        assertEquals(esperado, resultado)
        caso.comprobarPeticion()
    }

    @Test
    fun `reminder snooze`() = contrato("recordatorio_posponer") { caso ->
        val peticion = caso.peticion!!
        val resultado = CoreRemindersClient().posponer(
            registro(caso),
            caso.parametros.getValue("ocurrencia"),
            (peticion["minutos"] as Long).toInt(),
            peticion["vencimiento"] as Long?,
            peticion["hasta"] as Long?,
        )
        val esperado = when (caso.nombre) {
            "por_minutos", "con_orden" -> ReminderActionOutcome.Done(caso.respuesta!!["vencimiento"] as Long)
            "desactualizado" -> ReminderActionOutcome.Outdated(caso.respuesta!!["vencimiento"] as Long)
            "cancelado" -> ReminderActionOutcome.Gone
            else -> accionRechazada(caso)
        }
        assertEquals(esperado, resultado)
        caso.comprobarPeticion()
    }

    @Test
    fun `every app contract file has its test`() {
        assertEquals(
            listOf(
                "eventos", "health", "recordatorio_posponer", "recordatorio_visto", "recordatorios_lista",
                "sesion", "sesion_cerrar", "sesion_herramienta", "sesion_renovar",
            ),
            carpeta.list()!!.map { it.removeSuffix(".json") }.sorted(),
        )
    }

    private fun accionRechazada(caso: Caso): ReminderActionOutcome = when (caso.nombre) {
        "sin_registro" -> ReminderActionOutcome.Unauthorized
        "no_existe" -> ReminderActionOutcome.Gone
        "credencial_de_otro_rol", "apagado", "archivo_ilegible" -> ReminderActionOutcome.Retry
        else -> caso.desconocido()
    }

    private fun senalizacion(caso: Caso) = CoreSignalingClient(caso.base, caso.pin, token, "0.0.0", idioma = IDIOMA_VOZ_ES, quotaText = { "provider_quota" })

    private fun registro(caso: Caso) = StoredEnrollment(caso.base, caso.pin, token, false)

    private val carpeta: File
        get() = File(System.getProperty("contratos.dir"), "app")

    private inner class Caso(
        contrato: Map<String, Any?>,
        private val caso: Map<String, Any?>,
        private val servidor: Servidor,
    ) {
        private val metodo = contrato["metodo"] as String
        private val ruta = contrato["ruta"] as String
        val nombre = caso["nombre"] as String
        val estado = (caso["estado"] as Long).toInt()
        val parametros: Map<String, String> =
            objeto(caso["parametros"] ?: contrato["parametros"] ?: emptyMap<String, Any?>())
                .mapValues { it.value as String }
        val peticion: Map<String, Any?>? = (caso["peticion"] ?: contrato["peticion"])?.let { objeto(it) }
        val respuesta: Map<String, Any?>? = caso["respuesta"]?.let { objeto(it) }
        val base: URL get() = servidor.base
        val pin: String get() = material.pin

        fun desconocido(): Nothing {
            fail("el caso $nombre no tiene resultado esperado")
            error(nombre)
        }

        fun cuerpoDeRespuesta(): String =
            respuesta?.let { Json.escribir(it) } ?: (caso["sse"] ?: caso["texto"] ?: "") as String

        fun comprobarPeticion(autorizada: Boolean = true) {
            val llegada = servidor.recibida()
            var esperada = ruta
            for ((clave, valor) in parametros) {
                esperada = esperada.replace("{$clave}", URLEncoder.encode(valor, "UTF-8"))
            }
            assertEquals(metodo, llegada.metodo)
            assertEquals(esperada, llegada.ruta)
            assertEquals(if (autorizada) "Bearer $token" else null, llegada.cabeceras["authorization"])
            if (peticion == null) {
                assertEquals("", llegada.cuerpo)
            } else {
                assertEquals(peticion, Json.leer(llegada.cuerpo))
            }
        }
    }

    private fun contrato(nombre: String, probar: (Caso) -> Unit) {
        val contrato = objeto(Json.leer(File(carpeta, "$nombre.json").readText()))
        for (ejemplo in contrato["casos"] as List<*>) {
            Servidor().use { servidor ->
                val caso = Caso(contrato, objeto(ejemplo), servidor)
                servidor.contestar(caso.estado, caso.cuerpoDeRespuesta())
                try {
                    probar(caso)
                } catch (error: Throwable) {
                    throw AssertionError("$nombre:${caso.nombre}: ${error.message}", error)
                }
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun objeto(valor: Any?): Map<String, Any?> = valor as Map<String, Any?>

    private class Llegada(
        val metodo: String,
        val ruta: String,
        val cabeceras: Map<String, String>,
        val cuerpo: String,
    )

    /** HTTPS en loopback: contesta una sola respuesta y guarda lo que le llegó. */
    private class Servidor : AutoCloseable {
        private val socket = material.ssl.serverSocketFactory.createServerSocket() as SSLServerSocket
        private val llegadas = LinkedBlockingQueue<Llegada>()

        init {
            socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
        }

        val base = URL("https://127.0.0.1:${socket.localPort}")

        fun contestar(estado: Int, cuerpo: String) {
            val hilo = Thread {
                runCatching {
                    while (true) (socket.accept() as SSLSocket).use { atender(it, estado, cuerpo) }
                }
            }
            hilo.isDaemon = true
            hilo.start()
        }

        fun recibida(): Llegada = llegadas.poll(5, TimeUnit.SECONDS) ?: error("no llegó ninguna petición")

        private fun atender(cliente: SSLSocket, estado: Int, cuerpo: String) {
            val entrada = cliente.inputStream
            val lineas = generateSequence { linea(entrada) }.takeWhile { it.isNotEmpty() }.toList()
            if (lineas.isEmpty()) return
            val cabeceras = lineas.drop(1).associate {
                it.substringBefore(':').lowercase() to it.substringAfter(':').trim()
            }
            val largo = cabeceras["content-length"]?.toInt() ?: 0
            val enviado = ByteArray(largo)
            var leidos = 0
            while (leidos < largo) {
                val n = entrada.read(enviado, leidos, largo - leidos)
                if (n < 0) break
                leidos += n
            }
            val (metodo, ruta) = lineas.first().split(' ')
            llegadas.put(Llegada(metodo, ruta, cabeceras, enviado.toString(Charsets.UTF_8)))
            val carga = cuerpo.toByteArray(Charsets.UTF_8)
            val cabecera = "HTTP/1.1 $estado Ejemplo\r\nContent-Length: ${carga.size}\r\n" +
                "Connection: close\r\n\r\n"
            cliente.outputStream.write(cabecera.toByteArray(Charsets.ISO_8859_1))
            cliente.outputStream.write(carga)
            cliente.outputStream.flush()
        }

        private fun linea(entrada: InputStream): String? {
            val salida = ByteArrayOutputStream()
            while (true) {
                val byte = entrada.read()
                if (byte < 0) return null
                if (byte == '\n'.code) return salida.toString("ISO-8859-1").removeSuffix("\r")
                salida.write(byte)
            }
        }

        override fun close() {
            socket.close()
        }
    }

    /** JSON completo para las pruebas: en la JVM `org.json` es un stub. */
    private object Json {
        fun leer(texto: String): Any? {
            val lector = Lector(texto)
            val valor = lector.valor()
            lector.blancos()
            check(lector.i == texto.length) { "sobra texto en ${lector.i}" }
            return valor
        }

        fun escribir(valor: Any?): String = when (valor) {
            is Map<*, *> -> valor.entries.joinToString(",", "{", "}") {
                "${JsonMini.string(it.key as String)}:${escribir(it.value)}"
            }
            is List<*> -> valor.joinToString(",", "[", "]") { escribir(it) }
            is String -> JsonMini.string(valor)
            else -> valor.toString()
        }

        private class Lector(private val s: String) {
            var i = 0

            fun blancos() {
                while (i < s.length && s[i].isWhitespace()) i++
            }

            private fun viene(c: Char): Boolean {
                blancos()
                if (s[i] != c) return false
                i++
                return true
            }

            private fun exigir(c: Char) = check(viene(c)) { "falta $c en $i" }

            fun valor(): Any? {
                blancos()
                return when (s[i]) {
                    '{' -> objeto()
                    '[' -> lista()
                    '"' -> cadena()
                    else -> literal()
                }
            }

            private fun objeto(): Map<String, Any?> {
                val salida = LinkedHashMap<String, Any?>()
                exigir('{')
                if (viene('}')) return salida
                do {
                    blancos()
                    val clave = cadena()
                    exigir(':')
                    salida[clave] = valor()
                } while (viene(','))
                exigir('}')
                return salida
            }

            private fun lista(): List<Any?> {
                val salida = mutableListOf<Any?>()
                exigir('[')
                if (viene(']')) return salida
                do salida.add(valor()) while (viene(','))
                exigir(']')
                return salida
            }

            private fun cadena(): String {
                val salida = StringBuilder()
                check(s[i] == '"') { "falta una cadena en $i" }
                i++
                while (s[i] != '"') {
                    if (s[i] != '\\') {
                        salida.append(s[i++])
                        continue
                    }
                    val escape = s[i + 1]
                    i += 2
                    when (escape) {
                        'n' -> salida.append('\n')
                        'r' -> salida.append('\r')
                        't' -> salida.append('\t')
                        'b' -> salida.append('\b')
                        'f' -> salida.append('\u000c')
                        'u' -> {
                            salida.append(s.substring(i, i + 4).toInt(16).toChar())
                            i += 4
                        }
                        else -> salida.append(escape)
                    }
                }
                i++
                return salida.toString()
            }

            private fun literal(): Any? {
                val inicio = i
                while (i < s.length && s[i] !in ",}] \n\r\t") i++
                return when (val texto = s.substring(inicio, i)) {
                    "true" -> true
                    "false" -> false
                    "null" -> null
                    else -> texto.toLongOrNull() ?: texto.toDouble()
                }
            }
        }
    }

    private class Material(val pin: String, val ssl: SSLContext)

    private companion object {
        /** Certificado de un solo uso para `127.0.0.1`, hecho con `keytool`. */
        val material: Material by lazy {
            val carpeta = java.nio.file.Files.createTempDirectory("contratos").toFile()
            val almacen = File(carpeta, "core.p12")
            val clave = "changeit"
            val home = System.getProperty("java.home")
            val keytool = listOf(File(home, "bin/keytool"), File(home, "../bin/keytool")).first { it.isFile }
            val proceso = ProcessBuilder(
                keytool.absolutePath, "-genkeypair", "-alias", "core", "-keyalg", "RSA", "-keysize", "2048",
                "-validity", "2", "-storetype", "PKCS12", "-keystore", almacen.absolutePath,
                "-storepass", clave, "-keypass", clave, "-dname", "CN=127.0.0.1",
                "-ext", "SAN=IP:127.0.0.1", "-noprompt",
            ).redirectErrorStream(true).start()
            val salida = proceso.inputStream.readBytes().toString(Charsets.UTF_8)
            check(proceso.waitFor() == 0) { "keytool $salida" }
            val llaves = KeyStore.getInstance("PKCS12")
            almacen.inputStream().use { llaves.load(it, clave.toCharArray()) }
            val certificado = llaves.getCertificate("core") as X509Certificate
            val fabrica = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            fabrica.init(llaves, clave.toCharArray())
            val ssl = SSLContext.getInstance("TLS")
            ssl.init(fabrica.keyManagers, null, SecureRandom())
            carpeta.deleteRecursively()
            Material(CertificatePin.ofPublicKey(certificado.publicKey), ssl)
        }
    }
}
