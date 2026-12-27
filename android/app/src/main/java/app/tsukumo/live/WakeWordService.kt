package app.tsukumo.live

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.AudioRecord
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.anillo.PcmRingBuffer
import app.tsukumo.live.core.CoreLink
import app.tsukumo.live.core.CorePhase
import app.tsukumo.live.core.coreVoice
import app.tsukumo.live.core.setCoreVoice
import app.tsukumo.live.escucha.ListeningStatus
import app.tsukumo.live.webrtc.CoreSignalingClient
import app.tsukumo.live.core.EnrollmentSnapshot
import app.tsukumo.live.core.SseEvent
import app.tsukumo.live.core.sseCloseSource
import app.tsukumo.live.core.StoredEnrollment
import app.tsukumo.live.core.applyLiveControl
import app.tsukumo.live.core.coreNeedsEnrollment
import app.tsukumo.live.reminders.ReminderRuntime
import app.tsukumo.live.reminders.WakeWordReminderWiring
import app.tsukumo.live.webrtc.DetectionSound
import app.tsukumo.live.webrtc.LiveSessionFinish
import app.tsukumo.live.webrtc.LiveSessionStateMachine
import app.tsukumo.live.webrtc.LiveSignalingRoute
import app.tsukumo.live.webrtc.LiveWebRtcSession
import app.tsukumo.live.webrtc.PcmRingFrameSource
import app.tsukumo.live.webrtc.SessionOrigin
import app.tsukumo.live.webrtc.StubSignalingClient
import app.tsukumo.live.webrtc.WakeWordLiveTrigger
import app.tsukumo.live.webrtc.decideLiveRoute
import app.tsukumo.live.webrtc.detectionSound
import app.tsukumo.live.webrtc.dialect.LiveDialects
import app.tsukumo.live.webrtc.idioma.idiomaVoz
import app.tsukumo.live.webrtc.quotaMessage
import app.tsukumo.live.webrtc.textoPantalla
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Foreground service that keeps the microphone open and the wake-word engine
 * running while the screen is locked.
 */
class WakeWordService : Service(), SharedPreferences.OnSharedPreferenceChangeListener {
    internal class Session(
        val mic: MicResources,
        val decision: WakeWordDecision,
        val capture: PcmRingBuffer,
    ) {
        @Volatile var running = true
        @Volatile var thread: Thread? = null
        @Volatile var ambient: AmbientWriter? = null
        @Volatile var detectorSuppressedForLive = false
        @Volatile var stoppedForHandover = false
        @Volatile var resetEngineRequested = false
        var detectionSessionOpen = false
        var detectionFailedBroadcast = false
        var detectionNackPlayed = false
        var clip: PendingClip? = null
        val nearMiss = NearMissTracker()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val recordings = DebugRecordings(
        service = this,
        mainHandler = mainHandler,
        currentSession = { sessions.current() },
        deliveryActive = { activeWebRtcSession.get() != null },
    )
    private val liveStateMachine = LiveSessionStateMachine { transition ->
        onLiveStateChanged(transition)
    }
    private val liveTrigger = WakeWordLiveTrigger(liveStateMachine, texto = textoPantalla())
    private val reminderWiring by lazy {
        WakeWordReminderWiring(
            startPolling = {
                runCatching { ReminderRuntime.startPolling(this) }
                    .onFailure { Log.w(TAG, "reminders not started", it) }
            },
            wakeWordDetected = {
                runCatching { ReminderRuntime.get(this).onWakeWordDetected() }
                    .onFailure { Log.w(TAG, "reminders wake hook failed", it) }
            },
            conversationIdle = {
                runCatching { ReminderRuntime.get(this).onConversationIdle() }
                    .onFailure { Log.w(TAG, "reminders conversation cleanup failed", it) }
            },
            stopPolling = {
                runCatching { ReminderRuntime.stopPolling() }
            },
        )
    }
    private val activeWebRtcSession = AtomicReference<LiveWebRtcSession?>(null)
    @Volatile private var serviceDestroyed = false
    /** This instance currently holds the foreground slot for listening. */
    @Volatile private var foregroundListening = false
    /** Last text shown while listening; Core phase refreshes must not erase it. */
    @Volatile private var lastListeningText: String? = null
    private val restartScheduler = ListenRestartScheduler(
        poster = object : ListenRestartScheduler.Poster {
            override fun postDelayed(work: Runnable, delayMillis: Long) {
                mainHandler.postDelayed(work, delayMillis)
            }

            override fun remove(work: Runnable) {
                mainHandler.removeCallbacks(work)
            }
        },
        canStart = {
            !serviceDestroyed &&
                Settings.listeningRequested(this) &&
                !microphoneBusy()
        },
        start = { startListening() },
        onGiveUp = {
            // The scheduler's own pending flag is already false when it gives
            // up; the app-facing marker must be cleared too or a kill right
            // after this would keep saying "volviendo a escuchar".
            restartWait.giveUp {
                stopIfListeningNoLongerApplies("vencio la espera de reinicio")
            }
        },
    )
    private val idleResume = IdleResume()
    private val corePhaseListener: (CorePhase) -> Unit = {
        // El estado se lee fuera del hilo principal y la notificación recibe el
        // valor ya leído, sin volver a tocar el Keystore en main.
        Thread({
            val snapshot = CoreLink.refreshEnrollmentSnapshot(this)
            mainHandler.post { refreshListeningNotification(snapshot) }
        }, "core-state").apply {
            isDaemon = true
            start()
        }
    }
    private val liveIdleListener: () -> Unit = {
        // The IDLE transition may happen on the WebRTC thread and may come
        // from a previous instance's state machine, so the deferred start is
        // always posted to this instance's main thread.
        mainHandler.post { resumeAfterLiveIdle() }
    }
    /** Session that owns the stable-listening timer, and is checked by it. */
    @Volatile private var stableSession: Session? = null
    private val stableTimer = StableListeningTimer(
        poster = object : ListenRestartScheduler.Poster {
            override fun postDelayed(work: Runnable, delayMillis: Long) {
                mainHandler.postDelayed(work, delayMillis)
            }

            override fun remove(work: Runnable) {
                mainHandler.removeCallbacks(work)
            }
        },
        onStable = { onStableListening() },
    )
    private val liveEventListener: (SseEvent) -> Unit = { event ->
        val session = activeWebRtcSession.get()
        applyLiveControl(
            event = event,
            hasSession = session != null,
            activeSessionId = session?.sessionId(),
            closeSession = {
                val current = activeWebRtcSession.get() ?: return@applyLiveControl
                Log.i(TAG, "sse cierra la sesion ${current.sessionId()}")
                closeWebRtcSessionOffMain(current, sseCloseSource(event))
            },
            notePending = { id -> activeWebRtcSession.get()?.notePendingClose(id) },
            revokeEnrollment = {
                CoreLink.revokeCurrent(this@WakeWordService)
            },
        )
    }

    override fun onCreate() {
        super.onCreate()
        ListeningNotifications.createChannel(this)
        Settings.prefs(this).registerOnSharedPreferenceChangeListener(this)
        recordings.register()
        // La antigüedad también se cumple aunque no se grabe nada nuevo.
        recordings.startPruning()
        // SSE stays up while this process is listening. Enrollment is optional:
        // a missing token must not stop the microphone.
        CoreLink.addLiveEventListener(liveEventListener)
        CoreLink.addListener(corePhaseListener)
        addLiveIdleListener(liveIdleListener)
        runCatching { CoreLink.acquire(this) }
            .onFailure { Log.w(TAG, "core link not started", it) }
        reminderWiring.onServiceCreated()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                cancelRestart()
                Settings.setListeningRequested(this, false)
                activeWebRtcSession.getAndSet(null)?.let {
                    closeWebRtcSessionOffMain(it, "servicio detenido")
                }
                stopListening()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_CLOSE_LIVE -> {
                activeWebRtcSession.get()?.let { closeWebRtcSessionOffMain(it, "cierre manual") }
            }
            // A null intent is the platform restarting us after a kill
            // (START_STICKY). Never open a second detector: startListening
            // reuses the running session.
            null -> if (intent == null) restartAfterKill() else startListening()
            else -> startListening()
        }
        // A deferred start counts too: IDLE may arrive before this line.
        val listening = ListeningStatus.isRunning || restartScheduler.pending || idleResume.pending
        return if (listening) START_STICKY else START_NOT_STICKY
    }

