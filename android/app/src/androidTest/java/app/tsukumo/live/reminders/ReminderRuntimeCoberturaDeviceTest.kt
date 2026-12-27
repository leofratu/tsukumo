package app.tsukumo.live.reminders

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.core.CertificatePin
import app.tsukumo.live.core.CoreLink
import app.tsukumo.live.core.EnrollResult
import app.tsukumo.live.webrtc.LocalHttpStub
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * Camino real de un aviso en la variante aislada .cobertura: ReminderRuntime,
 * consulta, alarma del sistema, receptor, servicio en primer plano y botones
 * contra un Core local HTTPS. No usa reemplazos ni interruptores de prueba.
 * Fuera de .cobertura sale omitida antes de tocar nada.
 */
class ReminderRuntimeCoberturaDeviceTest {
    private class StubState(initialOcc: String) {
        @Volatile var occ: String = initialOcc
        @Volatile var due: Long = 0L
        @Volatile var active: Boolean = true
        @Volatile var pospuesto: Boolean = false
        @Volatile var text: String = "prueba cobertura"
        @Volatile var pospuestoDue: Long = 0L
    }

    private fun waitUntil(timeoutMs: Long, what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(50)
        }
        assertTrue("tiempo agotado esperando $what", condition())
    }

    private fun sslAndPin(): Pair<SSLContext, String> {
        val password = "changeit".toCharArray()
        val keyStore = KeyStore.getInstance("PKCS12")
        keyStore.load(ByteArrayInputStream(Base64.getMimeDecoder().decode(STUB_P12)), password)
        val cert = keyStore.getCertificate("cobertura") as X509Certificate
        val factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        factory.init(keyStore, password)
        val ssl = SSLContext.getInstance("TLS")
        ssl.init(factory.keyManagers, null, SecureRandom())
        return ssl to CertificatePin.ofPublicKey(cert.publicKey)
    }

    @Test(timeout = 90_000L)
    fun `the real reminder runtime reaches the server through the real service and buttons`() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(
            "solo en la variante aislada .cobertura",
            ctx.packageName.endsWith(".cobertura"),
        )
        val manager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val reminderFile = File(Settings.deviceProtectedFilesDir(ctx), FileReminderStore.FILE_NAME)
        reminderFile.delete()
        CoreLink.unenroll(ctx)
        val (ssl, pin) = sslAndPin()
        val token = "ab".repeat(32)
        val stub = LocalHttpStub(ssl)
        val posts = java.util.concurrent.CopyOnWriteArrayList<LocalHttpStub.Request>()
        val firstOcc = "cobertura-${System.nanoTime()}"
        val secondOcc = "cobertura-${System.nanoTime()}"
        val state = StubState(firstOcc)
        val nowSec = { System.currentTimeMillis() / 1000L }
        stub.handler = { request ->
            when {
                request.method == "GET" && request.path == "/v1/health" ->
                    LocalHttpStub.Response(200, "{}")
                request.method == "GET" && request.path == "/v1/live/events" ->
                    LocalHttpStub.Response(200, "")
                request.method == "GET" && request.path == "/v1/recordatorios" -> {
                    val now = nowSec()
                    if (!state.active) {
                        LocalHttpStub.Response(200, """{"servidor":$now,"recordatorios":[]}""")
                    } else {
                        val estado = if (now >= state.due) "sonando" else "pendiente"
                        LocalHttpStub.Response(
                            200,
                            """{"servidor":$now,"recordatorios":[{"ocurrencia":"${state.occ}","tipo":"alarma","texto":"${state.text}","vencimiento":${state.due},"estado":"$estado","pospuesto":${state.pospuesto}}]}""",
                        )
                    }
                }
                request.method == "POST" && request.path.endsWith("/posponer") -> {
                    posts += request
                    val minutes = JSONObject(request.body).getInt("minutos")
                    assertEquals(10, minutes)
                    state.pospuestoDue = nowSec() + 3
                    state.due = state.pospuestoDue
                    state.pospuesto = true
                    LocalHttpStub.Response(
                        200,
                        """{"ocurrencia":"${state.occ}","estado":"pendiente","vencimiento":${state.due}}""",
                    )
                }
                request.method == "POST" && request.path.endsWith("/visto") -> {
                    posts += request
                    state.active = false
                    LocalHttpStub.Response(200, """{"ocurrencia":"${state.occ}","estado":"visto"}""")
                }
                else -> LocalHttpStub.Response(404, "{}")
            }
        }
        val runtime = ReminderRuntime.get(ctx)
        try {
            val enrolled = CoreLink.enroll(ctx, stub.url, pin, token)
            assertTrue("registro rechazado: $enrolled", enrolled is EnrollResult.Saved)
            state.due = nowSec() + 4
            runtime.start()

            val firstKey = ReminderKey(firstOcc, state.due)
            val firstId = ReminderNotifications.notificationId(firstKey)
            waitUntil(25_000, "el primer aviso real") {
                manager.activeNotifications.any { it.id == firstId }
            }
            val first = manager.activeNotifications.first { it.id == firstId }.notification
            assertEquals(2, first.actions.size)
            first.actions[1].actionIntent.send()
            waitUntil(10_000, "el POST de posponer") {
                posts.any { it.path.endsWith("/posponer") }
            }

            val secondKey = ReminderKey(firstOcc, state.pospuestoDue)
            val secondId = ReminderNotifications.notificationId(secondKey)
            waitUntil(25_000, "el aviso pospuesto real") {
                manager.activeNotifications.any { it.id == secondId }
            }
            val second = manager.activeNotifications.first { it.id == secondId }.notification
            second.actions[0].actionIntent.send()
            waitUntil(10_000, "el POST de Listo") {
                posts.any { it.path.endsWith("/visto") && it.path.contains(firstOcc) }
            }
            waitUntil(10_000, "que Listo calle y retire el aviso") {
                runtime.visibleAlerts().isEmpty() &&
                    manager.activeNotifications.none { it.id == secondId }
            }

            // Lo mismo que llama WakeWordService al oír «Oye Jarvis».
            state.occ = secondOcc
            state.due = nowSec() + 3
            state.pospuesto = false
            state.text = "prueba cobertura oye jarvis"
            state.active = true
            // Al volver a arrancar consulta a Core de inmediato, sin esperar los 30 s.
            runtime.stop()
            runtime.start()
            val wakeKey = ReminderKey(secondOcc, state.due)
            val wakeId = ReminderNotifications.notificationId(wakeKey)
            waitUntil(25_000, "el aviso de Oye Jarvis") {
                manager.activeNotifications.any { it.id == wakeId }
            }
            ReminderRuntime.get(ctx).onWakeWordDetected()
            waitUntil(10_000, "el POST de visto de Oye Jarvis") {
                posts.any { it.path.endsWith("/visto") && it.path.contains(secondOcc) }
            }
            waitUntil(10_000, "que Oye Jarvis calle el aviso") {
                runtime.visibleAlerts().isEmpty() &&
                    manager.activeNotifications.none { it.id == wakeId }
            }
        } finally {
            runCatching {
                runtime.visibleAlerts().lastOrNull()?.let { alert ->
                    runtime.userAction(alert.key, ReminderActionType.VISTO)
                    val deadline = System.currentTimeMillis() + 2_000
                    while (runtime.visibleAlerts().isNotEmpty() && System.currentTimeMillis() < deadline) {
                        Thread.sleep(20)
                    }
                }
            }
            runCatching { runtime.stop() }
            runCatching { ctx.stopService(Intent(ctx, ReminderAlertService::class.java)) }
            runCatching { CoreLink.unenroll(ctx) }
            runCatching { reminderFile.delete() }
            runCatching {
                manager.activeNotifications.forEach { manager.cancel(it.id) }
            }
            runCatching { manager.cancel(ReminderAlertService.DISCREET_NOTIFICATION_ID) }
            runCatching { stub.close() }
        }
    }

    private companion object {
        val STUB_P12 = """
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
        """.trimIndent()
    }
}
