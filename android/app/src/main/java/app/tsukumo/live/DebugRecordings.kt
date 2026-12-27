package app.tsukumo.live

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import app.tsukumo.live.WakeWordService.Companion.ACTION_DUMP_AUDIO
import app.tsukumo.live.WakeWordService.Companion.ACTION_START_CAPTURE
import app.tsukumo.live.WakeWordService.Companion.ACTION_STOP_CAPTURE
import app.tsukumo.live.WakeWordService.Companion.EXTRA_MINUTES
import app.tsukumo.live.WakeWordService.Companion.TAG
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.anillo.PcmRingBuffer
import app.tsukumo.live.escucha.ListeningStatus
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException

internal class PendingClip(
    val pre: ByteArray,
    val plan: DetectionClip.Plan,
    val epochMillis: Long,
    val score: Float,
    val audioStartNanos: Long,
) {
    val post = ByteArray(plan.postBytes)
    var filled = 0

    fun append(pcm: ByteArray, offset: Int, length: Int): Boolean {
        val take = minOf(plan.postBytes - filled, length)
        if (take > 0) {
            System.arraycopy(pcm, offset, post, filled, take)
            filled += take
        }
        return DetectionClip.isComplete(filled, plan)
    }
}

/**
 * Las grabaciones de depuración de [WakeWordService]: volcados, clips de
 * detección, casi detecciones, ambiente y sus purgas. Solo graba en debug y
 * con [Settings.recordingEnabled].
 */
