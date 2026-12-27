package app.tsukumo.live

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.SystemClock
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.anillo.PcmRingBuffer
import app.tsukumo.live.wakeword.awaitUntil
import app.tsukumo.live.wakeword.harnessClockSeed
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.isNull
import org.mockito.Mockito
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** El interruptor de grabación contra el disco real, ruta por ruta. */
class DebugRecordingsSwitchTest {
    private val filesDir: File = Files.createTempDirectory("recordings").toFile()
    private val stored = mutableMapOf(Settings.KEY_DEVICE_PROTECTED_MIGRATED to true)
    private val receivers = mutableListOf<BroadcastReceiver>()
    private var session: WakeWordService.Session? = session()
    private var onFileThread: () -> Unit = {}

    private val context: Context = Mockito.mock(Context::class.java).also { context ->
        val prefs = Mockito.mock(SharedPreferences::class.java)
        Mockito.`when`(prefs.getBoolean(anyString(), anyBoolean())).thenAnswer {
            stored[it.getArgument<String>(0)] ?: it.getArgument<Boolean>(1)
        }
        Mockito.`when`(prefs.contains(anyString())).thenAnswer { it.getArgument<String>(0) in stored }
        Mockito.`when`(context.isDeviceProtectedStorage).thenReturn(true)
        Mockito.`when`(context.getSharedPreferences(anyString(), anyInt())).thenReturn(prefs)
        Mockito.`when`(context.filesDir).thenReturn(filesDir)
        Mockito.`when`(context.registerReceiver(any(), any(), anyString(), isNull())).thenAnswer {
            receivers += it.getArgument<BroadcastReceiver>(0)
            null
        }
    }

    private val recordings = DebugRecordings(
        service = context,
        mainHandler = Mockito.mock(Handler::class.java),
        currentSession = {
            if (Thread.currentThread().name == "audio-files") onFileThread()
            session
        },
        deliveryActive = { false },
    ).also { it.register() }

    @After
    fun tearDown() {
        drain()
        filesDir.deleteRecursively()
        // La marca es del proceso: otras pruebas graban audio sin tiempo real.
        DebugRecordings.deletedAtNanos = null
    }

    @Test
    fun `detection writes nothing while the switch was never turned on`() {
        detect()
        drain()

        assertNothingOnDisk()
    }

    @Test
    fun `a clip still collecting when the switch goes off is not written`() {
        record(true)
        recordings.startClip(session!!, 0.99f)
        record(false)
        session!!.clip?.let { recordings.submitClip(it) }
        drain()

        assertNothingOnDisk()
    }

    @Test
    fun `a near miss writes nothing with the switch off`() {
        nearMiss()
        drain()

        assertNothingOnDisk()
    }

    @Test
    fun `the session dump and the ambient capture write nothing with the switch off`() {
        broadcast(WakeWordService.ACTION_DUMP_AUDIO)
        broadcast(WakeWordService.ACTION_START_CAPTURE)
        drain()

        assertNull(session!!.ambient)
        assertNothingOnDisk()
    }

    @Test
    fun `switching off stops an ambient capture that is running`() {
        record(true)
        broadcast(WakeWordService.ACTION_START_CAPTURE)
        record(false)
        recordings.onSwitchChanged()
        drain()

        assertNull(session!!.ambient)
    }

    @Test
    fun `deleting removes every clip and leaves other files alone`() {
        val clips = listOf(
            "detections/det-1-0.990.wav",
            "near-misses/near-1-0.700.wav",
            "ambient/amb-1-0.wav",
            "ambient/amb-2-0.wav.tmp",
            "dump-1.wav",
        ).map { File(filesDir, it) }
        val other = File(filesDir, "enrollment.json")
        (clips + other).forEach {
            it.parentFile!!.mkdirs()
            it.writeText("x")
        }

        assertEquals(clips.size, DebugRecordings.deleteClips(filesDir))

        assertEquals(listOf(other), filesDir.walk().filter { it.isFile }.toList())
    }

    @Test
    fun `deleting while recording also removes an orphan temp`() {
        val open = File(filesDir, "ambient/amb-2-0.wav.tmp")
        open.parentFile!!.mkdirs()
        open.writeText("x")

        assertEquals(1, DebugRecordings.deleteClips(filesDir))

        assertFalse(open.exists())
    }

