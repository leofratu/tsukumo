package app.tsukumo.live

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Las decisiones de los clips y la poda ya están en funciones que se prueban
 * aparte. Falta cubrir el cableado: si el servicio deja de llamarlas, nada
 * falla hoy. El servicio es Android y no se puede instanciar en la JVM, así
 * que se verifica sobre el fuente que sigue usando esas piezas.
 */
class ServiceWiringTest {
    private val serviceSource: String by lazy {
        val candidates = listOf(
            File("src/main/java/app/tsukumo/live/WakeWordService.kt"),
            File("app/src/main/java/app/tsukumo/live/WakeWordService.kt"),
            File("android/app/src/main/java/app/tsukumo/live/WakeWordService.kt"),
        )
        candidates.firstOrNull { it.isFile }?.readText()
            ?: error("WakeWordService.kt not found from ${File(".").absolutePath}")
    }

    private val recordingsSource: String by lazy {
        val candidates = listOf(
            File("src/main/java/app/tsukumo/live/DebugRecordings.kt"),
            File("app/src/main/java/app/tsukumo/live/DebugRecordings.kt"),
            File("android/app/src/main/java/app/tsukumo/live/DebugRecordings.kt"),
        )
        candidates.firstOrNull { it.isFile }?.readText()
            ?: error("DebugRecordings.kt not found from ${File(".").absolutePath}")
    }

    @Test
    fun `the service refuses near-miss clips during any conversation`() {
        assertTrue(
            "el servicio dejó de usar conversationBlocks",
            recordingsSource.contains("NearMissClip.conversationBlocks("),
        )
        assertTrue(
            "el servicio dejó de pasar las casi detecciones a las grabaciones",
            serviceSource.contains("recordings.nearMiss("),
        )
    }

    @Test
    fun `the service resets the near-miss episode when a conversation opens`() {
        assertTrue(
            "el servicio dejó de avisar la apertura de sesión al tracker",
            serviceSource.contains(".onSessionOpened()"),
        )
    }

    @Test
    fun `the service starts the daily prune`() {
        assertTrue(
            "el servicio dejó de arrancar la poda diaria",
            recordingsSource.contains("dailyPrune.start()"),
        )
        assertTrue(
            "el servicio dejó de arrancar la poda de las grabaciones",
            serviceSource.contains("recordings.startPruning()"),
        )
    }

    @Test
    fun `CoreLink keeps the snapshot in the enrollment cache`() {
        val source = listOf(
            File("src/main/java/app/tsukumo/live/core/EnrollmentReader.kt"),
            File("app/src/main/java/app/tsukumo/live/core/EnrollmentReader.kt"),
            File("android/app/src/main/java/app/tsukumo/live/core/EnrollmentReader.kt"),
        ).firstOrNull { it.isFile }?.readText()
            ?: error("EnrollmentReader.kt not found from ${File(".").absolutePath}")
        assertTrue(
            "CoreLink dejó de usar la caché de registro",
            source.contains("EnrollmentCache"),
        )
    }
}