internal class DebugRecordings(
    private val service: Context,
    private val mainHandler: Handler,
    private val currentSession: () -> WakeWordService.Session?,
    private val deliveryActive: () -> Boolean,
) {
    /**
     * Shell (`adb shell am broadcast -p`) is another uid, so a non-exported
     * receiver never sees that broadcast. DUMP is granted to the shell and not
     * to ordinary apps. Only debug builds register this. The receiver returns
     * immediately and one background thread writes the WAV into the app's
     * private files directory, keeping at most [MAX_DUMPS] files.
     *
     * Pull one (the installed debug build is debuggable):
     * adb -s <serial> exec-out run-as app.tsukumo.live cat files/<name>.wav > out.wav
     */
    private val dumpReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_DUMP_AUDIO) return
            val pending = goAsync()
            val executor = fileExecutor
            if (executor == null) {
                pending.finish()
                return
            }
            try {
                executor.execute {
                    try {
                        dumpCapture()
                    } finally {
                        pending.finish()
                    }
                }
            } catch (e: RejectedExecutionException) {
                pending.finish()
            }
        }
    }

    /**
     * Debug-only ambient capture controls, protected like the dump receiver so
     * only shell (DUMP) or privileged callers can start or stop a recording.
     */
    private val captureReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!BuildConfig.DEBUG) return
            when (intent?.action) {
                ACTION_START_CAPTURE -> {
                    val minutes =
                        intent.getIntExtra(EXTRA_MINUTES, AmbientCapture.DEFAULT_MINUTES)
                    submitAmbient { startAmbient(minutes) }
                }
                ACTION_STOP_CAPTURE -> submitAmbient { stopAmbient("stop broadcast") }
            }
        }
    }

    private val fileExecutor: ExecutorService? =
        if (BuildConfig.DEBUG) {
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "audio-files")
            }
        } else {
            null
        }

    /**
     * One thread owns every ambient start, stop and teardown, plus the
     * directory/file work they do, so a new writer can never purge another
     * writer's live `.tmp` file.
     */
    private val ambientExecutor: ExecutorService? =
        if (BuildConfig.DEBUG) {
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "ambient-control")
            }
        } else {
            null
        }

    /** Lazy: el contexto ya está adjunto y `filesDir` es válido al usarse. */
    private val nearMissStore: NearMissStore by lazy {
        NearMissStore(File(service.filesDir, NearMissClip.DIR))
    }

    /**
     * Los 14 días se cumplen sin clips nuevos y aunque el interruptor esté
     * apagado: una poda diaria mientras el servicio viva, en el hilo de
     * archivos.
     */
    private val dailyPrune = DailyPrune(
        postDelayed = { delay, work -> mainHandler.postDelayed(work, delay) },
        remove = { work -> mainHandler.removeCallbacks(work) },
        prune = {
            runCatching {
                fileExecutor?.execute { nearMissStore.prune(System.currentTimeMillis()) }
            }
        },
    )

    private var dumpRegistered = false
    private var captureRegistered = false
    private val ambientLock = Any()

    fun register() {
        if (BuildConfig.DEBUG) {
            registerDumpReceiver()
            registerCaptureReceiver()
        }
    }

    /** Al apagar el interruptor se cierra la captura ambiente en curso. */
    fun onSwitchChanged() {
        if (!BuildConfig.DEBUG) return
        if (Settings.recordingEnabled(service)) return
        submitAmbient { stopAmbient("recording switched off") }
    }

    fun startPruning() {
        dailyPrune.start()
    }

    fun stopPruning() {
        dailyPrune.stop()
    }

    fun unregister() {
        if (dumpRegistered) {
            runCatching { service.unregisterReceiver(dumpReceiver) }
            dumpRegistered = false
        }
        if (captureRegistered) {
            runCatching { service.unregisterReceiver(captureReceiver) }
            captureRegistered = false
        }
    }

    fun close() {
        fileExecutor?.shutdown()
        ambientExecutor?.shutdown()
    }

    /**
     * Suelta la captura ambiente de [active] y la manda a cerrar. Devuelve la
     * espera encolada en el hilo de control, si hay una.
     */
    fun detach(active: WakeWordService.Session): Future<*>? {
        val writer = synchronized(ambientLock) {
            val current = active.ambient
            active.ambient = null
            current
        }
        // Signal the writer before releasing the microphone, then let the
        // audio thread stop waiting on slow storage. The join is queued on the
        // ambient thread so it also serializes with any later start.
        writer?.stop("listening stopped")
        return writer?.let { w -> submitAmbient { w.join(AMBIENT_JOIN_MS) } }
    }

    private fun registerDumpReceiver() {
        if (dumpRegistered) return
        val filter = IntentFilter(ACTION_DUMP_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) {
            service.registerReceiver(
                dumpReceiver,
                filter,
                android.Manifest.permission.DUMP,
                null,
                Context.RECEIVER_EXPORTED,
            )
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            service.registerReceiver(
                dumpReceiver,
                filter,
                android.Manifest.permission.DUMP,
                null,
            )
        }
        dumpRegistered = true
    }

    private fun registerCaptureReceiver() {
        if (captureRegistered) return
        val filter = IntentFilter().apply {
            addAction(ACTION_START_CAPTURE)
            addAction(ACTION_STOP_CAPTURE)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            service.registerReceiver(
                captureReceiver,
                filter,
                android.Manifest.permission.DUMP,
                null,
                Context.RECEIVER_EXPORTED,
            )
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            service.registerReceiver(
                captureReceiver,
                filter,
                android.Manifest.permission.DUMP,
                null,
            )
        }
        captureRegistered = true
    }

    private fun dumpCapture() {
        if (!Settings.recordingEnabled(service)) return
        val ring = currentSession()?.capture
        if (ring == null) {
            Log.i(TAG, "dump skipped: not listening")
            return
        }
        val dir = service.filesDir
        val name = "dump-${System.currentTimeMillis()}.wav"
        val file = File(dir, name)
        val tmp = File(dir, "$name.tmp")
        val snapshotNanos = System.nanoTime()
        try {
            FileOutputStream(tmp).use { ring.writeWav(it) }
            if (!tmp.renameTo(file)) {
                throw IOException("could not rename ${tmp.name} to ${file.name}")
            }
        } catch (e: IOException) {
            tmp.delete()
            Log.e(TAG, "dump failed", e)
            return
        }
        val pcmBytes = file.length() - WavWriter.HEADER_BYTES
        if (dropIfDeleted(file, audioStartNanos(pcmBytes, snapshotNanos), ::info)) return
        pruneDumps(dir)
        Log.i(TAG, "dumped ${file.absolutePath}")
    }

    /** Keeps the [MAX_DUMPS] newest `dump-*.wav` files and drops leftover temps. */
    private fun pruneDumps(dir: File) {
        val temps = dir.listFiles { candidate ->
            candidate.isFile && candidate.name.startsWith("dump-") && candidate.name.endsWith(".wav.tmp")
        }
        temps?.forEach { it.delete() }
        val dumps = dir.listFiles { candidate ->
            candidate.isFile && candidate.name.startsWith("dump-") && candidate.name.endsWith(".wav")
        } ?: return
        dumps.sortByDescending { it.name }
        for (old in dumps.drop(MAX_DUMPS)) {
            if (!old.delete()) Log.w(TAG, "could not delete old dump ${old.name}")
        }
    }

    fun startClip(active: WakeWordService.Session, score: Float) {
        if (!Settings.recordingEnabled(service)) return
        if (active.clip != null) {
            Log.i(TAG, "clip skipped: previous post-roll still collecting")
            return
        }
        val plan = DetectionClip.plan()
        // Copy only the 3 s pre-roll out of the ring, not the whole ring.
        val pre = active.capture.copyTailPcm(plan.preBytes)
        val started = audioStartNanos(pre.size.toLong())
        active.clip = PendingClip(pre, plan, System.currentTimeMillis(), score, started)
    }

    fun submitClip(clip: PendingClip) {
        if (!BuildConfig.DEBUG) return
        val executor = fileExecutor ?: return
        try {
            executor.execute { writeClip(clip) }
        } catch (e: RejectedExecutionException) {
            Log.w(TAG, "clip dropped: writer is shut down")
        }
    }

    private fun writeClip(clip: PendingClip) {
        // Se relee aquí: el interruptor pudo apagarse durante el post-roll.
        if (!Settings.recordingEnabled(service)) return
        val dir = File(service.filesDir, DETECTIONS_DIR)
        if (!dir.isDirectory && !dir.mkdirs()) {
            Log.e(TAG, "detections directory unavailable: $dir")
            return
        }
        val postLength = DetectionClip.postLength(clip.filled, clip.plan)
        val name = "det-${clip.epochMillis}-${scoreLabel(clip.score)}.wav"
        val file = File(dir, name)
        val tmp = File(dir, "$name.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(WavWriter.header(clip.pre.size + postLength))
                out.write(clip.pre)
                out.write(clip.post, 0, postLength)
            }
            if (!tmp.renameTo(file)) {
                throw IOException("could not rename ${tmp.name} to ${file.name}")
            }
        } catch (e: IOException) {
            tmp.delete()
            Log.e(TAG, "clip write failed", e)
            return
        }
        if (dropIfDeleted(file, clip.audioStartNanos, ::info)) return
        pruneDetections(dir)
        Log.i(TAG, "detection clip ${file.absolutePath} bytes=${clip.pre.size + postLength}")
    }

    /**
     * Un episodio de casi activación terminó. Copia los últimos cuatro
     * segundos en este hilo y deja la escritura al executor de archivos: si
     * tarda, el clip se descarta y la detección no espera.
     */
    fun nearMiss(active: WakeWordService.Session, peak: Float) {
        if (!BuildConfig.DEBUG) return
        if (!Settings.recordingEnabled(service)) return
        if (!Settings.nearMissClipsEnabled(service)) return
        if (NearMissClip.conversationBlocks(
                detectorSuppressedForLive = active.detectorSuppressedForLive,
                liveSessionActive = ListeningStatus.isLiveSessionActive,
                deliveryActive = deliveryActive(),
            )
        ) {
            return
        }
        val nowElapsed = SystemClock.elapsedRealtime()
        if (!active.nearMiss.allowsClip(nowElapsed)) return
        if (!NearMissClip.shouldSave(peak)) return
        val executor = fileExecutor ?: return
        val pcm = active.capture.copyTailPcm(NearMissClip.plan.totalBytes)
        if (pcm.isEmpty()) return
        if (!nearMissThrottle.tryAccept()) {
            Log.i(TAG, "near-miss clip skipped: less than ${NearMissClip.MIN_INTERVAL_MS}ms")
            return
        }
        val epochMillis = System.currentTimeMillis()
        val started = audioStartNanos(pcm.size.toLong())
        try {
            executor.execute { writeNearMissFile(pcm, epochMillis, nowElapsed, peak, started) }
        } catch (e: RejectedExecutionException) {
            Log.w(TAG, "near-miss clip dropped: writer is shut down")
        }
    }

    /**
     * Una activación del detector rechazada por la confirmación. Se guarda
     * aparte de los casi aciertos (`reject-...`), con los dos puntajes en el
     * nombre, usando los mismos límites y el mismo hilo de archivos.
     */
    fun rejected(
        active: WakeWordService.Session,
        detectorScore: Float,
        confirmScore: Float,
    ) {
        if (!BuildConfig.DEBUG) return
        if (!Settings.recordingEnabled(service)) return
        if (!Settings.nearMissClipsEnabled(service)) return
        if (NearMissClip.conversationBlocks(
                detectorSuppressedForLive = active.detectorSuppressedForLive,
                liveSessionActive = ListeningStatus.isLiveSessionActive,
                deliveryActive = deliveryActive(),
            )
        ) {
            return
        }
        val nowElapsed = SystemClock.elapsedRealtime()
        if (!active.nearMiss.allowsClip(nowElapsed)) return
        val executor = fileExecutor ?: return
        val pcm = active.capture.copyTailPcm(NearMissClip.plan.totalBytes)
        if (pcm.isEmpty()) return
        if (!nearMissThrottle.tryAccept()) {
            Log.i(TAG, "rejected clip skipped: less than ${NearMissClip.MIN_INTERVAL_MS}ms")
            return
        }
        val epochMillis = System.currentTimeMillis()
        val started = audioStartNanos(pcm.size.toLong())
        try {
            executor.execute {
                writeRejectedFile(pcm, epochMillis, nowElapsed, detectorScore, confirmScore, started)
            }
        } catch (e: RejectedExecutionException) {
            Log.w(TAG, "rejected clip dropped: writer is shut down")
        }
    }

    /** Corre en el hilo de archivos. Un disco lleno no toca la escucha. */
    private fun writeRejectedFile(
        pcm: ByteArray,
        epochMillis: Long,
        submittedElapsed: Long,
        detectorScore: Float,
        confirmScore: Float,
        audioStartNanos: Long,
    ) {
        if (!Settings.recordingEnabled(service)) return
        val startedAt = SystemClock.elapsedRealtime()
        if (NearMissClip.isTooLate(submittedElapsed, startedAt)) {
            Log.i(TAG, "rejected clip discarded: writer was busy")
            return
        }
        val file = nearMissStore.writeRejected(pcm, epochMillis, detectorScore, confirmScore) ?: run {
            Log.w(TAG, "rejected clip could not be written")
            return
        }
        if (dropIfDeleted(file, audioStartNanos, ::info)) return
        Log.i(TAG, "rejected clip ${file.absolutePath} bytes=${pcm.size}")
    }

    /** Corre en el hilo de archivos. Un disco lleno no toca la escucha. */
    private fun writeNearMissFile(
        pcm: ByteArray,
        epochMillis: Long,
        submittedElapsed: Long,
        score: Float,
        audioStartNanos: Long,
    ) {
        if (!Settings.recordingEnabled(service)) return
        val startedAt = SystemClock.elapsedRealtime()
        if (NearMissClip.isTooLate(submittedElapsed, startedAt)) {
            Log.i(TAG, "near-miss clip discarded: writer was busy")
            return
        }
        val file = nearMissStore.write(pcm, epochMillis, score) ?: run {
            Log.w(TAG, "near-miss clip could not be written")
            return
        }
        if (dropIfDeleted(file, audioStartNanos, ::info)) return
        Log.i(TAG, "near-miss clip ${file.absolutePath} bytes=${pcm.size}")
    }

    private fun pruneDetections(dir: File) {
        dir.listFiles { candidate ->
            candidate.isFile && candidate.name.startsWith("det-") && candidate.name.endsWith(".wav.tmp")
        }?.forEach { it.delete() }
        val clips = dir.listFiles { candidate ->
            candidate.isFile && candidate.name.startsWith("det-") && candidate.name.endsWith(".wav")
        } ?: return
        val stored = clips.mapNotNull { file ->
            val epoch = file.name.removePrefix("det-").substringBefore('-').toLongOrNull()
                ?: return@mapNotNull null
            FileRetention.StoredFile(file.name, file.length(), epoch)
        }
        for (old in FileRetention.byCount(stored, DetectionClip.MAX_FILES)) {
            val file = File(dir, old.name)
            if (!file.delete()) Log.w(TAG, "could not delete old detection ${old.name}")
        }
    }

    private fun startAmbient(requestedMinutes: Int) {
        if (!Settings.recordingEnabled(service)) return
        val minutes = AmbientCapture.clampMinutes(requestedMinutes)
        val active = currentSession()
        if (active == null) {
            Log.i(TAG, "ambient skipped: not listening")
            return
        }
        synchronized(ambientLock) {
            if (active.ambient != null) {
                Log.i(TAG, "ambient already capturing")
                return
            }
            if (!active.running || currentSession() !== active) {
                Log.i(TAG, "ambient skipped: session ended")
                return
            }
            val chunkBytes = AmbientCapture.chunkBytes()
            val totalBytes = AmbientCapture.totalBytes(minutes)
            val writer = AmbientWriter(
                dir = File(service.filesDir, AMBIENT_DIR),
                chunkBytes = chunkBytes,
                totalBytes = totalBytes,
                onFinished = ::onAmbientFinished,
            )
            if (!writer.start()) return
            active.ambient = writer
            Log.i(
                TAG,
                "ambient start minutes=$minutes chunkBytes=$chunkBytes totalBytes=$totalBytes",
            )
        }
    }

    /** Runs on the ambient thread: stops the writer and waits for its files. */
    private fun stopAmbient(reason: String) {
        if (!BuildConfig.DEBUG) return
        val writer = synchronized(ambientLock) {
            val active = currentSession()
            val current = active?.ambient
            active?.ambient = null
            current
        }
        if (writer == null) {
            Log.i(TAG, "ambient stop ignored: not capturing ($reason)")
            return
        }
        Log.i(TAG, "ambient stop requested: $reason")
        writer.stop(reason)
        writer.join(AMBIENT_JOIN_MS)
    }

    /** Runs on the writer thread once the last chunk is closed. */
    private fun onAmbientFinished(writer: AmbientWriter) {
        synchronized(ambientLock) {
            val active = currentSession()
            if (active?.ambient === writer) active.ambient = null
        }
    }

    private fun submitAmbient(block: () -> Unit): Future<*>? {
        val executor = ambientExecutor ?: run {
            block()
            return null
        }
        return try {
            executor.submit(block)
        } catch (e: RejectedExecutionException) {
            Log.w(TAG, "ambient task dropped: control thread is shut down")
            null
        }
    }

    private fun info(message: String) {
        Log.i(TAG, message)
    }

    private fun scoreLabel(score: Float): String =
        java.lang.String.format(java.util.Locale.US, "%.3f", score)

    companion object {
        /** Uno cada diez segundos aunque la sesión de escucha se reinicie. */
        private val nearMissThrottle = NearMissThrottle({ SystemClock.elapsedRealtime() })

        const val AMBIENT_JOIN_MS = 2000L
        private const val NANOS_PER_SECOND = 1_000_000_000L

        /** Marca del último borrado, en `System.nanoTime`; null si no hubo. */
        @Volatile
        internal var deletedAtNanos: Long? = null

        /** Cuándo empezó el audio de [pcmBytes] que terminaba en [endNanos]. */
        internal fun audioStartNanos(pcmBytes: Long, endNanos: Long = System.nanoTime()): Long =
            endNanos - pcmBytes * NANOS_PER_SECOND /
                (PcmRingBuffer.SAMPLE_RATE * PcmRingBuffer.BYTES_PER_SAMPLE)

        /**
         * Se mira después de renombrar: o el borrado ya listó el archivo, o
         * aquí se ve su marca.
         */
        internal fun dropIfDeleted(file: File, audioStartNanos: Long, log: (String) -> Unit): Boolean {
            val deleted = deletedAtNanos ?: return false
            if (audioStartNanos - deleted > 0) return false
            // El borrado pudo llevárselo antes: cuenta como descartado.
            val outcome = if (file.delete() || !file.exists()) "discarded" else "could not delete"
            log("$outcome ${file.name}: recorded before the recordings were deleted")
            return true
        }

        /**
         * Cierra la captura ambiente en curso, borra los clips, volcados y
         * temporales de [filesDir] y dice cuántos. Lo que aún no está escrito
         * y tiene audio anterior se descarta al escribirse. No entra en una
         * carpeta que sea un enlace simbólico.
         */
        fun deleteClips(filesDir: File): Int {
            deletedAtNanos = System.nanoTime()
            AmbientWriter.stopAll("recordings deleted", AMBIENT_JOIN_MS)
            val inFolders = listOf(DETECTIONS_DIR, NearMissClip.DIR, AMBIENT_DIR)
                .map { File(filesDir, it) }
                .filterNot { Files.isSymbolicLink(it.toPath()) }
                .flatMap { it.listFiles().orEmpty().toList() }
            val dumps = filesDir.listFiles().orEmpty().filter { it.name.startsWith("dump-") }
            return (inFolders + dumps).count { file ->
                val clip = file.name.endsWith(".wav") || file.name.endsWith(".wav.tmp")
                clip && file.delete()
            }
        }
        const val MAX_DUMPS = 5
        private const val DETECTIONS_DIR = "detections"
        private const val AMBIENT_DIR = "ambient"
    }
}