    /**
     * The microphone has an owner ([ListenGate]): an installed detector, a
     * live session that has not reached IDLE, or a wake-word delivery.
     * Near-miss clips ask something else on purpose (they run while the
     * detector listens): see [NearMissClip.conversationBlocks].
     */
    private fun microphoneBusy(
        detectorActive: Boolean = sessions.current() != null,
        deliveryActive: Boolean = activeWebRtcSession.get() != null,
    ): Boolean = !ListenGate.canOpenMicrophone(
        detectorActive = detectorActive,
        liveActive = ListeningStatus.isLiveSessionActive,
        deliveryActive = deliveryActive,
    )

    /**
     * The system killed the listening service. Wait a growing amount before
     * opening the microphone again, so a repeated crash cannot spin the
     * detector, and keep the foreground slot while waiting.
     */
    private fun restartAfterKill() {
        if (!Settings.listeningRequested(this)) {
            stopSelf()
            return
        }
        if (microphoneBusy()) {
            Log.i(TAG, "restart skipped: the microphone already has an owner")
            return
        }
        val attempt = Settings.restartAttempt(this)
        val delay = ListenRestart.delayMillis(attempt)
        Settings.setRestartAttempt(this, attempt + 1)
        try {
            startForeground(
                WakeTray.LISTENING_ID,
                listeningNotification(getString(R.string.notification_restarting)),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        } catch (e: RuntimeException) {
            Log.e(TAG, "restart: microphone foreground service not allowed now", e)
            stopForegroundDenied()
            return
        }
        // The wait is listening, not stopped: a stale "dejo de escuchar"
        // notice would contradict both the app and the foreground one.
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .cancel(WakeTray.STOPPED_ID)
        if (delay <= 0L) {
            startListening()
            return
        }
        Log.i(TAG, "restart scheduled in ${delay}ms (attempt $attempt)")
        restartWait.markPending()
        restartScheduler.schedule(delay)
    }

    /**
     * Cancels every pending main-thread callback this service owns: the
     * delayed restart and the stable-listening timer. Called on stop and on
     * destroy so neither can touch a service that is going away.
     */
    private fun cancelRestart() {
        restartScheduler.cancel()
        restartWait.clear()
        idleResume.cancel()
        stableSession = null
        stableTimer.cancel()
    }

    /**
     * A `startForeground` refusal inside the service still has to leave the
     * stopped notice and stop quietly: [ListenStop.foregroundDenied] is the
     * plan, and this is only its application. AOSP clears `fgRequired` at the
     * start of `setServiceForegroundInnerLocked` (before the permission or
     * background-policy check can throw), so catching the exception here
     * leaves no unpaid `startForegroundService` promise; `stopSelf()` is then
     * a normal stop, not a `ForegroundServiceDidNotStartInTimeException`.
     */
    private fun stopForegroundDenied() {
        foregroundListening = false
        ListenStop.apply(
            plan = ListenStop.foregroundDenied(),
            showNotice = ::postStoppedNotification,
            report = ::sendState,
            stop = { stopSelf() },
        )
    }

    /**
     * Pays the `startForegroundService` promise before stopping. The call is
     * deliberately inside try/catch: `setServiceForegroundInnerLocked` clears
     * `ServiceRecord.fgRequired` before it rejects the type, the permission or
     * the background start, so both a success and a throw settle the debt.
     * `stopForeground` afterwards removes the notification if it was posted.
     */
    private fun settleForegroundDebt() {
        try {
            startForeground(
                WakeTray.LISTENING_ID,
                listeningNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        } catch (e: RuntimeException) {
            Log.e(TAG, "startForeground refused while settling the debt", e)
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    /** The stable-listening callback; only clears the counter for its own session. */
    private fun onStableListening() {
        val active = stableSession
        stableSession = null
        if (active != null &&
            !serviceDestroyed &&
            active.running &&
            sessions.current() === active &&
            Settings.listeningRequested(this)
        ) {
            Settings.setRestartAttempt(this, 0)
            Log.i(
                TAG,
                "listening stable for ${ListenRestart.STABLE_LISTENING_MS}ms; restart counter cleared",
            )
        }
    }

    /**
     * The delayed restart ran but listening no longer applies (the user
     * pressed "No reanudar" or stopped it): with no detector, WebRTC or
     * delivery in course, the foreground service must not stay as a zombie.
     */
    private fun stopIfListeningNoLongerApplies(reason: String) {
        if (serviceDestroyed || Settings.listeningRequested(this)) return
        if (microphoneBusy()) return
        Log.i(TAG, "stopping the service: $reason")
        foregroundListening = false
        sendState(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun startListening() {
        // A new explicit start means the pending delayed restart is obsolete;
        // scheduling it again after this one would open a second detector.
        restartScheduler.cancel()
        restartWait.clear()
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            // The callers (app, boot, assistant) check the permission before
            // startForegroundService, as the foreground-service guide asks.
            // If it was revoked in between, the service still owes the
            // startForeground promise: settle it before stopping, or AOSP
            // brings the service down with an unpaid fgRequired and closes
            // the app with ForegroundServiceDidNotStartInTimeException.
            Log.e(TAG, "microphone permission missing; not starting")
            ListenStop.apply(
                plan = ListenStop.missingPermission(),
                showNotice = { runCatching { ListeningNotifications.permissionNeeded(this) } },
                report = ::sendState,
                stop = { stopSelf() },
                settleForegroundDebt = ::settleForegroundDebt,
            )
            return
        }
        try {
            startForeground(
                WakeTray.LISTENING_ID,
                listeningNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        } catch (e: RuntimeException) {
            Log.e(TAG, "microphone foreground service not allowed now", e)
            stopForegroundDenied()
            return
        }
        foregroundListening = true
        val detectorActive = sessions.current() != null
        val deliveryActive = activeWebRtcSession.get() != null
        if (microphoneBusy(detectorActive, deliveryActive)) {
            // Detector installed, or WebRTC owns the microphone, or a wake
            // word delivery is still handing it over. Never open a second
            // AudioRecord alongside any of them. If the only owner is a live
            // session still closing (possibly from a previous instance),
            // remember the request and reopen the microphone when this
            // instance sees the state reach IDLE.
            if (!detectorActive && !deliveryActive) {
                idleResume.defer()
                // startForeground already succeeded, so this start was
                // accepted: remember it too. Otherwise the deferred resume
                // would see no request and leave a foreground service with no
                // microphone.
                Settings.setListeningRequested(this, true)
                Log.i(TAG, "start deferred until the live session reaches IDLE")
            } else {
                idleResume.cancel()
            }
            Log.i(TAG, "start ignored: the microphone already has an owner")
            return
        }
        idleResume.cancel()
        // Only a start the platform accepted should come back after reboot.
        // A rejection leaves a previous request untouched so the assistant
        // service can retry, and does not create a new one.
        Settings.setListeningRequested(this, true)
        if (sessions.current() != null) return

        val activeDecision = WakeWordDecision(
            windowSize = Settings.windowSize(this),
            threshold = Settings.threshold(this),
        )
        val mic = MicResources.open(this, activeDecision)
        if (mic == null) {
            abortStart()
            return
        }

        val ring = PcmRingBuffer(PcmRingBuffer.capacityFor(PcmRingBuffer.RING_SECONDS))
        val newSession = Session(mic, activeDecision, ring)
        if (!sessions.tryInstall(newSession)) {
            // Another session won the slot; discard the resources we just built.
            newSession.running = false
            mic.release()
            return
        }
        // The microphone really opened: only now the previous "stopped"
        // notice is false. Clearing it before tryInstall left a window where
        // the boot receiver could post it again after the clear.
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .cancel(WakeTray.STOPPED_ID)
        sendState(true)
        val worker = Thread({ listenLoop(newSession) }, "wake-word")
        newSession.thread = worker
        try {
            worker.start()
        } catch (e: Throwable) {
            finishSession(newSession, e)
            return
        }
        Log.i(TAG, "listening threshold=${activeDecision.threshold}")
        // One session is open, but it must stay open for a while before the
        // restart counter clears: a service that dies seconds later keeps the
        // growing wait.
        stableSession = newSession
        stableTimer.schedule()
    }

    private fun abortStart() {
        foregroundListening = false
        postStoppedNotification()
        sendState(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /**
     * Reads the microphone until the session stops. [Session.engine] is
     * confined to this `wake-word` thread. Post any future [WakeWordEngine.reset]
     * onto this thread; the engine is not safe to reset while [WakeWordEngine.processPcm]
     * is running.
     */
    private fun listenLoop(active: Session) {
        val pcm = ByteArray(DETECTOR_READ_CHUNK_BYTES)
        val confirmPcm = if (active.mic.engine.confirmation != null) {
            ByteArray(WakeWordConfirmModel.WINDOW_BYTES)
        } else {
            null
        }
        val ring = active.capture
        var error: Throwable? = null
        try {
            active.mic.record.startRecording()
            if (active.mic.record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                error = IllegalStateException(
                    "AudioRecord did not start (state=${active.mic.record.recordingState})",
                )
            } else {
                while (active.running) {
                    val read = active.mic.record.read(pcm, 0, pcm.size)
                    if (read > 0) {
                        ring.append(pcm, 0, read)
                    }
                    if (!active.running) break
                    if (read <= 0) {
                        error = IllegalStateException("AudioRecord.read returned $read")
                        break
                    }
                    active.ambient?.offer(pcm, read)
                    val pending = active.clip
                    if (pending != null && pending.append(pcm, 0, read)) {
                        active.clip = null
                        recordings.submitClip(pending)
                    }
                    if (active.resetEngineRequested) {
                        active.resetEngineRequested = false
                        active.mic.engine.reset()
                    }
                    if (active.detectorSuppressedForLive) continue
                    val inferences = active.mic.engine.inferenceCount
                    val detection = active.mic.engine.processPcm(pcm, read)
                    if (active.mic.engine.inferenceCount != inferences) {
                        val ended = active.nearMiss.observe(
                            score = active.mic.engine.lastScore,
                            activated = detection != null,
                            nowElapsed = SystemClock.elapsedRealtime(),
                        )
                        if (ended != null) recordings.nearMiss(active, ended)
                    }
                    if (detection != null && confirmActivation(active, detection, confirmPcm)) {
                        try {
                            onDetected(active, detection)
                        } catch (e: Exception) {
                            Log.e(TAG, "deteccion fallida", e)
                            recoverFromDetectionFailure(active, e)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            error = e
        } finally {
            finishSession(active, error)
        }
    }

    /**
     * The single owner of session teardown. Runs on the audio thread for every
     * way [listenLoop] can end and never touches another session's objects.
     */
    private fun finishSession(active: Session, error: Throwable?) {
        active.running = false
        // A clip still collecting its 1 s post-roll is written with whatever it
        // has; the alternative is losing it on every stop during the post-roll.
        val pendingClip = active.clip
        active.clip = null
        if (pendingClip != null) recordings.submitClip(pendingClip)
        active.nearMiss.end(SystemClock.elapsedRealtime())?.let { recordings.nearMiss(active, it) }
        // Detach first so a restart can install a new session while this one
        // is still releasing its own objects.
        sessions.detach(active)
        val joining = recordings.detach(active)
        runCatching { active.mic.record.stop() }
        active.mic.release()
        if (joining != null) {
            runCatching {
                joining.get(DebugRecordings.AMBIENT_JOIN_MS + JOIN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            }
        }
        if (error != null) {
            Log.e(TAG, "audio loop stopped", error)
        }
        if (active.stoppedForHandover) {
            // El servicio en primer plano sigue activo para la sesion WebRTC;
            // al cerrarse la sesion, WakeWordService reanuda la escucha.
            return
        }
        // Only tear down the foreground service if nothing newer replaced us
        // while the slow cleanup was running. The check and the teardown run
        // under the coordinator lock so a concurrent start cannot slip in
        // between them.
        sessions.runIfQuiescent {
            if (error != null) {
                foregroundListening = false
                postStoppedNotification()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            sendState(false)
        }
    }

    /**
     * Puntúa los 2 s anteriores con la confirmación opcional. Un rechazo no
     * suena, no cuenta ni abre sesión; además anula el refractario para que
     * una frase verdadera inmediata no se pierda. Un fallo al puntuar acepta.
     */
    private fun confirmActivation(active: Session, detection: Float, buffer: ByteArray?): Boolean {
        val confirmation = active.mic.engine.confirmation ?: return true
        val scratch = buffer ?: ByteArray(WakeWordConfirmModel.WINDOW_BYTES)
        val length = active.capture.copyTailPcm(WakeWordConfirmModel.WINDOW_BYTES, scratch)
        val window = if (length == scratch.size) scratch else scratch.copyOf(length)
        val confirmScore = try {
            confirmation.score(window)
        } catch (e: Exception) {
            Log.e(TAG, "confirmation failed; accepting detection score=$detection", e)
            return true
        } ?: return true
        if (confirmation.accepts(confirmScore)) return true
        Log.i(TAG, "activation rejected score=$detection confirm=$confirmScore")
        active.decision.onRejected()
        recordings.rejected(active, detection, confirmScore)
        return false
    }

    private fun onDetected(active: Session, score: Float) {
        active.detectionSessionOpen = false
        active.detectionFailedBroadcast = false
        active.detectionNackPlayed = false
        Log.i(TAG, "detected score=$score")
        // «Oye Jarvis» calla el aviso que esté sonando y lo marca visto; la
        // conversación sigue normal aunque el aviso no exista.
        reminderWiring.onWakeWordDetected()
        recordings.startClip(active, score)
        val count = Settings.incrementCount(this)
        sendBroadcast(
            Intent(ACTION_DETECTED)
                .setPackage(packageName)
                .putExtra(EXTRA_SCORE, score)
                .putExtra(EXTRA_COUNT, count),
        )
        // Una sola lectura: estado y registro concuerdan aunque otro hilo
        // revoque el registro o el Keystore falle justo después.
        val enrollmentSnapshot = CoreLink.enrollmentSnapshot(this)
        val enrollmentState = enrollmentSnapshot.state
        val decision = decideLiveRoute(
            state = enrollmentState,
            debugBuild = BuildConfig.DEBUG,
            stubSettingEnabled = Settings.webrtcStubEnabled(this),
        )
        val enrollment = enrollmentSnapshot.enrollment
        val triggerConfig = WakeWordLiveTrigger.TriggerConfig(
            enabled = Settings.webrtcStubEnabled(this),
            stubUrl = Settings.webrtcStubUrl(this),
            route = decision.route,
        )
        val outcome = liveTrigger.onWakeWordDetected(
            config = triggerConfig,
            ring = active.capture,
            score = score,
        ) { stubUrl, frameSource ->
            launchWebRtcSession(active, decision.route, enrollment, stubUrl, frameSource)
        }
        active.detectionSessionOpen = outcome.keepsConversationOpen()
        when (outcome) {
            WakeWordLiveTrigger.Outcome.MissingEnrollment -> {
                Log.w(
                    TAG,
                    "deteccion sin registro utilizable de Core (${enrollmentState.name.lowercase()}): " +
                        "no se abre sesion; suena NACK y hay que registrar la tablet",
                )
                sendLiveState(
                    LiveSessionStateMachine.State.FAILED.name,
                    getString(R.string.core_missing_notice),
                )
                active.detectionFailedBroadcast = true
            }
            WakeWordLiveTrigger.Outcome.IgnoredAlreadyActive -> {
                Log.i(TAG, "deteccion ignorada para WebRTC: sesion ya activa")
            }
            is WakeWordLiveTrigger.Outcome.RejectedConfig -> {
                Log.w(TAG, "disparo WebRTC rechazado: ${outcome.reason}")
                sendLiveState(LiveSessionStateMachine.State.FAILED.name, outcome.reason)
                active.detectionFailedBroadcast = true
            }
            is WakeWordLiveTrigger.Outcome.Started -> {
                // En depuracion suena el acuse (ver detectionSound): el dueño
                // necesita saber que Tsukumo lo oyo mientras la conexion tarda.
                val target = outcome.stubUrl.ifEmpty { "core" }
                Log.i(TAG, "sesion WebRTC iniciada en el disparo contra $target")
            }
        }
        // Sin sesión abierta no queda conversación: se limpia la marca para
        // que las alarmas no sigan bajitas ni se difieran.
        reminderWiring.onConversationOutcome(outcome.keepsConversationOpen())
        when (detectionSound(outcome, startedAck = BuildConfig.DEBUG)) {
            DetectionSound.ACK -> runCatching { active.mic.tone?.play() }
            DetectionSound.NACK -> {
                active.detectionNackPlayed = true
                playNotificationNack()
            }
            DetectionSound.SILENT -> Unit
        }
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val detectedText = getString(R.string.notification_detections, count)
        lastListeningText = detectedText
        manager.notify(
            WakeTray.LISTENING_ID,
            listeningNotification(detectedText, enrollmentSnapshot),
        )
    }

    private fun recoverFromDetectionFailure(active: Session, error: Exception) {
        if (!active.running || active.stoppedForHandover) return
        if (active.detectionSessionOpen || active.detectorSuppressedForLive) return
        if (ListeningStatus.isLiveSessionActive) return
        if (!active.detectionFailedBroadcast) {
            try {
                sendLiveState(
                    LiveSessionStateMachine.State.FAILED.name,
                    error.message ?: "deteccion fallida",
                )
            } catch (e: Exception) {
                Log.e(TAG, "no se pudo difundir el fallo de deteccion", e)
            }
        }
        try {
            reminderWiring.onConversationOutcome(false)
        } catch (e: Exception) {
            Log.w(TAG, "no se pudo limpiar la conversacion tras fallo de deteccion", e)
        }
        if (!active.detectionNackPlayed) {
            active.detectionNackPlayed = true
            try {
                playNotificationNack()
            } catch (e: Exception) {
                Log.e(TAG, "no se pudo sonar el NACK tras fallo de deteccion", e)
            }
        }
    }

    /**
     * Pitido de error si el disparo se rechaza. El acuse no sirve aquí: es
     * sonificación de asistente, y el detector sigue leyendo. El hilo aparte
     * deja esa lectura libre mientras suena.
     */
    private fun playNotificationNack() {
        Thread({
            runCatching { ErrorTone.play() }
        }, "nack").start()
    }

    private fun launchWebRtcSession(
        active: Session,
        route: LiveSignalingRoute,
        enrollment: StoredEnrollment?,
        stubUrl: String,
        frameSource: PcmRingFrameSource,
    ) {
        active.detectorSuppressedForLive = true
        var nearMissOpened = false
        var session: LiveWebRtcSession? = null
        try {
            // Al abrir una conversación el episodio en curso se descarta y no se
            // graba nada hasta cuatro segundos después de que la sesión cierre.
            val voice = Settings.coreVoice(this)
            val idioma = idiomaVoz(voice.idioma)
            val signaling = when (route) {
                LiveSignalingRoute.LOCAL -> {
                    // Sin sesion no hay nadie que libere: el detector sigue con el
                    // mismo anillo y debe volver a sobrescribir.
                    active.nearMiss.resetEpisode()
                    liveTrigger.onSessionFinished(frameSource)
                    return
                }
                LiveSignalingRoute.STUB -> StubSignalingClient(stubUrl, texto = textoPantalla())
                LiveSignalingRoute.CORE -> {
                    val loaded = enrollment ?: error("sin enrolamiento")
                    CoreSignalingClient(
                        base = loaded.baseUrl,
                        pin = loaded.pin,
                        token = loaded.token,
                        clientVersion = BuildConfig.VERSION_NAME,
                        liveProvider = voice.provider,
                        onVoice = { Settings.setCoreVoice(applicationContext, it) },
                        onUnauthorized = { rejected -> CoreLink.markRevoked(this, rejected) },
                        idioma = idioma,
                        quotaText = { quotaMessage(textoPantalla()) },
                    )
                }
            }
            active.nearMiss.onSessionOpened()
            nearMissOpened = true
            val created = LiveWebRtcSession(
                context = applicationContext,
                config = LiveWebRtcSession.Config(
                    includeVideoTransceiver = LiveDialects.includeVideoForProvider(voice.dialect),
                    liveProvider = voice.provider,
                    liveDialect = voice.dialect,
                    idioma = idioma,
                    detectorReadChunkBytes = DETECTOR_READ_CHUNK_BYTES,
                    liveDurationMs = if (route == LiveSignalingRoute.CORE) {
                        null
                    } else {
                        LiveWebRtcSession.DEFAULT_STUB_LIVE_DURATION_MS
                    },
                    playResponseAudio = true,
                    sessionOrigin = SessionOrigin.WAKE_WORD,
                ),
                frameSource = frameSource,
                signalingClient = signaling,
                stateMachine = liveStateMachine,
                onStopDetector = { stopDetectorForHandover(active) },
                onStatus = { msg -> Log.i(TAG, "webrtc: $msg") },
            )
            session = created
            activeWebRtcSession.set(created)
            Thread({
                val result = try {
                    created.run()
                } finally {
                    activeWebRtcSession.compareAndSet(created, null)
                    // Termine bien, falle o lance: el detector sigue con este
                    // anillo y debe poder volver a sobrescribir.
                    liveTrigger.onSessionFinished(frameSource)
                }
                onWebRtcSessionFinished(active, result)
            }, "webrtc-session").start()
        } catch (e: Exception) {
            active.detectorSuppressedForLive = false
            if (nearMissOpened) {
                active.nearMiss.onSessionClosed(SystemClock.elapsedRealtime())
            }
            session?.let { activeWebRtcSession.compareAndSet(it, null) }
            active.resetEngineRequested = true
            // stateMachine.fail emite el FAILED de este lanzamiento.
            active.detectionFailedBroadcast = true
            throw e
        }
    }

    /**
     * `HandoverFeeder.finish` toma el mismo lock que `beginHandover`, y ese
     * camino hace join del detector hasta [HANDOVER_JOIN_TIMEOUT_MS]. Llamarlo
     * desde el hilo principal (STOP, CLOSE_LIVE, onDestroy) lo congelaria.
     */
    private fun closeWebRtcSessionOffMain(session: LiveWebRtcSession, reason: String) {
        Thread({ session.close(reason) }, "webrtc-close").start()
    }

    /**
     * Detiene el `AudioRecord` del detector antes de habilitar `VOICE_COMMUNICATION`
     * en WebRTC, manteniendo el servicio en primer plano activo.
     */
    private fun stopDetectorForHandover(active: Session) {
        active.stoppedForHandover = true
        active.running = false
        sessions.detach(active)
        runCatching { active.mic.record.stop() }
        val worker = active.thread
        if (worker != null && worker !== Thread.currentThread()) {
            runCatching { worker.join(HANDOVER_JOIN_TIMEOUT_MS) }
            if (worker.isAlive) {
                Log.w(TAG, "hilo del detector aun cerrando tras traspaso")
            }
        }
    }

    private fun onWebRtcSessionFinished(
        active: Session,
        result: LiveWebRtcSession.SessionResult,
    ) {
        // El anillo todavía tiene lo dicho durante el intento: no se guarda un
        // clip hasta que cuatro segundos de audio nuevo lo hayan sobrescrito.
        active.nearMiss.onSessionClosed(SystemClock.elapsedRealtime())
        if (LiveSessionFinish.playsErrorTone(result.ok, serviceDestroyed)) {
            runCatching { ErrorTone.play() }
        }
        val restoreDetector = LiveSessionFinish.restoresDetector(
            detectorStopped = result.detectorStopped,
            stoppedForHandover = active.stoppedForHandover,
            listeningRequested = Settings.listeningRequested(this),
            serviceDestroyed = serviceDestroyed,
        )
        if (!restoreDetector) {
            if (serviceDestroyed || !Settings.listeningRequested(this)) {
                if (sessions.isQuiescent()) {
                    sendState(false)
                }
            } else {
                active.resetEngineRequested = true
                active.detectorSuppressedForLive = false
            }
            return
        }
        Log.i(TAG, "sesion WebRTC terminada; restaurando detector de palabra clave")
        mainHandler.post {
            if (!serviceDestroyed && Settings.listeningRequested(this)) {
                startListening()
            }
        }
    }

    internal fun onLiveStateChanged(transition: LiveSessionStateMachine.Transition) {
        // Un aviso atrasado no se difunde ni cierra la conversación más nueva.
        if (!ListeningStatus.recordLiveState(transition)) return
        try {
            sendLiveState(transition.to.name, transition.detail)
        } catch (e: Exception) {
            Log.e(TAG, "no se pudo difundir el estado live ${transition.to.name}", e)
        }
        if (transition.to == LiveSessionStateMachine.State.IDLE) {
            // Notify every instance still registered: the session that reached
            // IDLE may belong to a destroyed instance, while the live start
            // was deferred in a newer one.
            try {
                notifyLiveIdle()
            } catch (e: Exception) {
                Log.e(TAG, "no se pudo avisar el paso a IDLE", e)
            }
            try {
                reminderWiring.onConversationEnded()
            } catch (e: Exception) {
                Log.e(TAG, "no se pudo cerrar la conversacion al pasar a IDLE", e)
            }
        }
    }

    /**
     * The live session reached IDLE in the process. If this instance deferred
     * a start only because that session still owned the microphone, open it
     * now, provided the request still applies and nobody else took it.
     */
    private fun resumeAfterLiveIdle() {
        val pending = idleResume.consume()
        when (IdleResumeAction.afterIdle(
            pending = pending,
            serviceDestroyed = serviceDestroyed,
            listeningRequested = Settings.listeningRequested(this),
            otherOwnerActive = microphoneBusy(),
        )) {
            IdleResumeAction.Result.NOTHING,
            IdleResumeAction.Result.WAIT,
            -> return
            IdleResumeAction.Result.STOP ->
                stopIfListeningNoLongerApplies("escucha cancelada antes de IDLE")
            IdleResumeAction.Result.RESUME -> {
                Log.i(TAG, "live session idle; resuming the deferred start")
                startListening()
            }
        }
    }

    private fun sendLiveState(state: String, detail: String?) {
        sendBroadcast(
            Intent(ACTION_LIVE_STATE)
                .setPackage(packageName)
                .putExtra(EXTRA_LIVE_STATE, state)
                .putExtra(EXTRA_LIVE_DETAIL, detail),
        )
    }

    private fun stopListening() {
        // A stop also means no delayed restart or stable-reset timer may run.
        foregroundListening = false
        cancelRestart()
        // Detach before waiting so a new start can proceed even if the audio
        // thread does not finish within the join timeout.
        val active = sessions.stop() ?: return
        active.running = false
        // stop() unblocks read(); without it the audio thread would keep the
        // main thread waiting for up to one read (and here, up to a join).
        runCatching { active.mic.record.stop() }
        val worker = active.thread
        if (worker != null && worker !== Thread.currentThread()) {
            worker.join(JOIN_TIMEOUT_MS)
            if (worker.isAlive) {
                Log.w(TAG, "audio thread still finishing; it owns the cleanup")
            }
        }
    }

    override fun onDestroy() {
        serviceDestroyed = true
        reminderWiring.onServiceDestroyed()
        recordings.stopPruning()
        removeLiveIdleListener(liveIdleListener)
        idleResume.cancel()
        cancelRestart()
        activeWebRtcSession.getAndSet(null)?.let {
            closeWebRtcSessionOffMain(it, "servicio destruido")
        }
        recordings.unregister()
        // Stop listening (which stops and joins the ambient writer from
        // finishSession) before shutting the executors down, so a clip still
        // completing teardown is not rejected.
        stopListening()
        runCatching {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .cancel(WakeTray.LISTENING_ID)
        }
        CoreLink.removeListener(corePhaseListener)
        CoreLink.removeLiveEventListener(liveEventListener)
        runCatching { CoreLink.release() }
        recordings.close()
        Settings.prefs(this).unregisterOnSharedPreferenceChangeListener(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onSharedPreferenceChanged(prefs: SharedPreferences?, key: String?) {
        if (key == Settings.KEY_THRESHOLD) {
            val value = Settings.threshold(this)
            sessions.current()?.decision?.updateThreshold(value)
            Log.i(TAG, "threshold now $value")
        }
        if (key == Settings.KEY_RECORDING_ENABLED) recordings.onSwitchChanged()
    }

    private fun sendState(running: Boolean) {
        sendBroadcast(
            Intent(ACTION_STATE)
                .setPackage(packageName)
                .putExtra(EXTRA_RUNNING, running),
        )
    }

    private fun listeningNotification(
        extraText: String? = null,
        snapshot: EnrollmentSnapshot? = null,
    ): Notification = ListeningNotifications.listening(this, extraText, coreWarningText(snapshot))

    /**
     * Aviso visible sin esperar una detección: si la tablet perdió su registro
     * y no hay otra ruta, la notificación permanente lo dice y desaparece al
     * registrar de nuevo.
     */
    private fun coreWarningText(snapshot: EnrollmentSnapshot? = null): String? {
        val needs = coreNeedsEnrollment(
            snapshot?.state ?: CoreLink.enrollmentState(this),
            debugBuild = BuildConfig.DEBUG,
            stubSettingEnabled = Settings.webrtcStubEnabled(this),
        )
        return if (needs) getString(R.string.core_missing_notice) else null
    }

    private fun refreshListeningNotification(snapshot: EnrollmentSnapshot? = null) {
        // A refresh queued on the main thread may run after onDestroy. Publishing
        // then would resurrect the permanent notification of a destroyed service
        // (isRunning also counts a live session, not only this instance).
        if (!shouldRefreshListeningNotification(serviceDestroyed, foregroundListening)) return
        runCatching {
            val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(WakeTray.LISTENING_ID, listeningNotification(lastListeningText, snapshot))
            // Entre la comprobación y el notify el servicio puede haberse
            // detenido: si pasó, retira lo que se acaba de publicar.
            if (!shouldRefreshListeningNotification(serviceDestroyed, foregroundListening)) {
                manager.cancel(WakeTray.LISTENING_ID)
            }
        }
    }

    /**
     * A normal, dismissible notification for the case where the microphone
     * foreground service may not be started from the background or stopped
     * because of an audio error.
     */
    private fun postStoppedNotification() {
        ListeningNotifications.stopped(this)
    }

    companion object {
        private val sessions = SessionCoordinator<Session>()

        /**
         * Listeners are bound to a service instance and only post work; the
         * static live state may change on a WebRTC thread of another instance.
         */
        private val liveIdleListeners = CopyOnWriteArrayList<() -> Unit>()

        private fun addLiveIdleListener(listener: () -> Unit) {
            liveIdleListeners.add(listener)
        }

        private fun removeLiveIdleListener(listener: () -> Unit) {
            liveIdleListeners.remove(listener)
        }

        private fun notifyLiveIdle() {
            liveIdleListeners.forEach { listener -> runCatching(listener) }
        }

        private val restartWait = ListeningStatus.restartWait

        init {
            ListeningStatus.detectorRunning = sessions::isRunning
        }

        const val TAG = "WakeWord"
        const val ACTION_STOP = "app.tsukumo.live.STOP"
        const val ACTION_CLOSE_LIVE = "app.tsukumo.live.CLOSE_LIVE"
        const val ACTION_NOTICE_TAP = "app.tsukumo.live.NOTICE_TAP"
        const val ACTION_DETECTED = "app.tsukumo.live.DETECTED"
        const val ACTION_STATE = "app.tsukumo.live.STATE"
        const val ACTION_LIVE_STATE = "app.tsukumo.live.LIVE_STATE"
        const val ACTION_DUMP_AUDIO = "app.tsukumo.live.DUMP_AUDIO"
        const val ACTION_START_CAPTURE = "app.tsukumo.live.START_CAPTURE"
        const val ACTION_STOP_CAPTURE = "app.tsukumo.live.STOP_CAPTURE"
        const val EXTRA_SCORE = "score"
        const val EXTRA_COUNT = "count"
        const val EXTRA_RUNNING = "running"
        const val EXTRA_MINUTES = "minutes"
        const val EXTRA_LIVE_STATE = "live_state"
        const val EXTRA_LIVE_DETAIL = "live_detail"
        private const val DETECTOR_READ_CHUNK_BYTES = AudioFramer.CHUNK_BYTES * 8
        private const val JOIN_TIMEOUT_MS = 500L
        private const val HANDOVER_JOIN_TIMEOUT_MS = 1000L

        /**
         * Starts the microphone service. The runtime permission is checked
         * here, before `startForegroundService`: the official guide asks to
         * verify it before promoting a service to the foreground, and a
         * `startForegroundService` call without permission would otherwise
         * end in `ForegroundServiceDidNotStartInTimeException`. Without the
         * permission nothing starts and the notice opens the app, the only
         * place that can grant it.
         */
        fun start(context: Context): ListenStart {
            if (!hasMicPermission(context)) {
                Log.e(TAG, "microphone permission missing; the service is not started")
                runCatching { ListeningNotifications.permissionNeeded(context) }
                return ListenStart.MIC_MISSING
            }
            return try {
                context.startForegroundService(Intent(context, WakeWordService::class.java))
                ListenStart.STARTED
            } catch (error: RuntimeException) {
                Log.e(TAG, "the system refused to start the service", error)
                ListenStart.DENIED
            }
        }

        private fun hasMicPermission(context: Context): Boolean =
            context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED

        fun stop(context: Context) {
            context.startService(
                Intent(context, WakeWordService::class.java).setAction(ACTION_STOP),
            )
        }

        fun closeLiveSession(context: Context) {
            context.startService(
                Intent(context, WakeWordService::class.java).setAction(ACTION_CLOSE_LIVE),
            )
        }
    }
}