    @Test
    fun `a near miss already queued when the switch goes off is not written`() {
        if (!BuildConfig.DEBUG) return
        record(true)
        val busy = CountDownLatch(1)
        val release = CountDownLatch(1)
        // El volcado ocupa el hilo de archivos hasta que el interruptor esté apagado.
        onFileThread = {
            busy.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        broadcast(WakeWordService.ACTION_DUMP_AUDIO)
        assertTrue(busy.await(5, TimeUnit.SECONDS))
        nearMiss()
        record(false)
        release.countDown()
        drain()

        assertFalse(File(filesDir, "near-misses").exists())
    }

    @Test
    fun `a clip collecting when the recordings are deleted is not written`() {
        record(true)
        recordings.startClip(session!!, 0.99f)

        DebugRecordings.deleteClips(filesDir)
        session!!.clip?.let { recordings.submitClip(it) }
        drain()

        assertEquals(emptyList<File>(), filesDir.walk().filter { it.isFile }.toList())
    }

    @Test
    fun `a near miss and a dump queued when the recordings are deleted are not written`() {
        if (!BuildConfig.DEBUG) return
        record(true)
        val busy = CountDownLatch(1)
        val release = CountDownLatch(1)
        // El primer volcado ocupa el hilo de archivos mientras se borra.
        onFileThread = {
            busy.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        broadcast(WakeWordService.ACTION_DUMP_AUDIO)
        assertTrue(busy.await(5, TimeUnit.SECONDS))
        nearMiss()

        DebugRecordings.deleteClips(filesDir)
        release.countDown()
        drain()

        assertEquals(emptyList<File>(), filesDir.walk().filter { it.isFile }.toList())
    }

    @Test
    fun `what is recorded after deleting is written as usual`() {
        record(true)
        DebugRecordings.deleteClips(filesDir)
        // Un borrado de hace un minuto: todo el audio del anillo es posterior.
        DebugRecordings.deletedAtNanos = System.nanoTime() - 60_000_000_000L

        detect()
        nearMiss()
        broadcast(WakeWordService.ACTION_DUMP_AUDIO)
        drain()

        assertEquals(
            if (BuildConfig.DEBUG) listOf("detections", "dump", "near-misses") else emptyList(),
            routesOnDisk(),
        )
    }

    @Test
    fun `deleting closes a running capture and leaves nothing of it`() {
        if (!BuildConfig.DEBUG) return
        record(true)
        broadcast(WakeWordService.ACTION_START_CAPTURE)
        awaitUntil("captura en marcha") { session!!.ambient != null }
        val writer = session!!.ambient!!
        writer.offer(ByteArray(3200) { 1 }, 3200)

        DebugRecordings.deleteClips(filesDir)

        assertTrue(writer.isFinished)
        assertEquals(emptyList<File>(), filesDir.walk().filter { it.isFile }.toList())
    }

    @Test
    fun `deleting does not follow a folder that is a symbolic link`() {
        val outside = Files.createTempDirectory("outside").toFile()
        try {
            val kept = listOf("det-1-0.990.wav", "amb-1-0.wav.tmp").map { File(outside, it) }
            kept.forEach { it.writeText("x") }
            for (name in listOf("detections", "near-misses", "ambient")) {
                Files.createSymbolicLink(File(filesDir, name).toPath(), outside.toPath())
            }

            assertEquals(0, DebugRecordings.deleteClips(filesDir))

            assertTrue(kept.all { it.isFile })
        } finally {
            outside.deleteRecursively()
        }
    }

    @Test
    fun `every route writes with the switch on in debug and none in release`() {
        record(true)
        detect()
        nearMiss()
        broadcast(WakeWordService.ACTION_DUMP_AUDIO)
        broadcast(WakeWordService.ACTION_START_CAPTURE)
        drain()

        assertEquals(
            if (BuildConfig.DEBUG) listOf("ambient", "detections", "dump", "near-misses") else emptyList(),
            routesOnDisk(),
        )
    }

    @Test
    fun `a clip taken after deleting drops the audio already in the ring`() {
        record(true)
        DebugRecordings.deleteClips(filesDir)
        ageTheRing()

        detect()
        drain()

        assertEquals(emptyList<File>(), filesDir.walk().filter { it.isFile }.toList())
    }

    @Test
    fun `a near miss taken after deleting drops the audio already in the ring`() {
        if (!BuildConfig.DEBUG) return
        record(true)
        DebugRecordings.deleteClips(filesDir)
        ageTheRing()

        nearMiss()
        drain()

        assertEquals(emptyList<File>(), filesDir.walk().filter { it.isFile }.toList())
    }

    @Test
    fun `a clip whose audio started just before the deletion is dropped`() {
        if (!BuildConfig.DEBUG) return
        record(true)
        recordings.startClip(session!!, 0.99f)
        // El anillo tiene 100 ms: el audio empezó, a más tardar, 100 ms antes de ahora.
        DebugRecordings.deletedAtNanos = System.nanoTime() - RING_AUDIO_NANOS

        recordings.submitClip(session!!.clip!!)
        drain()

        assertEquals(emptyList<String>(), routesOnDisk().flatMap { File(filesDir, it).list().orEmpty().toList() })
    }

    @Test
    fun `a clip whose audio started just after the deletion is kept`() {
        if (!BuildConfig.DEBUG) return
        record(true)
        val before = System.nanoTime()
        recordings.startClip(session!!, 0.99f)
        DebugRecordings.deletedAtNanos = before - RING_AUDIO_NANOS - 1

        recordings.submitClip(session!!.clip!!)
        drain()

        assertEquals(1, File(filesDir, "detections").list().orEmpty().size)
    }

    @Test
    fun `a clip the deletion already removed is logged as discarded`() {
        val gone = File(filesDir, "det-1-0.990.wav")
        DebugRecordings.deletedAtNanos = System.nanoTime()
        val messages = mutableListOf<String>()

        assertTrue(DebugRecordings.dropIfDeleted(gone, 0L) { messages += it })

        assertEquals(
            listOf("discarded det-1-0.990.wav: recorded before the recordings were deleted"),
            messages,
        )
    }

    @Test
    fun `a clip that cannot be deleted is not logged as discarded`() {
        // Una carpeta con contenido: delete() falla y sigue ahí.
        val stuck = File(filesDir, "det-1-0.990.wav")
        File(stuck, "inside").apply { parentFile!!.mkdirs() }.writeText("x")
        DebugRecordings.deletedAtNanos = System.nanoTime()
        val messages = mutableListOf<String>()

        assertTrue(DebugRecordings.dropIfDeleted(stuck, 0L) { messages += it })

        assertEquals(
            listOf("could not delete det-1-0.990.wav: recorded before the recordings were deleted"),
            messages,
        )
    }

    private fun record(enabled: Boolean) {
        stored["dev_recording_enabled"] = enabled
    }

    private fun session(): WakeWordService.Session {
        val ring = PcmRingBuffer(PcmRingBuffer.SAMPLE_RATE * PcmRingBuffer.BYTES_PER_SAMPLE * 4)
        ring.append(ByteArray(3200) { 1 }, 0, 3200)
        return WakeWordService.Session(
            mic = Mockito.mock(MicResources::class.java),
            decision = Mockito.mock(WakeWordDecision::class.java),
            capture = ring,
        )
    }

    /**
     * El anillo de la prueba no recibe audio nuevo: su inicio se calcula 100 ms
     * antes de ahora. Adelantar la marca del borrado la deja después de ese
     * audio aunque el hilo se demore. Falla si el borrado no dejó marca.
     */
    private fun ageTheRing() {
        DebugRecordings.deletedAtNanos = DebugRecordings.deletedAtNanos!! + 60_000_000_000L
    }

    private fun detect() {
        val active = session!!
        recordings.startClip(active, 0.99f)
        active.clip?.let { recordings.submitClip(it) }
    }

    private fun nearMiss() {
        Mockito.mockStatic(SystemClock::class.java).use { clock ->
            clock.`when`<Long> { SystemClock.elapsedRealtime() }.thenReturn(nextClock())
            recordings.nearMiss(session!!, 0.7f)
        }
    }

    private fun broadcast(action: String) {
        val intent = Mockito.mock(Intent::class.java)
        Mockito.`when`(intent.action).thenReturn(action)
        for (receiver in receivers) {
            val spy = Mockito.spy(receiver)
            Mockito.doReturn(Mockito.mock(BroadcastReceiver.PendingResult::class.java))
                .`when`(spy).goAsync()
            spy.onReceive(context, intent)
        }
    }

    /** Apaga los ejecutores y espera a sus hilos: lo encolado ya está en disco. */
    private fun drain() {
        recordings.close()
        val names = setOf("audio-files", "ambient-control")
        do {
            val alive = Thread.getAllStackTraces().keys.filter { it.name in names }
            alive.forEach { it.join(5_000) }
        } while (alive.isNotEmpty())
        session?.ambient?.let {
            it.stop("test over")
            it.join(5_000)
        }
    }

    private fun routesOnDisk(): List<String> =
        filesDir.list().orEmpty().map { it.substringBefore("-1").substringBefore("-2") }.sorted()

    private fun assertNothingOnDisk() {
        assertEquals(emptyList<String>(), filesDir.walk().drop(1).map { it.name }.toList())
    }

    private companion object {
        /** 3200 bytes de PCM a 16 kHz y 16 bits. */
        const val RING_AUDIO_NANOS = 100_000_000L

        /**
         * La pausa entre casi detecciones es del proceso y no se puede retrasar:
         * se usa el reloj de las pruebas del servicio, para que las que corren
         * después sigan por delante.
         */
        fun nextClock(): Long = harnessClockSeed.addAndGet(10_000_000L)
    }
}
