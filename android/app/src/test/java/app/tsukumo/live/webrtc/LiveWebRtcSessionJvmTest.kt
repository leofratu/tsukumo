package app.tsukumo.live.webrtc

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.PowerManager
import android.os.SystemClock
import app.tsukumo.live.BuildConfig
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.core.JsonMini
import app.tsukumo.live.webrtc.dialect.LiveDialects
import app.tsukumo.live.webrtc.idioma.IDIOMA_VOZ_ES
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyString
import org.mockito.MockedStatic
import org.mockito.Mockito
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStatsCollectorCallback
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class LiveWebRtcSessionJvmTest {
    internal class MemoryPrefs(initial: Map<String, Any?> = emptyMap()) : SharedPreferences {
        val values = LinkedHashMap<String, Any?>(initial)
        var commitResult = true
        var throwOnRead: String? = null
        var appliedTrueOnlyOnce = false
        var appliedReads = 0
        val commits = CopyOnWriteArrayList<String>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(values)
        override fun getString(key: String, defValue: String?): String? =
            if (values.containsKey(key)) values[key] as? String ?: defValue else defValue
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            if (values.containsKey(key)) {
                @Suppress("UNCHECKED_CAST")
                values[key] as? MutableSet<String> ?: defValues
            } else {
                defValues
            }
        override fun getInt(key: String, defValue: Int): Int =
            if (values.containsKey(key)) values[key] as? Int ?: defValue else defValue
        override fun getLong(key: String, defValue: Long): Long =
            if (values.containsKey(key)) values[key] as? Long ?: defValue else defValue
        override fun getFloat(key: String, defValue: Float): Float =
            if (values.containsKey(key)) values[key] as? Float ?: defValue else defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean {
            if (key == throwOnRead) throw IllegalStateException("prefs")
            if (key == Settings.KEY_CALL_VOLUME_APPLIED_ONCE && appliedTrueOnlyOnce) {
                appliedReads++
                return appliedReads == 1
            }
            return if (values.containsKey(key)) values[key] as? Boolean ?: defValue else defValue
        }
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removed = LinkedHashSet<String>()
            private var cleared = false
            override fun putString(key: String, value: String?): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor =
                apply { pending[key] = values }
            override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { pending[key] = value }
            override fun remove(key: String): SharedPreferences.Editor = apply { removed.add(key) }
            override fun clear(): SharedPreferences.Editor = apply { cleared = true }
            override fun commit(): Boolean {
                commits += pending.keys.joinToString(",")
                if (cleared) values.clear()
                removed.forEach { values.remove(it) }
                values.putAll(pending)
                return commitResult
            }
            override fun apply() {
                commit()
            }
        }
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
    }

    internal class FakeChannel(
        label: String = "events",
        @Volatile var currentState: State = State.CONNECTING,
    ) : DataChannel(0L) {
        private val channelLabel = label
        val sent = CopyOnWriteArrayList<String>()
        val closes = AtomicLong(0)
        val disposes = AtomicLong(0)
        val unregisters = AtomicLong(0)
        @Volatile var observer: DataChannel.Observer? = null
        @Volatile var sendResult = true
        @Volatile var sendError: Throwable? = null
        @Volatile var closeError: Throwable? = null
        @Volatile var disposeError: Throwable? = null
        @Volatile var registerError: Throwable? = null
        @Volatile var unregisterError: Throwable? = null
        @Volatile var stateError: Throwable? = null
        @Volatile var labelError: Throwable? = null
        @Volatile var onSend: ((String) -> Unit)? = null
        /** Aviso de cada liberación, antes de que falle si corresponde. */
        @Volatile var onRelease: (String) -> Unit = {}

        override fun label(): String {
            labelError?.let { throw it }
            return channelLabel
        }

        override fun state(): State {
            stateError?.let { throw it }
            return currentState
        }

        override fun registerObserver(observer: DataChannel.Observer?) {
            registerError?.let { throw it }
            this.observer = observer
        }

        override fun unregisterObserver() {
            unregisters.incrementAndGet()
            onRelease("unregisterObserver")
            unregisterError?.let { throw it }
        }

        override fun close() {
            closes.incrementAndGet()
            closeError?.let { throw it }
        }

        override fun dispose() {
            disposes.incrementAndGet()
            onRelease("dispose")
            disposeError?.let { throw it }
        }

        override fun send(buffer: DataChannel.Buffer): Boolean {
            val bytes = ByteArray(buffer.data.remaining())
            buffer.data.get(bytes)
            sent += String(bytes, StandardCharsets.UTF_8)
            onSend?.invoke(sent.last())
            sendError?.let { throw it }
            return sendResult
        }

        fun deliver(text: String) {
            val buffer = DataChannel.Buffer(ByteBuffer.wrap(text.toByteArray()), false)
            observer?.onMessage(buffer)
        }

        fun signalState(state: State) {
            currentState = state
            observer?.onStateChange()
        }
    }

    internal class FakeSignaling(
        var usesCore: Boolean = false,
        var maxSeconds: Int? = 30,
        var provider: String? = "gemini",
        var dialect: String? = null,
        var renewable: Boolean = false,
        var sessionId: String = "live_test",
        var exchangeError: Throwable? = null,
        var closeError: Throwable? = null,
        var complete: (String, JSONObject?) -> JSONObject? = { _, _ -> null },
        var completeError: Throwable? = null,
        var renew: () -> RenewOutcome = { RenewOutcome.Unsupported },
        var tool: () -> LiveToolOutcome = {
            LiveToolOutcome(isError = false, result = """{"ok":true}""", httpStatus = 200)
        },
    ) : SdpSignalingClient {
        override val usesCoreCap: Boolean get() = usesCore
        val exchanges = CopyOnWriteArrayList<String>()
        val closedIds = CopyOnWriteArrayList<String>()
        val completedIds = CopyOnWriteArrayList<String>()
        val tools = CopyOnWriteArrayList<String>()
        val voices = CopyOnWriteArrayList<Boolean?>()
        var exchangeBlock: (() -> Unit)? = null
        var onClose: () -> Unit = {}
        var holdExchange: CountDownLatch? = null
        val exchangeEntered = CountDownLatch(1)

        override fun exchangeOffer(offerSdp: String, metadata: OfferMetadata): OfferExchangeResult {
            exchanges += offerSdp
            exchangeEntered.countDown()
            holdExchange?.await(5, TimeUnit.SECONDS)
            exchangeBlock?.invoke()
            exchangeError?.let { throw it }
            return OfferExchangeResult(
                sessionId = sessionId,
                answerSdp = answerSdp(),
                maxSeconds = maxSeconds,
                provider = provider,
                renewable = renewable,
                dialect = dialect,
            )
        }

        override fun closeLiveSession(sessionId: String) {
            closedIds += sessionId
            onClose()
            closeError?.let { throw it }
        }

        override fun renewSession(sessionId: String): RenewOutcome = renew()

        override fun submitTool(
            sessionId: String,
            callId: String,
            name: String,
            argumentsJson: String,
            userSpoke: Boolean?,
        ): LiveToolOutcome {
            voices += userSpoke
            tools += "$sessionId|$callId|$name|$argumentsJson"
            return tool()
        }

        override fun completeSession(sessionId: String, feederStats: JSONObject?): JSONObject? {
            completedIds += sessionId
            completeError?.let { throw it }
            return complete(sessionId, feederStats)
        }

        private fun answerSdp(): String = "v=0\r\ns=-\r\n"
    }

    internal class TestRingSource : HandoverFeeder.RingFrameSource {
        private val loud = ByteArray(3200) { i -> if (i % 2 == 0) 0x10 else 0x27 }
        private val quiet = ByteArray(3200) { i -> if (i % 2 == 0) 0x10 else 0x00 }

        override val capacityBytes: Int = 3200
        override val referencePcm: ByteArray get() = loud
        override val noiseFloorPcm: ByteArray get() = quiet
        override fun bufferedBytes(): Int = 0
        override fun overrunBytes(): Long = 0L
        override fun dropOldest(bytes: Int): Int = 0
        override fun poll(dest: ByteArray): Boolean = false
        override fun pollUpTo(dest: ByteArray, maxBytes: Int): Int = 0
    }

    internal inner class Rig(
        val config: LiveWebRtcSession.Config = baseConfig(),
        val signaling: FakeSignaling = FakeSignaling(),
        val usesCore: Boolean = signaling.usesCore,
        val provider: String = config.liveProvider,
    ) {
        val clock = AtomicLong(10_000L)
        val prefs = MemoryPrefs(
            mapOf(
                Settings.KEY_DEVICE_PROTECTED_MIGRATED to true,
                Settings.KEY_CALL_VOLUME_APPLIED_ONCE to true,
            ),
        )
        val tempDir: File = Files.createTempDirectory("session-jvm").toFile()
        val audio = Mockito.mock(AudioManager::class.java)
        val wakeLock = Mockito.mock(PowerManager.WakeLock::class.java)
        val power = Mockito.mock(PowerManager::class.java)
        val context = Mockito.mock(Context::class.java)
        val adm = Mockito.mock(JavaAudioDeviceModule::class.java)
        val factory = Mockito.mock(PeerConnectionFactory::class.java)
        val factoryBuilder = Mockito.mock(PeerConnectionFactory.Builder::class.java)
        val admBuilder = Mockito.mock(JavaAudioDeviceModule.Builder::class.java)
        val initBuilder = Mockito.mock(PeerConnectionFactory.InitializationOptions.Builder::class.java)
        val pc = Mockito.mock(PeerConnection::class.java)
        val audioSource = Mockito.mock(AudioSource::class.java)
        val audioTrack = Mockito.mock(AudioTrack::class.java)
        val audioTransceiver = Mockito.mock(RtpTransceiver::class.java)
        val videoTransceiver = Mockito.mock(RtpTransceiver::class.java)
        val sender = Mockito.mock(RtpSender::class.java)
        val clientChannel = FakeChannel(label = if (usesCore) LiveDialects.profile(usesCoreCap = true, provider = provider).clientChannel else "oai-events")
        var serverChannel: FakeChannel? = null
        val observerRef = AtomicReference<PeerConnection.Observer?>()
        val bufferCallback = AtomicReference<JavaAudioDeviceModule.AudioBufferCallback?>()
        val recordCallback = AtomicReference<JavaAudioDeviceModule.AudioRecordErrorCallback?>()
        var hwAecSupported = true
        var hwNsSupported = true
        var wakeLockError: Throwable? = null
        var closeDuringWakeLock = false
        var useDefaultStatus = false
        var closeDuringAdm = false
        var closeOnLocalDesc = false
        var offerNullSuccess = false
        var offerNeverAnswers = false
        var closeOnSetTrack = false
        var clockStartMs: Long? = null
        var schedulerClockMs: AtomicLong? = null
        val wakeLockRequests = AtomicLong(0)
        var offerSdp = validOffer(includeVideo = config.includeVideoTransceiver)
        var localOfferSdp = offerSdp
        var secondOfferSdp: String? = null
        var answerSdp = "v=0\r\ns=-\r\n"
        var connectedOnRemote = true
        var connectState: PeerConnection.IceConnectionState = PeerConnection.IceConnectionState.CONNECTED
        var createPcThrows: Throwable? = null
        var createPcReturnsNull = false
        var createFactoryThrows: Throwable? = null
        var createFactoryReturnsNull = false
        var createAdmThrows: Throwable? = null
        var createAdmReturnsNull = false
        var offerFailures = 0
        var offerFailureMessage: String? = "createOffer fallo"
        var offerFailureNullMessage = false
        var offerBlocks = false
        val offerEntered = CountDownLatch(1)
        val offerRelease = CountDownLatch(1)
        var setLocalFailureMessage: String? = null
        var setLocalFailureNullMessage = false
        var setLocalNeverAnswers = false
        var setRemoteFailureMessage: String? = null
        var setRemoteFailureNullMessage = false
        var setRemoteNeverAnswers = false
        var holdRemote: CountDownLatch? = null
        var remoteConnectAction: ((PeerConnection.Observer) -> Unit)? = null
        var setTrackResult = true
        val trackSet = CountDownLatch(1)
        var statsBehavior: (RTCStatsCollectorCallback) -> Unit = { callback ->
            callback.onStatsDelivered(emptyStats())
        }
        var focusGranted = true
        /** Si no es null, registra cada JSONObject que crea el hilo de la sesion. */
        var jsonBuilt: CopyOnWriteArrayList<Pair<JSONObject, List<Any?>>>? = null
        var requestFocusThrows: Throwable? = null
        val states = CopyOnWriteArrayList<LiveSessionStateMachine.State>()
        val statuses = CopyOnWriteArrayList<String>()
        var machine: LiveSessionStateMachine? = null
        var session: LiveWebRtcSession? = null
        var done = CountDownLatch(1)
        val result = AtomicReference<LiveWebRtcSession.SessionResult?>()
        val launchError = AtomicReference<Throwable?>()
        val threadRef = AtomicReference<Thread?>()
        val offerCount = AtomicLong(0)
        val steps = CopyOnWriteArrayList<String>()
        var onTransition: (LiveSessionStateMachine.Transition) -> Unit = {}
        var onStopDetector: () -> Unit = {}
        /** Simulaciones extra del hilo de la sesión; se cierran al terminar `run()`. */
        var sessionThreadMocks: () -> List<AutoCloseable> = { emptyList() }

        fun setup() {
            Mockito.`when`(context.applicationContext).thenReturn(context)
            Mockito.`when`(context.isDeviceProtectedStorage).thenReturn(true)
            responderTextosDeSesion(context)
            Mockito.`when`(context.filesDir).thenReturn(tempDir)
            Mockito.`when`(context.getSharedPreferences(Settings.PREFS, Context.MODE_PRIVATE))
                .thenReturn(prefs)
            Mockito.`when`(context.getSystemService(Context.AUDIO_SERVICE)).thenReturn(audio)
            Mockito.`when`(context.getSystemService(Context.POWER_SERVICE)).thenReturn(power)
            Mockito.`when`(power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "webrtc:session"))
                .thenAnswer {
                    wakeLockError?.let { throw it }
                    wakeLockRequests.incrementAndGet()
                    if (closeDuringWakeLock) session?.close("cierre durante wakelock")
                    wakeLock
                }
            Mockito.`when`(wakeLock.isHeld).thenReturn(true)

            Mockito.`when`(audio.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)).thenReturn(15)
            Mockito.`when`(audio.getStreamVolume(AudioManager.STREAM_VOICE_CALL)).thenReturn(12)
            Mockito.`when`(audio.isVolumeFixed).thenReturn(false)
            Mockito.`when`(audio.requestAudioFocus(any(AudioFocusRequest::class.java)))
                .thenAnswer { if (focusGranted) AudioManager.AUDIOFOCUS_REQUEST_GRANTED else AudioManager.AUDIOFOCUS_REQUEST_FAILED }
            requestFocusThrows?.let { error ->
                Mockito.`when`(audio.requestAudioFocus(any(AudioFocusRequest::class.java))).thenThrow(error)
            }

            Mockito.`when`(sender.setTrack(any(AudioTrack::class.java), anyBoolean())).thenAnswer {
                if (closeOnSetTrack) session?.close("track")
                trackSet.countDown()
                setTrackResult
            }
            Mockito.`when`(audioTransceiver.sender).thenReturn(sender)
            Mockito.`when`(pc.createDataChannel(anyString(), any(DataChannel.Init::class.java)))
                .thenAnswer { steps += "channel"; clientChannel }
            Mockito.`when`(pc.addTransceiver(any(MediaStreamTrack.MediaType::class.java), any(RtpTransceiver.RtpTransceiverInit::class.java)))
                .thenAnswer { invocation ->
                    if (invocation.getArgument<MediaStreamTrack.MediaType>(0) == MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO) {
                        audioTransceiver
                    } else {
                        videoTransceiver
                    }
                }
            Mockito.`when`(pc.createOffer(any(SdpObserver::class.java), any(MediaConstraints::class.java)))
                .thenAnswer { invocation ->
                    steps += "offer"
                    val obs = invocation.getArgument<SdpObserver>(0)
                    val attempt = offerCount.incrementAndGet()
                    obs.onSetSuccess()
                    obs.onSetFailure("ignored")
                    if (offerNeverAnswers) return@thenAnswer null
                    if (offerNullSuccess) {
                        @Suppress("UNCHECKED_CAST")
                        obs.onCreateSuccess(null as SessionDescription)
                        return@thenAnswer null
                    }
                    if (offerBlocks) {
                        offerEntered.countDown()
                        offerRelease.await(5, TimeUnit.SECONDS)
                        obs.onCreateFailure("bloqueada")
                        return@thenAnswer null
                    }
                    if (attempt <= offerFailures) {
                        obs.onCreateFailure(if (offerFailureNullMessage) null else offerFailureMessage)
                    } else {
                        val sdp = if (attempt >= 2 && secondOfferSdp != null) secondOfferSdp!! else offerSdp
                        localOfferSdp = sdp
                        obs.onCreateSuccess(SessionDescription(SessionDescription.Type.OFFER, sdp))
                    }
                }
            Mockito.`when`(pc.setLocalDescription(any(SdpObserver::class.java), any(SessionDescription::class.java)))
                .thenAnswer { invocation ->
                    val obs = invocation.getArgument<SdpObserver>(0)
                    obs.onCreateSuccess(null)
                    obs.onCreateFailure("ignored")
                    val failure = setLocalFailureMessage
                    if (closeOnLocalDesc) session?.close("cierre durante local")
                    if (setLocalNeverAnswers) return@thenAnswer null
                    if (setLocalFailureNullMessage) {
                        obs.onSetFailure(null)
                    } else if (failure != null) {
                        obs.onSetFailure(failure)
                    } else {
                        obs.onSetSuccess()
                    }
                }
            Mockito.`when`(pc.localDescription).thenAnswer {
                SessionDescription(SessionDescription.Type.OFFER, localOfferSdp)
            }
            Mockito.`when`(pc.iceGatheringState()).thenReturn(PeerConnection.IceGatheringState.COMPLETE)
            Mockito.`when`(pc.setRemoteDescription(any(SdpObserver::class.java), any(SessionDescription::class.java)))
                .thenAnswer { invocation ->
                    val obs = invocation.getArgument<SdpObserver>(0)
                    obs.onCreateSuccess(null)
                    obs.onCreateFailure("ignored")
                    holdRemote?.await(5, TimeUnit.SECONDS)
                    if (setRemoteNeverAnswers) return@thenAnswer null
                    if (setRemoteFailureNullMessage) {
                        obs.onSetFailure(null)
                        return@thenAnswer null
                    }
                    val failure = setRemoteFailureMessage
                    if (failure != null) {
                        obs.onSetFailure(failure)
                        return@thenAnswer null
                    }
                    obs.onSetSuccess()
                    if (connectedOnRemote) {
                        val observer = observerRef.get()
                        if (observer != null) {
                            val action = remoteConnectAction
                            if (action != null) {
                                action(observer)
                            } else {
                                observer.onIceConnectionChange(connectState)
                            }
                        }
                    }
                }
            Mockito.doAnswer { invocation ->
                statsBehavior(invocation.getArgument(0))
            }.`when`(pc).getStats(any(RTCStatsCollectorCallback::class.java))

            Mockito.`when`(factoryBuilder.setAudioDeviceModule(any(JavaAudioDeviceModule::class.java)))
                .thenReturn(factoryBuilder)
            Mockito.`when`(factoryBuilder.setVideoEncoderFactory(any(org.webrtc.VideoEncoderFactory::class.java)))
                .thenReturn(factoryBuilder)
            Mockito.`when`(factoryBuilder.createPeerConnectionFactory()).thenAnswer {
                steps += "factory"
                createFactoryThrows?.let { throw it }
                if (createFactoryReturnsNull) null else factory
            }
            Mockito.`when`(admBuilder.setInputSampleRate(anyInt())).thenReturn(admBuilder)
            Mockito.`when`(admBuilder.setOutputSampleRate(anyInt())).thenReturn(admBuilder)
            Mockito.`when`(admBuilder.setAudioSource(anyInt())).thenReturn(admBuilder)
            Mockito.`when`(admBuilder.setUseHardwareAcousticEchoCanceler(anyBoolean())).thenReturn(admBuilder)
            Mockito.`when`(admBuilder.setUseHardwareNoiseSuppressor(anyBoolean())).thenReturn(admBuilder)
            Mockito.`when`(admBuilder.setAudioBufferCallback(any(JavaAudioDeviceModule.AudioBufferCallback::class.java)))
                .thenAnswer { inv ->
                    bufferCallback.set(inv.getArgument(0))
                    admBuilder
                }
            Mockito.`when`(admBuilder.setAudioRecordErrorCallback(any(JavaAudioDeviceModule.AudioRecordErrorCallback::class.java)))
                .thenAnswer { inv ->
                    recordCallback.set(inv.getArgument(0))
                    admBuilder
                }
            Mockito.`when`(admBuilder.createAudioDeviceModule()).thenAnswer {
                steps += "adm"
                if (closeDuringAdm) session?.close("cierre durante adm")
                createAdmThrows?.let { throw it }
                if (createAdmReturnsNull) null else adm
            }
            Mockito.`when`(initBuilder.setEnableInternalTracer(anyBoolean())).thenReturn(initBuilder)
            Mockito.`when`(initBuilder.createInitializationOptions())
                .thenReturn(Mockito.mock(PeerConnectionFactory.InitializationOptions::class.java))
            Mockito.`when`(factory.createPeerConnection(any(PeerConnection.RTCConfiguration::class.java), any(PeerConnection.Observer::class.java)))
                .thenAnswer { inv ->
                    steps += "pc"
                    createPcThrows?.let { throw it }
                    if (createPcReturnsNull) {
                        null
                    } else {
                        observerRef.set(inv.getArgument(1))
                        pc
                    }
                }
            Mockito.`when`(factory.createAudioSource(any(MediaConstraints::class.java))).thenReturn(audioSource)
            Mockito.`when`(factory.createAudioTrack(anyString(), any(AudioSource::class.java))).thenReturn(audioTrack)
        }

        private fun installThreadLocals(): Pair<List<MockedStatic<*>>, List<org.mockito.MockedConstruction<*>>> {
            val statics = mutableListOf<MockedStatic<*>>()
            val constructions = mutableListOf<org.mockito.MockedConstruction<*>>()
            val pcf = Mockito.mockStatic(PeerConnectionFactory::class.java)
            statics += pcf
            pcf.`when`<Any>(verification { PeerConnectionFactory.builder() }).thenReturn(factoryBuilder)
            val initStatic = Mockito.mockStatic(PeerConnectionFactory.InitializationOptions::class.java)
            statics += initStatic
            initStatic.`when`<Any>(verification {
                PeerConnectionFactory.InitializationOptions.builder(context)
            }).thenReturn(initBuilder)
            val admStatic = Mockito.mockStatic(JavaAudioDeviceModule::class.java)
            statics += admStatic
            admStatic.`when`<Any>(verification {
                JavaAudioDeviceModule.builder(context)
            }).thenReturn(admBuilder)
            admStatic.`when`<Any>(verification {
                JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported()
            }).thenReturn(hwAecSupported)
            admStatic.`when`<Any>(verification {
                JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported()
            }).thenReturn(hwNsSupported)
            clockStartMs?.let { startMs ->
                val clock = Mockito.mockStatic(SystemClock::class.java)
                statics += clock
                clock.`when`<Any>(verification { SystemClock.elapsedRealtime() }).thenReturn(startMs)
            }
            schedulerClockMs?.let { clock ->
                val executors = Mockito.mockStatic(Executors::class.java, Mockito.CALLS_REAL_METHODS)
                statics += executors
                executors.`when`<Any>(verification {
                    Executors.newSingleThreadScheduledExecutor(Mockito.any<ThreadFactory>())
                }).thenAnswer { inv ->
                    val factory = inv.getArgument<ThreadFactory>(0)
                    ScheduledThreadPoolExecutor(1) { runnable ->
                        factory.newThread {
                            val statics = Mockito.mockStatic(SystemClock::class.java)
                            statics.`when`<Any>(verification { SystemClock.elapsedRealtime() })
                                .thenAnswer { clock.get() }
                            try {
                                runnable.run()
                            } finally {
                                runCatching { statics.close() }
                            }
                        }
                    }
                }
            }
            if (config.includeVideoTransceiver) {
                val vef = Mockito.mockConstruction(org.webrtc.DefaultVideoEncoderFactory::class.java) { _, _ -> }
                constructions += vef
            }
            val afb = Mockito.mockConstruction(AudioFocusRequest.Builder::class.java) { mock, _ ->
                Mockito.`when`(mock.setAudioAttributes(any(AudioAttributes::class.java))).thenReturn(mock)
                Mockito.`when`(mock.build()).thenReturn(Mockito.mock(AudioFocusRequest::class.java))
            }
            constructions += afb
            val aab = Mockito.mockConstruction(AudioAttributes.Builder::class.java) { mock, _ ->
                Mockito.`when`(mock.setUsage(anyInt())).thenReturn(mock)
                Mockito.`when`(mock.setContentType(anyInt())).thenReturn(mock)
                Mockito.`when`(mock.build()).thenReturn(Mockito.mock(AudioAttributes::class.java))
            }
            constructions += aab
            jsonBuilt?.let { built ->
                constructions += Mockito.mockConstruction(JSONObject::class.java) { mock, context ->
                    // Copia: el mapa del reporte sigue vivo y puede cambiar despues.
                    built += mock to context.arguments().map { if (it is Map<*, *>) LinkedHashMap(it) else it }
                }
            }
            return statics to constructions
        }

        fun close() {
            runCatching { session?.close("fin test") }
            threadRef.get()?.join(10_000)
            runCatching { tempDir.deleteRecursively() }
        }
        fun build(): LiveWebRtcSession {
            val machine = LiveSessionStateMachine {
                states += it.to
                onTransition(it)
            }
            val session = if (useDefaultStatus) {
                LiveWebRtcSession(
                    context = context,
                    config = config,
                    frameSource = TestRingSource(),
                    signalingClient = signaling,
                    stateMachine = machine,
                    onStopDetector = { onStopDetector() },
                )
            } else {
                LiveWebRtcSession(
                    context = context,
                    config = config,
                    frameSource = TestRingSource(),
                    signalingClient = signaling,
                    stateMachine = machine,
                    onStopDetector = { onStopDetector() },
                    onStatus = { statuses += it },
                )
            }
            this.machine = machine
            this.session = session
            assertTrue(machine.tryBeginTrigger("test"))
            return session
        }

        fun launch() {
            val session = session!!
            done = CountDownLatch(1)
            val machineThread = Thread({
                try {
                    val (statics, constructions) = installThreadLocals()
                    val extra = sessionThreadMocks()
                    try {
                        result.set(session.run())
                    } finally {
                        extra.reversed().forEach { runCatching { it.close() } }
                        constructions.reversed().forEach { runCatching { it.close() } }
                        statics.reversed().forEach { runCatching { it.close() } }
                    }
                } catch (t: Throwable) {
                    launchError.set(t)
                } finally {
                    done.countDown()
                }
            }, "session-jvm-test")
            machineThread.isDaemon = true
            threadRef.set(machineThread)
            machineThread.start()
        }

        fun start(): LiveWebRtcSession = build().also { launch() }

        fun awaitConnected(timeoutMs: Long = 5_000): Boolean {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (System.nanoTime() < deadline) {
                if (observerRef.get() != null && session != null) return true
                Thread.sleep(5)
            }
            return observerRef.get() != null
        }

        fun awaitRunning(timeoutMs: Long = 5_000): Boolean =
            trackSet.await(timeoutMs, TimeUnit.MILLISECONDS)

        fun connectViaChannel() {
            assertTrue(
                "no llego a correr: steps=$steps offers=$offerCount states=$states ${statuses} ${result.get()} err=${launchError.get()?.stackTraceToString()}",
                awaitRunning(),
            )
            waitUntil { clientChannel.observer != null }
            clientChannel.observer?.onBufferedAmountChange(0L)
            clientChannel.signalState(DataChannel.State.OPEN)
            if (signaling.usesCore && config.liveProvider == "gemini") {
                clientChannel.deliver("""{"type":"interaction.connected"}""")
            }
        }

        fun completeWithOneFrame() {
            connectViaChannel()
            driveOneLiveFrame()
        }

        fun deliver(text: String, channel: FakeChannel = clientChannel) {
            val start = clockStartMs
            if (start == null) {
                channel.deliver(text)
                return
            }
            val clock = Mockito.mockStatic(SystemClock::class.java)
            try {
                clock.`when`<Any>(verification { SystemClock.elapsedRealtime() }).thenReturn(start)
                channel.deliver(text)
            } finally {
                clock.close()
            }
        }

        fun driveOneLiveFrame() {
            val frameBytes = (config.sampleRate / 100) * 2
            bufferCallback.get()!!.onBuffer(
                ByteBuffer.allocate(frameBytes),
                2,
                1,
                config.sampleRate,
                frameBytes,
                1_000_000L,
            )
        }
    }

    private fun verification(block: () -> Unit) = object : MockedStatic.Verification {
        override fun apply() = block()
    }

    internal fun baseConfig() = LiveWebRtcSession.Config(
        includeVideoTransceiver = false,
        liveDurationMs = 10,
        speakerUnmuteDelayMs = 0,
        maxRingDelayMs = 100,
        iceGatherTimeoutMs = 0,
        connectTimeoutMs = 2_000,
        sessionOrigin = SessionOrigin.SCREEN,
        idioma = IDIOMA_VOZ_ES,
    )

    private fun validOffer(includeVideo: Boolean): String {
        val video = if (includeVideo) "m=video 9 UDP/TLS/RTP/SAVPF 96\r\na=sendonly\r\n" else ""
        return "v=0\r\n" +
            "o=- 1 1 IN IP4 192.168.1.10\r\n" +
            "s=-\r\n" +
            "t=0 0\r\n" +
            "a=ice-ufrag:ufrag\r\n" +
            "a=ice-pwd:password\r\n" +
            "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n" +
            "c=IN IP4 0.0.0.0\r\n" +
            "a=sendrecv\r\n" +
            "a=candidate:1 1 udp 2122260223 192.168.1.10 54321 typ host\r\n" +
            video +
            "m=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n" +
            "a=sctp-port:5000\r\n"
    }

    private fun emptyStats(): org.webrtc.RTCStatsReport {
        val report = Mockito.mock(org.webrtc.RTCStatsReport::class.java)
        Mockito.`when`(report.statsMap).thenReturn(emptyMap())
        return report
    }

    private fun Rig.awaitRun(timeoutMs: Long = 8_000): LiveWebRtcSession.SessionResult {
        assertTrue("la sesion no termino: ${states} ${statuses}", done.await(timeoutMs, TimeUnit.MILLISECONDS))
        val r = result.get()
        assertNotNull("sin resultado", r)
        return r!!
    }

    @Test(timeout = 15_000)
    fun `the report tells the client channel apart from the server one`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            val built = CopyOnWriteArrayList<Pair<JSONObject, List<Any?>>>()
            rig.jsonBuilt = built
            rig.start()
            rig.completeWithOneFrame()
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            val report = savedReport(built, result)
            assertEquals(true, report["data_channel_opened"])
            assertEquals(false, report["server_data_channel_opened"])
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 15_000)
    fun `a channel event after the cleanup does not change the returned report`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        val late = AtomicBoolean(false)
        rig.onTransition = {
            if (it.to == LiveSessionStateMachine.State.IDLE && late.compareAndSet(false, true)) {
                rig.clientChannel.deliver("""{"type":"interaction.requires_reconnection"}""")
            }
        }
        rig.setup()
        try {
            val built = CopyOnWriteArrayList<Pair<JSONObject, List<Any?>>>()
            rig.jsonBuilt = built
            rig.start()
            rig.completeWithOneFrame()
            val result = rig.awaitRun()
            assertTrue("no llego el evento tardio", late.get())
            val report = savedReport(built, result)
            assertTrue(report.toString(), "close_reason" in report)
            assertFalse(report.toString(), "requires_reconnection" in report)
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 15_000)
    fun `stub session completes after one live frame and releases resources once`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.start()
            assertTrue("no conecto: states=${rig.states} status=${rig.statuses} result=${rig.result.get()}", rig.awaitConnected())
            waitUntil { rig.bufferCallback.get() != null && rig.clientChannel.observer != null }
            rig.clientChannel.signalState(DataChannel.State.OPEN)
            rig.clientChannel.deliver("""{"type":"interaction.connected"}""")
            rig.driveOneLiveFrame()
            val result = rig.awaitRun()
            assertTrue("error=${result.error} states=${rig.states} status=${rig.statuses} report=${result.report}", result.ok)
            assertEquals("live_test", result.sessionId)
            assertEquals(listOf("live_test"), rig.signaling.completedIds.toList())
            assertEquals(1L, rig.clientChannel.disposes.get())
            assertEquals(1L, rig.clientChannel.unregisters.get())
            Mockito.verify(rig.wakeLock, Mockito.atLeastOnce()).release()
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `idle silence closes a gemini session with the configured idleMs`() {
        val rig = Rig(
            config = baseConfig().copy(idleMs = 0),
            signaling = FakeSignaling(usesCore = true),
        )
        rig.setup()
        try {
            rig.start()
            val result = rig.awaitRun(8_000)
            assertTrue(result.error, result.ok)
            assertEquals(listOf("live_test"), rig.signaling.completedIds.toList())
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `session max seconds closes a non renewable core session`() {
        val rig = Rig(
            config = baseConfig(),
            signaling = FakeSignaling(usesCore = true, maxSeconds = 1, renewable = false),
        )
        rig.setup()
        try {
            rig.start()
            val result = rig.awaitRun(8_000)
            assertTrue(result.error, result.ok)
            assertEquals(listOf("live_test"), rig.signaling.completedIds.toList())
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `the time cap closes as expired whatever the number of seconds`() {
        val cap = 402
        val rig = Rig(
            config = baseConfig(),
            signaling = FakeSignaling(usesCore = true, maxSeconds = cap, renewable = false),
        )
        // El plazo de Core se cumple enseguida; los demás plazos no cambian.
        rig.sessionThreadMocks = {
            val executors = Mockito.mockStatic(Executors::class.java, Mockito.CALLS_REAL_METHODS)
            executors.`when`<Any>(verification {
                Executors.newSingleThreadScheduledExecutor(Mockito.any<ThreadFactory>())
            }).thenAnswer { inv ->
                object : ScheduledThreadPoolExecutor(1, inv.getArgument<ThreadFactory>(0)) {
                    override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> =
                        if (delay == cap.toLong() && unit == TimeUnit.SECONDS) {
                            super.schedule(command, 100, TimeUnit.MILLISECONDS)
                        } else {
                            super.schedule(command, delay, unit)
                        }
                }
            }
            listOf(executors)
        }
        rig.setup()
        try {
            val built = CopyOnWriteArrayList<Pair<JSONObject, List<Any?>>>()
            rig.jsonBuilt = built
            rig.start()
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            assertEquals("expired", savedCloseReason(built, result))
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `closing a renewable session releases it without another wake lock`() {
        val signaling = FakeSignaling(usesCore = true, maxSeconds = 10, renewable = true)
        val rig = Rig(config = baseConfig(), signaling = signaling)
        rig.setup()
        try {
            val session = rig.start()
            assertTrue("no llego a correr", rig.awaitRunning())
            session.close("manual")
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            Mockito.verify(rig.power, Mockito.times(1)).newWakeLock(
                Mockito.eq(PowerManager.PARTIAL_WAKE_LOCK),
                Mockito.eq("webrtc:session"),
            )
            Mockito.verify(rig.wakeLock, Mockito.times(1)).release()
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 8_000)
    fun `close before run ends cleanly without exchanging`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            val session = rig.build()
            session.close()
            rig.launch()
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            assertFalse(rig.signaling.exchanges.any())
            assertEquals(1L, rig.clientChannel.disposes.get())
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 10_000)
    fun `signaling failure fails the session and still releases local resources`() {
        val signaling = FakeSignaling(usesCore = true, exchangeError = IllegalStateException("sin core"))
        val rig = Rig(config = baseConfig(), signaling = signaling)
        rig.setup()
        try {
            rig.start()
            val result = rig.awaitRun()
            assertFalse(result.ok)
            assertTrue(result.error!!.contains("sin core"))
            assertTrue(rig.states.contains(LiveSessionStateMachine.State.FAILED))
            assertEquals(1L, rig.clientChannel.disposes.get())
            awaitCoreClose()
            assertTrue(signaling.closedIds.isEmpty())
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 10_000)
    fun `provider mismatch fails before the answer and closes the core session`() {
        val signaling = FakeSignaling(usesCore = true, provider = "openai", maxSeconds = 30)
        val rig = Rig(config = baseConfig(), signaling = signaling)
        rig.setup()
        try {
            rig.start()
            val result = rig.awaitRun()
            assertFalse(result.ok)
            assertTrue(result.error!!.contains("proveedor"))
            assertTrue(result.error!!.contains("openai"))
            waitUntil { signaling.closedIds.contains("live_test") }
            assertFalse(signaling.completedIds.any())
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 10_000)
    fun `offer local and remote sdp failures are reported`() {
        val cases = listOf<Pair<String, (Rig) -> Unit>>(
            "createOffer: createOffer fallo" to { r -> r.offerFailures = 1 },
            "createOffer: createOffer fallo" to { r ->
                r.offerFailures = 1
                r.offerFailureNullMessage = true
            },
            "setLocalDescription: local fallo" to { r -> r.setLocalFailureMessage = "local fallo" },
            "setLocalDescription: setLocalDescription fallo" to { r -> r.setLocalFailureNullMessage = true },
            "setRemoteDescription: remoto fallo" to { r -> r.setRemoteFailureMessage = "remoto fallo" },
            "setRemoteDescription: setRemoteDescription fallo" to { r ->
                r.setRemoteFailureNullMessage = true
            },
        )
        for ((expected, configure) in cases) {
            val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
            rig.setup()
            try {
                configure(rig)
                rig.start()
                val result = rig.awaitRun()
                assertFalse(expected, result.ok)
                assertTrue("esperado $expected en ${result.error}", result.error!!.contains(expected))
            } finally {
                rig.close()
            }
        }
    }

    @Test(timeout = 15_000)
    fun `closing while the local description never answers ends at once as a close`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            val built = CopyOnWriteArrayList<Pair<JSONObject, List<Any?>>>()
            rig.jsonBuilt = built
            rig.closeOnLocalDesc = true
            rig.setLocalNeverAnswers = true
            rig.start()
            val result = rig.awaitRun(timeoutMs = 5_000)
            assertTrue(result.error, result.ok)
            val saved = built.last { it.first === result.report }.second.single() as Map<*, *>
            assertEquals("sesion cerrada", saved["ended"])
            assertFalse(rig.signaling.exchanges.any())
            // Tras el cierre no se sigue armando la oferta.
            Mockito.verify(rig.pc, Mockito.never()).localDescription
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 10_000)
    fun `factory adm and track failures abort cleanly and release`() {
        data class FailureCase(
            val expected: String,
            val admCreated: Boolean,
            val factoryCreated: Boolean,
            val pcCreated: Boolean,
            val audioCreated: Boolean,
            val configure: (Rig) -> Unit,
        )
        val cases = listOf(
            FailureCase(
                expected = "No se pudo crear PeerConnection",
                admCreated = true,
                factoryCreated = true,
                pcCreated = false,
                audioCreated = false,
                configure = { r -> r.createPcReturnsNull = true },
            ),
            FailureCase(
                expected = "SecurityException",
                admCreated = true,
                factoryCreated = true,
                pcCreated = false,
                audioCreated = false,
                configure = { r -> r.createPcThrows = SecurityException("sin peer") },
            ),
            FailureCase(
                expected = "fatal fallo",
                admCreated = true,
                factoryCreated = false,
                pcCreated = false,
                audioCreated = false,
                configure = { r -> r.createFactoryThrows = IllegalStateException("fatal fallo") },
            ),
            FailureCase(
                expected = "NullPointerException",
                admCreated = true,
                factoryCreated = false,
                pcCreated = false,
                audioCreated = false,
                configure = { r -> r.createFactoryReturnsNull = true },
            ),
            FailureCase(
                expected = "adm roto",
                admCreated = false,
                factoryCreated = false,
                pcCreated = false,
                audioCreated = false,
                configure = { r -> r.createAdmThrows = IllegalStateException("adm roto") },
            ),
            FailureCase(
                expected = "NullPointerException",
                admCreated = false,
                factoryCreated = false,
                pcCreated = false,
                audioCreated = false,
                configure = { r -> r.createAdmReturnsNull = true },
            ),
            FailureCase(
                expected = "No se pudo adjuntar AudioTrack",
                admCreated = true,
                factoryCreated = true,
                pcCreated = true,
                audioCreated = true,
                configure = { r -> r.setTrackResult = false },
            ),
        )
        for (case in cases) {
            val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
            rig.setup()
            try {
                case.configure(rig)
                rig.start()
                val result = rig.awaitRun()
                assertFalse(case.expected, result.ok)
                assertTrue("esperado ${case.expected} en ${result.error}", result.error!!.contains(case.expected))
                Mockito.verify(rig.wakeLock, Mockito.times(1)).release()
                if (case.admCreated) {
                    Mockito.verify(rig.adm, Mockito.times(1)).release()
                } else {
                    Mockito.verify(rig.adm, Mockito.never()).release()
                }
                if (case.factoryCreated) {
                    Mockito.verify(rig.factory, Mockito.times(1)).dispose()
                } else {
                    Mockito.verify(rig.factory, Mockito.never()).dispose()
                }
                if (case.pcCreated) {
                    Mockito.verify(rig.pc, Mockito.times(1)).close()
                    Mockito.verify(rig.pc, Mockito.times(1)).dispose()
                } else {
                    Mockito.verify(rig.pc, Mockito.never()).close()
                    Mockito.verify(rig.pc, Mockito.never()).dispose()
                }
                if (case.audioCreated) {
                    Mockito.verify(rig.audioTrack, Mockito.times(1)).dispose()
                    Mockito.verify(rig.audioSource, Mockito.times(1)).dispose()
                    assertEquals(1L, rig.clientChannel.disposes.get())
                    assertEquals(1L, rig.clientChannel.unregisters.get())
                } else {
                    Mockito.verify(rig.audioTrack, Mockito.never()).dispose()
                    Mockito.verify(rig.audioSource, Mockito.never()).dispose()
                    assertEquals(0L, rig.clientChannel.disposes.get())
                }
            } finally {
                rig.close()
            }
        }
    }

    @Test(timeout = 10_000)
    fun `ice and pc failure states end the session before connecting`() {
        val iceCases = listOf(
            PeerConnection.IceConnectionState.FAILED to "ICE failed",
            PeerConnection.IceConnectionState.CLOSED to "ICE closed antes de conectar",
        )
        for ((state, expected) in iceCases) {
            val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
            rig.setup()
            try {
                rig.connectState = state
                rig.start()
                val result = rig.awaitRun()
                assertFalse(expected, result.ok)
                assertTrue("esperado $expected en ${result.error}", result.error!!.contains(expected))
            } finally {
                rig.close()
            }
        }
        val pcCases = listOf(
            PeerConnection.PeerConnectionState.FAILED to "PeerConnection failed",
            PeerConnection.PeerConnectionState.CLOSED to "PeerConnection closed antes de conectar",
        )
        for ((state, expected) in pcCases) {
            val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
            rig.setup()
            try {
                rig.remoteConnectAction = { observer -> observer.onConnectionChange(state) }
                rig.start()
                val result = rig.awaitRun()
                assertFalse(expected, result.ok)
                assertTrue("esperado $expected en ${result.error}", result.error!!.contains(expected))
            } finally {
                rig.close()
            }
        }
    }

    @Test(timeout = 10_000)
    fun `pc connection connected state listens and disconnects without ending`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.remoteConnectAction = { observer ->
                observer.onConnectionChange(PeerConnection.PeerConnectionState.CONNECTED)
            }
            rig.start()
            assertTrue(rig.awaitRunning())
            val observer = rig.observerRef.get()!!
            observer.onIceConnectionChange(PeerConnection.IceConnectionState.DISCONNECTED)
            observer.onConnectionChange(PeerConnection.PeerConnectionState.DISCONNECTED)
            observer.onConnectionChange(PeerConnection.PeerConnectionState.NEW)
            observer.onIceConnectionChange(PeerConnection.IceConnectionState.NEW)
            rig.completeWithOneFrame()
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 10_000)
    fun `missing ice connection times out`() {
        val rig = Rig(
            config = baseConfig().copy(connectTimeoutMs = 100),
            signaling = FakeSignaling(usesCore = true),
        )
        rig.setup()
        try {
            rig.connectedOnRemote = false
            rig.start()
            val result = rig.awaitRun()
            assertFalse(result.ok)
            assertTrue(result.error!!.contains("No se conectó"))
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 10_000)
    fun `pc observer callbacks are safe before and after connecting`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.connectedOnRemote = false
            rig.holdRemote = CountDownLatch(1)
            rig.start()
            waitUntil { rig.observerRef.get() != null }
            val observer = rig.observerRef.get()!!
            val track = Mockito.mock(MediaStreamTrack::class.java)
            val receiver = Mockito.mock(RtpReceiver::class.java)
            fun callAllCallbacks() {
                observer.onSignalingChange(null)
                observer.onIceConnectionReceivingChange(true)
                observer.onIceGatheringChange(null)
                observer.onIceGatheringChange(PeerConnection.IceGatheringState.GATHERING)
                observer.onIceCandidate(null)
                observer.onIceCandidate(IceCandidate("1", 0, "candidate:1 1 udp 1 192.168.1.10 54321 typ host"))
                observer.onIceGatheringChange(PeerConnection.IceGatheringState.COMPLETE)
                observer.onIceCandidatesRemoved(null)
                observer.onAddStream(null)
                observer.onRemoveStream(null)
                observer.onDataChannel(null)
                observer.onRenegotiationNeeded()
                observer.onAddTrack(null, null)
                Mockito.`when`(receiver.track()).thenReturn(null)
                observer.onAddTrack(receiver, null)
                Mockito.`when`(receiver.track()).thenReturn(track)
                observer.onAddTrack(receiver, emptyArray())
            }
            callAllCallbacks()
            assertTrue("los callbacks previos a conectar no deben cerrar la sesion", rig.done.count == 1L)
            rig.holdRemote!!.countDown()
            observer.onIceConnectionChange(PeerConnection.IceConnectionState.CONNECTED)
            assertTrue(
                "no llego a correr: states=${rig.states} statuses=${rig.statuses} result=${rig.result.get()} err=${rig.launchError.get()}",
                rig.awaitRunning(),
            )
            callAllCallbacks()
            Mockito.verify(track, Mockito.atLeastOnce()).setEnabled(anyBoolean())
            rig.clientChannel.signalState(DataChannel.State.OPEN)
            rig.deliver("""{"type":"interaction.connected"}""")
            rig.driveOneLiveFrame()
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
        } finally {
            rig.holdRemote?.countDown()
            rig.close()
        }
    }

    @Test(timeout = 10_000)
    fun `client channel open at attach is accepted and close sends interaction cancel`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.clientChannel.currentState = DataChannel.State.OPEN
            rig.start()
            assertTrue(rig.awaitRunning())
            rig.session!!.close("manual")
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            waitUntil { rig.clientChannel.sent.any { it.contains("interaction.cancel") } }
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 10_000)
    fun `bad server channels are closed and disposed and a duplicate is refused`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.start()
            assertTrue(rig.awaitRunning())
            val observer = rig.observerRef.get()!!
            val ignored = FakeChannel(label = "otro")
            observer.onDataChannel(ignored)
            assertEquals(1L, ignored.closes.get())
            assertEquals(1L, ignored.disposes.get())
            val badIgnored = FakeChannel(label = "otro").apply {
                closeError = IllegalStateException("close")
                disposeError = IllegalStateException("dispose")
            }
            observer.onDataChannel(badIgnored)
            assertEquals(1L, badIgnored.closes.get())
            assertEquals(1L, badIgnored.disposes.get())
            val labelBoom = FakeChannel(label = "events").apply {
                labelError = IllegalStateException("label")
            }
            observer.onDataChannel(labelBoom)
            assertEquals(1L, labelBoom.closes.get())
            assertEquals(1L, labelBoom.disposes.get())

            val server = FakeChannel(label = "events", currentState = DataChannel.State.OPEN)
            observer.onDataChannel(server)
            server.signalState(DataChannel.State.OPEN)
            val duplicate = FakeChannel(label = "events").apply {
                closeError = IllegalStateException("dup")
            }
            observer.onDataChannel(duplicate)
            assertEquals(1L, duplicate.closes.get())
            assertEquals(1L, duplicate.disposes.get())
            val duplicateOk = FakeChannel(label = "events")
            observer.onDataChannel(duplicateOk)
            assertEquals(1L, duplicateOk.closes.get())
            assertEquals(1L, duplicateOk.disposes.get())

            rig.session!!.close("manual")
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 10_000)
    fun `closing the client channel while the server is open keeps the session alive`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.start()
            assertTrue(rig.awaitRunning())
            val server = FakeChannel(label = "events", currentState = DataChannel.State.OPEN)
            rig.observerRef.get()!!.onDataChannel(server)
            rig.clientChannel.signalState(DataChannel.State.CLOSED)
            assertFalse("la sesion se cerro con el canal del servidor abierto", rig.done.count == 0L)
            server.deliver("""{"type":"function_call","call_id":"alive","name":"luz","arguments":{}}""")
            waitUntil { server.sent.any { it.contains("\"call_id\":\"alive\"") } }
            assertEquals("la sesion no siguio procesando por el canal del servidor", 1L, rig.done.count)
            server.signalState(DataChannel.State.CLOSED)
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 15_000)
    fun `the dialect from Core and not the provider name drives the whole session`() {
        val rig = Rig(
            config = baseConfig().copy(liveProvider = "openai", liveDialect = "gemini", liveDurationMs = null),
            signaling = FakeSignaling(usesCore = true, provider = "openai"),
        )
        rig.setup()
        try {
            val built = CopyOnWriteArrayList<Pair<JSONObject, List<Any?>>>()
            rig.jsonBuilt = built
            rig.start()
            assertTrue(rig.awaitRunning())
            waitUntil { rig.clientChannel.observer != null }
            rig.clientChannel.signalState(DataChannel.State.OPEN)
            // El canal que abre la app y el que abre el servidor son los de Gemini.
            Mockito.verify(rig.pc).createDataChannel(Mockito.eq("events"), any(DataChannel.Init::class.java))
            val server = FakeChannel(label = "events", currentState = DataChannel.State.OPEN)
            rig.observerRef.get()!!.onDataChannel(server)
            server.deliver("""{"type":"interaction.connected"}""")
            rig.driveOneLiveFrame()
            server.deliver("""{"type":"function_call","call_id":"c1","name":"luz","arguments":{}}""")
            waitUntil { rig.signaling.tools.isNotEmpty() }
            rig.session!!.close("manual")
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            val sent = rig.clientChannel.sent + server.sent
            assertTrue(sent.toString(), interactionCancelEvent() in sent)
            assertEquals("event", savedReport(built, result)["ring_drain_started_by"])
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 10_000)
    fun `closing the only channel before connecting ends normally`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.connectedOnRemote = false
            rig.holdRemote = CountDownLatch(1)
            rig.start()
            assertTrue(rig.awaitConnected())
            waitUntil { rig.clientChannel.observer != null }
            rig.clientChannel.signalState(DataChannel.State.CLOSED)
            rig.holdRemote!!.countDown()
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
        } finally {
            rig.holdRemote?.countDown()
            rig.close()
        }
    }

    @Test(timeout = 10_000)
    fun `closing the channel after an ice failure is not a normal end`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.connectedOnRemote = false
            rig.holdRemote = CountDownLatch(1)
            rig.start()
            assertTrue(rig.awaitConnected())
            waitUntil { rig.clientChannel.observer != null }
            rig.observerRef.get()!!.onIceConnectionChange(PeerConnection.IceConnectionState.FAILED)
            rig.clientChannel.signalState(DataChannel.State.CLOSED)
            rig.holdRemote!!.countDown()
            val result = rig.awaitRun()
            assertFalse(result.ok)
            assertTrue(result.error!!.contains("ICE failed"))
        } finally {
            rig.holdRemote?.countDown()
            rig.close()
        }
    }

    @Test(timeout = 10_000)
    fun `channel state and label exceptions are contained`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.clientChannel.stateError = IllegalStateException("state")
            rig.start()
            assertTrue(rig.awaitRunning())
            rig.clientChannel.signalState(DataChannel.State.OPEN)
            assertEquals("una excepcion de estado no debe cerrar la sesion", 1L, rig.done.count)
            rig.clientChannel.stateError = null
            rig.clientChannel.labelError = IllegalStateException("label")
            rig.clientChannel.signalState(DataChannel.State.OPEN)
            assertEquals("una excepcion de label no debe cerrar la sesion", 1L, rig.done.count)
            rig.session!!.close("manual")
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            waitUntil { rig.clientChannel.sent.any { it.contains("interaction.cancel") } }
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `the session tells Core whether the person spoke between two device calls`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.start()
            assertTrue(rig.awaitRunning())
            rig.clientChannel.signalState(DataChannel.State.OPEN)
            val channel = rig.clientChannel
            val transcript = """{"type":"output.transcript.delta","source":"user","transcript_id":"t1","text":"sí"}"""
            fun call(id: String, sent: Int) {
                channel.deliver("""{"type":"function_call","call_id":"$id","name":"dispositivo","arguments":{"nombre":"bomba"}}""")
                waitUntil { rig.signaling.tools.size >= sent }
            }
            channel.deliver(transcript)
            call("c1", 1)
            call("c2", 2)
            channel.deliver(transcript)
            call("c3", 3)
            assertEquals(listOf(null, false, true), rig.signaling.voices.toList())

            channel.deliver("""{"type":"interaction.requires_reconnection"}""")
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `gemini messages cover audio transcripts errors tools and reconnection`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.start()
            assertTrue(rig.awaitRunning())
            rig.clientChannel.signalState(DataChannel.State.OPEN)
            val channel = rig.clientChannel
            channel.deliver("no es json")
            channel.deliver("""{"type":""}""")
            channel.deliver("""{"type":"output.transcript.delta","source":"user","transcript_id":"t1","text":"hola"}""")
            channel.deliver("""{"type":"output.transcript.stop","source":"assistant","transcript_id":"t1"}""")
            channel.deliver("""{"type":"output.audio.start","stream_id":"s1"}""")
            channel.deliver("""{"type":"output.audio.stop","stream_id":"s1"}""")
            channel.deliver("""{"type":"function_call","call_id":"c0","name":"no_es_para_mi","arguments":{}}""")
            channel.deliver("""{"type":"function_call","call_id":"c1","name":"luz","arguments":{"accion":"on"}}""")
            waitUntil { rig.signaling.tools.size >= 1 }
            waitUntil { channel.sent.any { it.contains("function_result") } }
            assertEquals(1, rig.signaling.tools.size)

            channel.deliver("""{"type":"interaction.requires_reconnection"}""")
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            assertTrue(rig.states.isNotEmpty())
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `function call before session id answers locally and goodbye closes after audio`() {
        val signaling = FakeSignaling(usesCore = true)
        val rig = Rig(config = baseConfig(), signaling = signaling)
        rig.setup()
        try {
            rig.clientChannel.currentState = DataChannel.State.OPEN
            signaling.exchangeBlock = {
                rig.clientChannel.observer?.onMessage(
                    DataChannel.Buffer(
                        ByteBuffer.wrap(
                            """{"type":"function_call","call_id":"early","name":"luz","arguments":{}}""".toByteArray(),
                        ),
                        false,
                    ),
                )
                waitUntil { rig.clientChannel.sent.any { it.contains("No pude usar la herramienta") } }
            }
            rig.start()
            assertTrue(rig.awaitRunning())
            assertTrue(rig.clientChannel.sent.any { it.contains("No pude usar la herramienta") })
            assertTrue(signaling.tools.isEmpty())

            rig.clientChannel.signalState(DataChannel.State.OPEN)
            rig.clientChannel.deliver("""{"type":"output.audio.start","stream_id":"s2"}""")
            rig.clientChannel.deliver("""{"type":"function_call","call_id":"bye","name":"terminar_conversacion","arguments":{}}""")
            waitUntil { rig.clientChannel.sent.any { it.contains("Hasta luego") } }
            rig.clientChannel.deliver("""{"type":"function_call","call_id":"late","name":"luz","arguments":{}}""")
            waitUntil { rig.clientChannel.sent.any { it.contains("\"call_id\":\"late\"") } }
            assertEquals("la sesion se cerro con el audio de despedida en curso", 1L, rig.done.count)
            rig.clientChannel.deliver("""{"type":"output.audio.stop","stream_id":"s2"}""")
            val result = rig.awaitRun(6_000)
            assertTrue(result.error, result.ok)
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `first error code wins and terminal events close the session`() {
        val cases = listOf(
            listOf("""{"type":"error","error":{"code":"quota"}}""", """{"type":"error","error":{"code":"otro"}}""") to "quota",
            listOf("""{"type":"error"}""") to "error",
            listOf("""{"type":"interaction.status_update","status":"failed"}""") to "failed",
        )
        for ((messages, expected) in cases) {
            val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
            rig.setup()
            try {
                rig.start()
                assertTrue(rig.awaitRunning())
                rig.clientChannel.signalState(DataChannel.State.OPEN)
                messages.forEach { rig.clientChannel.deliver(it) }
                val result = rig.awaitRun()
                assertFalse(result.ok)
                assertEquals(expected, result.error)
                assertFalse(
                    "un cierre por error no debe mandar cancel",
                    rig.clientChannel.sent.any { it.contains("interaction.cancel") },
                )
            } finally {
                rig.close()
            }
        }
    }

    @Test(timeout = 12_000)
    fun `completed status update ends cleanly without error`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.start()
            assertTrue(rig.awaitRunning())
            rig.clientChannel.signalState(DataChannel.State.OPEN)
            rig.clientChannel.deliver("""{"type":"interaction.status_update","status":"completed"}""")
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            assertFalse(rig.clientChannel.sent.any { it.contains("interaction.cancel") })
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `keyword trial wires audio transcripts tools and completes after one frame`() {
        val rig = Rig(
            config = baseConfig().copy(sessionOrigin = SessionOrigin.WAKE_WORD),
            signaling = FakeSignaling(usesCore = true),
        )
        rig.setup()
        try {
            rig.start()
            assertTrue(rig.awaitRunning())
            val channel = rig.clientChannel
            channel.signalState(DataChannel.State.OPEN)
            channel.deliver("""{"type":"interaction.connected"}""")
            channel.deliver("""{"type":"output.audio.start","stream_id":"s0"}""")
            channel.deliver("""{"type":"output.audio.stop","stream_id":"s0"}""")
            channel.deliver("""{"type":"output.transcript.delta","source":"user","transcript_id":"t1","text":"oye jarvis"}""")
            channel.deliver("""{"type":"output.transcript.delta","source":"user","transcript_id":"t1","text":""}""")
            channel.deliver("""{"type":"output.transcript.delta","source":"user","transcript_id":"t1"}""")
            channel.deliver("""{"type":"output.transcript.temp","source":"user","transcript_id":"t1","text":"x"}""")
            channel.deliver("""{"type":"output.transcript.stop","source":"user","transcript_id":"t1"}""")
            val receiver = Mockito.mock(RtpReceiver::class.java)
            val remoteTrack = Mockito.mock(MediaStreamTrack::class.java)
            Mockito.`when`(receiver.track()).thenReturn(remoteTrack)
            rig.observerRef.get()!!.onAddTrack(receiver, emptyArray())
            channel.deliver("""{"type":"function_call","call_id":"c1","name":"luz","arguments":{}}""")
            waitUntil { rig.signaling.tools.size >= 1 }
            waitUntil { channel.sent.any { it.contains("function_result") } }
            channel.deliver("""{"type":"output.audio.start","stream_id":"s1"}""")
            channel.deliver("""{"type":"output.audio.stop","stream_id":"s1"}""")
            channel.deliver("""{"type":"function_call","call_id":"c2","name":"no_es_para_mi","arguments":{}}""")
            channel.deliver("""{"type":"function_call","call_id":"c3","name":"terminar_conversacion","arguments":{}}""")
            channel.deliver("""{"type":"function_call","call_id":"c4","name":"terminar_conversacion","arguments":{}}""")
            rig.driveOneLiveFrame()
            val result = rig.awaitRun(6_000)
            assertTrue(result.error, result.ok)
            assertTrue(channel.sent.any { it.contains("Hasta luego") })
            assertFalse(channel.sent.any { it.contains("\"call_id\":\"c2\"") })
            assertEquals(1, channel.sent.count { it.contains("Hasta luego") })
            Mockito.verify(remoteTrack, Mockito.atLeastOnce()).setEnabled(false)
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `complete session failure without message keeps the session ok`() {
        val signaling = FakeSignaling(usesCore = true)
        signaling.completeError = IllegalStateException()
        val rig = Rig(config = baseConfig(), signaling = signaling)
        rig.setup()
        try {
            rig.start()
            rig.completeWithOneFrame()
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            assertTrue(signaling.completedIds.contains("live_test"))
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 30_000)
    fun `audio record callbacks fail the session with or without detail`() {
        data class CallbackCase(
            val name: String,
            val expected: String,
            val invoke: (JavaAudioDeviceModule.AudioRecordErrorCallback) -> Unit,
        )
        val cases = listOf(
            CallbackCase(
                "init-null",
                "AudioRecord init: sin detalle",
            ) { callback -> callback.onWebRtcAudioRecordInitError(null) },
            CallbackCase(
                "init-detail",
                "AudioRecord init: init",
            ) { callback -> callback.onWebRtcAudioRecordInitError("init") },
            CallbackCase(
                "start-null",
                "AudioRecord start (null): sin detalle",
            ) { callback -> callback.onWebRtcAudioRecordStartError(null, null) },
            CallbackCase(
                "start-detail",
                "AudioRecord start (AUDIO_RECORD_START_EXCEPTION): start",
            ) { callback ->
                callback.onWebRtcAudioRecordStartError(
                    JavaAudioDeviceModule.AudioRecordStartErrorCode.AUDIO_RECORD_START_EXCEPTION,
                    "start",
                )
            },
            CallbackCase(
                "record-null",
                "AudioRecord: sin detalle",
            ) { callback -> callback.onWebRtcAudioRecordError(null) },
            CallbackCase(
                "record-detail",
                "AudioRecord: record",
            ) { callback -> callback.onWebRtcAudioRecordError("record") },
        )
        for (case in cases) {
            val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
            rig.setup()
            try {
                rig.start()
                assertTrue(case.name, rig.awaitRunning())
                val callback = rig.recordCallback.get()!!
                case.invoke(callback)
                val result = rig.awaitRun()
                assertFalse(case.name, result.ok)
                assertTrue(
                    "${case.name}: esperado ${case.expected} en ${result.error}",
                    result.error!!.contains(case.expected),
                )
            } finally {
                rig.close()
            }
        }
    }

    @Test(timeout = 12_000)
    fun `focus denied still completes and stats failures are contained`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.focusGranted = false
            rig.statsBehavior = { throw IllegalStateException("stats") }
            rig.start()
            rig.completeWithOneFrame()
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            Mockito.verify(rig.audio).requestAudioFocus(any(AudioFocusRequest::class.java))
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 15_000)
    fun `an unanswered stats request times out during close and the session still ends`() {
        val rig = Rig(
            config = baseConfig(),
            signaling = FakeSignaling(usesCore = true),
        )
        rig.setup()
        try {
            rig.statsBehavior = { }
            rig.start()
            assertTrue(rig.awaitRunning())
            val closeAtNs = System.nanoTime()
            rig.session!!.close("manual")
            val result = rig.awaitRun(10_000)
            val elapsedMs = (System.nanoTime() - closeAtNs) / 1_000_000L
            assertTrue(result.error, result.ok)
            assertTrue("el cierre no espero el plazo de getStats: ${elapsedMs}ms", elapsedMs >= 1_000L)
            Mockito.verify(rig.pc, Mockito.times(1))
                .getStats(any(RTCStatsCollectorCallback::class.java))
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 15_000)
    fun `stats keys of the session report keep their exact names and order`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            val built = CopyOnWriteArrayList<Pair<JSONObject, List<Any?>>>()
            rig.jsonBuilt = built
            val rtp = Mockito.mock(org.webrtc.RTCStatsReport::class.java)
            val outbound = Mockito.mock(org.webrtc.RTCStats::class.java)
            Mockito.`when`(outbound.type).thenReturn("outbound-rtp")
            Mockito.`when`(outbound.members)
                .thenReturn(mapOf("kind" to "audio", "packetsSent" to 1, "bytesSent" to 2))
            val inbound = Mockito.mock(org.webrtc.RTCStats::class.java)
            Mockito.`when`(inbound.type).thenReturn("inbound-rtp")
            Mockito.`when`(inbound.members)
                .thenReturn(mapOf("kind" to "audio", "packetsReceived" to 3, "bytesReceived" to 4))
            Mockito.`when`(rtp.statsMap).thenReturn(mapOf("out" to outbound, "in" to inbound))
            rig.statsBehavior = { it.onStatsDelivered(rtp) }
            rig.start()
            rig.completeWithOneFrame()
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)

            // El reporte que se guarda es la ultima copia creada a partir del mapa.
            val (saved, arguments) = built.last { it.second.singleOrNull() is Map<*, *> }
            assertTrue("el resultado no lleva la copia guardada", saved === result.report)
            val report = arguments.single() as Map<*, *>
            assertEquals(
                listOf(
                    "started_at_ms", "sample_rate", "enable_aec", "include_video_transceiver",
                    "max_ring_delay_ms", "pre_roll_ms", "android_sdk", "hw_aec_supported",
                    "hw_ns_supported", "data_channel", "offer_ready_ms", "offer_has_audio",
                    "offer_audio_sendrecv", "offer_has_video", "offer_video_sendonly",
                    "offer_has_datachannel", "offer_ice_candidates", "session_id", "max_seconds",
                    "renewable", "ice_connect_ms", "communication_device_set", "communication_device_error",
                    "call_volume_max", "call_volume_before", "call_volume_target", "call_volume_plan",
                    "call_volume_after", "call_volume_adjustment", "audio_focus_granted", "feeder",
                    "data_channel_opened", "detector_stopped_during_handover", "ok",
                    "rtp_audio_packets_sent", "rtp_audio_bytes_sent", "rtp_audio_packets_received",
                    "rtp_audio_bytes_received", "server_data_channel_opened", "close_reason",
                    "events_by_type", "function_call_received", "function_result_sent",
                    "not_addressed_tool_received", "interaction_connected_ms", "ring_drain_started_ms",
                    "ring_drain_started_by",
                ),
                report.keys.toList(),
            )
            assertEquals(
                listOf<Any?>(1L, 2L, 3L, 4L),
                listOf(
                    report["rtp_audio_packets_sent"],
                    report["rtp_audio_bytes_sent"],
                    report["rtp_audio_packets_received"],
                    report["rtp_audio_bytes_received"],
                ),
            )
            val feederKeys = Mockito.mockingDetails(report["feeder"]).invocations
                .map { it.getArgument<String>(0) }
            assertEquals(
                listOf(
                    "sample_rate", "drain_mode", "ring_frames_sent", "ring_bytes_sent", "ring_sha256",
                    "ring_bytes_dropped", "ring_bytes_dropped_start", "ring_bytes_dropped_end",
                    "ring_writer_dropped_bytes", "ring_silence_skipped_ms", "ring_drain_duration_ms",
                    "ring_drain_speed", "ring_drain_capped", "ring_voice_reference_db",
                    "ring_noise_floor_db", "ring_overrun_bytes", "ring_residual_bytes",
                    "ring_bytes_added_during_stop", "residual_bytes_sent", "residual_bytes_dropped",
                    "live_bytes_queued", "live_bytes_dropped", "detector_stop_duration_ms",
                    "detector_read_chunk_bytes", "detector_in_flight_read_max_ms",
                    "handover_zero_read_frames", "handover_duration_ms", "live_frames_sent",
                    "live_samples_sent", "live_bytes_sent", "live_sha256", "live_duration_ms",
                    "live_peak_rms", "speaker_unmuted_at_live_frame", "speaker_unmute_delay_actual_ms",
                    "combined_sha256", "failure_reason",
                ),
                feederKeys,
            )
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `pending close before session id and for another id are resolved on answer`() {
        val signaling = FakeSignaling(usesCore = true)
        signaling.holdExchange = CountDownLatch(1)
        val rig = Rig(config = baseConfig(), signaling = signaling)
        rig.setup()
        try {
            val session = rig.start()
            assertTrue(signaling.exchangeEntered.await(4, TimeUnit.SECONDS))
            session.notePendingClose("otro")
            signaling.holdExchange!!.countDown()
            assertTrue(rig.awaitRunning())
            assertEquals("live_test", session.sessionId())
            session.notePendingClose("otro")
            assertFalse("otro id no debe cerrar la sesion", rig.done.count == 0L)
            session.notePendingClose("live_test")
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
        } finally {
            signaling.holdExchange?.countDown()
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `pending close matching the new session id closes immediately`() {
        val signaling = FakeSignaling(usesCore = true)
        signaling.holdExchange = CountDownLatch(1)
        val rig = Rig(config = baseConfig(), signaling = signaling)
        rig.setup()
        try {
            val session = rig.start()
            assertTrue(signaling.exchangeEntered.await(4, TimeUnit.SECONDS))
            session.notePendingClose("live_test")
            signaling.holdExchange!!.countDown()
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
        } finally {
            signaling.holdExchange?.countDown()
            rig.close()
        }
    }

    /** En JVM el JSONObject es un stub: se lee el mapa con el que se creó el reporte. */
    private fun savedCloseReason(
        built: List<Pair<JSONObject, List<Any?>>>,
        result: LiveWebRtcSession.SessionResult,
    ): Any? = savedReport(built, result)["close_reason"]

    private fun savedReport(
        built: List<Pair<JSONObject, List<Any?>>>,
        result: LiveWebRtcSession.SessionResult,
    ): Map<*, *> = built.last { it.first === result.report }.second.single() as Map<*, *>

    @Test(timeout = 20_000)
    fun `a pending close never classifies the session id`() {
        for (id in listOf("live_402", "live_idle")) {
            // Las dos rutas: el cierre anotado antes y después de conocer el id.
            for (early in listOf(true, false)) {
                val signaling = FakeSignaling(usesCore = true, sessionId = id)
                if (early) signaling.holdExchange = CountDownLatch(1)
                val rig = Rig(config = baseConfig(), signaling = signaling)
                rig.setup()
                try {
                    val built = CopyOnWriteArrayList<Pair<JSONObject, List<Any?>>>()
                    rig.jsonBuilt = built
                    val session = rig.start()
                    if (early) {
                        assertTrue(signaling.exchangeEntered.await(4, TimeUnit.SECONDS))
                        session.notePendingClose(id)
                        signaling.holdExchange!!.countDown()
                    } else {
                        assertTrue(rig.awaitRunning())
                        session.notePendingClose(id)
                    }
                    val result = rig.awaitRun()
                    assertEquals("$id early=$early", "other", savedCloseReason(built, result))
                } finally {
                    signaling.holdExchange?.countDown()
                    rig.close()
                }
            }
        }
    }

    @Test(timeout = 12_000)
    fun `a server error code is never classified as a close reason`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            val built = CopyOnWriteArrayList<Pair<JSONObject, List<Any?>>>()
            rig.jsonBuilt = built
            rig.start()
            assertTrue(rig.awaitRunning())
            rig.clientChannel.signalState(DataChannel.State.OPEN)
            rig.clientChannel.deliver("""{"type":"error","error":{"code":"err_402_idle"}}""")
            val result = rig.awaitRun()
            assertEquals("err_402_idle", result.error)
            assertEquals("other", savedCloseReason(built, result))
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `anchorless data channel sends still reach the client channel`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.start()
            assertTrue(rig.awaitRunning())
            rig.clientChannel.currentState = DataChannel.State.OPEN
            rig.clientChannel.signalState(DataChannel.State.OPEN)
            rig.clientChannel.deliver("""{"type":"function_call","call_id":"c1","name":"luz","arguments":{}}""")
            waitUntil { rig.clientChannel.sent.any { it.contains("\"call_id\":\"c1\"") } }
            rig.session!!.close("manual")
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            assertEquals(1, rig.clientChannel.sent.count { it.contains("function_result") })
            assertTrue(rig.clientChannel.sent.any { it.contains("interaction.cancel") })
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `openai session ignores gemini tools and sends no cancel`() {
        val signaling = FakeSignaling(
            usesCore = true,
            provider = "openai",
            maxSeconds = 30,
            renewable = true,
        )
        val rig = Rig(config = baseConfig().copy(liveProvider = "openai"), signaling = signaling)
        rig.setup()
        try {
            rig.start()
            assertTrue(rig.awaitRunning())
            val channel = rig.clientChannel
            channel.signalState(DataChannel.State.OPEN)
            channel.deliver("""{"type":"interaction.connected"}""")
            channel.deliver("""{"type":"output.audio.start","stream_id":"s1"}""")
            channel.deliver("""{"type":"output.transcript.delta","source":"user","transcript_id":"t1","text":"hola"}""")
            channel.deliver("""{"type":"output.transcript.stop","source":"user","transcript_id":"t1"}""")
            channel.deliver("""{"type":"function_call","call_id":"c1","name":"luz","arguments":{}}""")
            channel.deliver("""{"type":"function_call","call_id":"c2","name":"no_es_para_mi","arguments":{}}""")
            channel.deliver("""{"type":"output.audio.stop","stream_id":"s1"}""")
            awaitToolThreadsIdle()
            assertTrue(signaling.tools.isEmpty())
            assertFalse(channel.sent.any { it.contains("function_result") })
            rig.observerRef.get()!!.onIceConnectionChange(PeerConnection.IceConnectionState.FAILED)
            val result = rig.awaitRun()
            assertFalse(result.ok)
            assertTrue(result.error!!.contains("ICE failed"))
            assertFalse(channel.sent.any { it.contains("interaction.cancel") })
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `stub session uses oai channel and skips cancel when closing`() {
        val signaling = FakeSignaling(usesCore = false, provider = null, maxSeconds = 30)
        val rig = Rig(config = baseConfig(), signaling = signaling)
        rig.setup()
        try {
            rig.start()
            assertTrue(rig.awaitRunning())
            val channel = rig.clientChannel
            assertEquals("oai-events", channel.label())
            channel.signalState(DataChannel.State.OPEN)
            channel.deliver("""{"type":"interaction.connected"}""")
            channel.deliver("""{"type":"output.audio.start","stream_id":"s1"}""")
            channel.deliver("""{"type":"function_call","call_id":"c1","name":"luz","arguments":{}}""")
            channel.deliver("""{"type":"output.audio.stop","stream_id":"s1"}""")
            rig.observerRef.get()!!.onIceConnectionChange(PeerConnection.IceConnectionState.FAILED)
            val result = rig.awaitRun()
            assertFalse(result.ok)
            assertTrue(result.error!!.contains("ICE failed"))
            assertFalse(channel.sent.any { it.contains("interaction.cancel") })
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `video transceiver is created and validated in the offer`() {
        val rig = Rig(
            config = baseConfig().copy(includeVideoTransceiver = true),
            signaling = FakeSignaling(usesCore = true),
        )
        rig.setup()
        try {
            rig.offerSdp = validOffer(includeVideo = true)
            rig.start()
            rig.completeWithOneFrame()
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            Mockito.verify(rig.pc).addTransceiver(
                Mockito.eq(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO),
                any(RtpTransceiver.RtpTransceiverInit::class.java),
            )
            Mockito.verify(rig.factoryBuilder)
                .setVideoEncoderFactory(any(org.webrtc.VideoEncoderFactory::class.java))
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `onDataChannel callback receives the created client channel`() {
        val captured = AtomicReference<DataChannel?>()
        val config = baseConfig().copy(onDataChannel = { captured.set(it) })
        val rig = Rig(config = config, signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.start()
            rig.completeWithOneFrame()
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            assertTrue(captured.get() === rig.clientChannel)
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `a failed channel send reports false and does not cut the session`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.start()
            assertTrue(rig.awaitRunning())
            val channel = rig.clientChannel
            channel.signalState(DataChannel.State.OPEN)
            channel.sendResult = false
            channel.deliver("""{"type":"function_call","call_id":"c1","name":"luz","arguments":{}}""")
            waitUntil { channel.sent.any { it.contains("function_result") } }
            channel.deliver("""{"type":"function_call","call_id":"c2","name":"terminar_conversacion","arguments":{}}""")
            waitUntil { channel.sent.any { it.contains("Hasta luego") } }
            assertFalse("el fallo de envio corto la sesion", rig.done.count == 0L)
            rig.session!!.close("manual")
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `ice closed after connecting truncates the session`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.start()
            assertTrue(rig.awaitRunning())
            rig.observerRef.get()!!.onIceConnectionChange(PeerConnection.IceConnectionState.CLOSED)
            val result = rig.awaitRun()
            assertFalse(result.ok)
            assertTrue(result.error!!.contains("ICE CLOSED"))
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `pc closed after connecting truncates the session`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.remoteConnectAction = { observer ->
                observer.onConnectionChange(PeerConnection.PeerConnectionState.CONNECTED)
            }
            rig.start()
            assertTrue(rig.awaitRunning())
            rig.observerRef.get()!!.onConnectionChange(PeerConnection.PeerConnectionState.CLOSED)
            val result = rig.awaitRun()
            assertFalse(result.ok)
            assertTrue(result.error!!.contains("PeerConnection CLOSED"))
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 15_000)
    fun `disconnected ice that does not recover truncates after the grace period`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.start()
            assertTrue(rig.awaitRunning())
            rig.observerRef.get()!!.onIceConnectionChange(PeerConnection.IceConnectionState.DISCONNECTED)
            val result = rig.awaitRun(10_000)
            assertFalse(result.ok)
            assertTrue(result.error!!.contains("DISCONNECTED sin recuperar"))
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `ice failed after connecting fails the session`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.start()
            assertTrue(rig.awaitRunning())
            rig.observerRef.get()!!.onIceConnectionChange(PeerConnection.IceConnectionState.FAILED)
            val result = rig.awaitRun()
            assertFalse(result.ok)
            assertTrue(result.error!!.contains("ICE failed"))
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `wake lock failure does not abort the session`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.wakeLockError = SecurityException("sin wakelock")
            rig.start()
            rig.completeWithOneFrame()
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `close during wake lock acquisition discards the lock`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.closeDuringWakeLock = true
            rig.start()
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            Mockito.verify(rig.wakeLock, Mockito.atLeastOnce()).release()
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `default status callback is safe`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.useDefaultStatus = true
            rig.start()
            rig.completeWithOneFrame()
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `incomplete offer retries once and fails when still incomplete`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.offerSdp = "v=0\r\n"
            rig.secondOfferSdp = "v=0\r\n"
            rig.start()
            val result = rig.awaitRun()
            assertFalse(result.ok)
            assertTrue(result.error!!.contains("La oferta SDP no cumple"))
            assertEquals(2L, rig.offerCount.get())
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `second offer attempt can recover with a valid sdp`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.offerSdp = "v=0\r\n"
            rig.secondOfferSdp = validOffer(includeVideo = false)
            rig.start()
            rig.completeWithOneFrame()
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            assertEquals(2L, rig.offerCount.get())
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `goodbye tool replies then a manual close ends the session`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.start()
            assertTrue(rig.awaitRunning())
            val channel = rig.clientChannel
            channel.signalState(DataChannel.State.OPEN)
            channel.deliver("""{"type":"function_call","call_id":"c1","name":"terminar_conversacion","arguments":{}}""")
            waitUntil { channel.sent.any { it.contains("Hasta luego") } }
            rig.session!!.close("manual")
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `send failure while closing does not prevent retire`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.start()
            assertTrue(rig.awaitRunning())
            rig.clientChannel.signalState(DataChannel.State.OPEN)
            rig.clientChannel.sendError = IllegalStateException("send")
            rig.session!!.close("manual")
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            assertEquals(1L, rig.clientChannel.disposes.get())
            assertEquals(1L, rig.clientChannel.unregisters.get())
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `closing before run never sends a gemini cancel for openai or stub`() {
        for (signaling in listOf(
            FakeSignaling(usesCore = true, provider = "openai"),
            FakeSignaling(usesCore = false, provider = null),
        )) {
            val rig = Rig(
                config = baseConfig().copy(liveProvider = if (signaling.provider == "openai") "openai" else "gemini"),
                signaling = signaling,
            )
            rig.setup()
            try {
                val session = rig.build()
                session.close()
                rig.launch()
                val result = rig.awaitRun()
                assertTrue(result.error, result.ok)
                assertTrue(rig.clientChannel.sent.none { it.contains("interaction.cancel") })
            } finally {
                rig.close()
            }
        }
    }

    @Test(timeout = 12_000)
    fun `closing during the exchange ends with the session ended path`() {
        val signaling = FakeSignaling(usesCore = true)
        val rig = Rig(config = baseConfig(), signaling = signaling)
        rig.setup()
        try {
            signaling.exchangeBlock = { rig.session?.close("manual") }
            rig.start()
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            assertTrue(result.detectorStopped.not())
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `an error during the exchange ends with failure and no cancel`() {
        val signaling = FakeSignaling(usesCore = true)
        val rig = Rig(config = baseConfig(), signaling = signaling)
        rig.setup()
        try {
            signaling.exchangeBlock = {
                rig.clientChannel.deliver("""{"type":"error","error":{"code":"quota"}}""")
            }
            rig.start()
            val result = rig.awaitRun()
            assertFalse(result.ok)
            assertEquals("quota", result.error)
            assertFalse(rig.clientChannel.sent.any { it.contains("interaction.cancel") })
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `blank session id answers tool calls locally`() {
        val signaling = FakeSignaling(usesCore = true, sessionId = " ")
        val rig = Rig(config = baseConfig(), signaling = signaling)
        rig.setup()
        try {
            rig.start()
            assertTrue(rig.awaitRunning())
            val channel = rig.clientChannel
            channel.signalState(DataChannel.State.OPEN)
            channel.deliver("""{"type":"function_call","call_id":"c1","name":"luz","arguments":{}}""")
            waitUntil { channel.sent.any { it.contains("No pude usar la herramienta") } }
            awaitToolThreadsIdle()
            assertTrue(signaling.tools.isEmpty())
            rig.session!!.close("manual")
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `channel close after ice failure while connected goes through end controller`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.start()
            assertTrue(rig.awaitRunning())
            rig.observerRef.get()!!.onIceConnectionChange(PeerConnection.IceConnectionState.FAILED)
            rig.clientChannel.signalState(DataChannel.State.CLOSED)
            val result = rig.awaitRun()
            assertFalse(result.ok)
            assertTrue(result.error!!.contains("ICE failed"))
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `channel connecting and closing states are observed as not open`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.start()
            assertTrue(rig.awaitRunning())
            val server = FakeChannel(label = "events", currentState = DataChannel.State.OPEN)
            rig.observerRef.get()!!.onDataChannel(server)
            server.signalState(DataChannel.State.OPEN)
            rig.clientChannel.signalState(DataChannel.State.CONNECTING)
            rig.clientChannel.signalState(DataChannel.State.CLOSING)
            assertEquals("CONNECTING/CLOSING no deben cerrar la sesion", 1L, rig.done.count)
            rig.observerRef.get()!!.onDataChannel(FakeChannel(label = "events", currentState = DataChannel.State.CONNECTING))
            server.deliver("""{"type":"function_call","call_id":"states","name":"luz","arguments":{}}""")
            waitUntil { server.sent.any { it.contains("\"call_id\":\"states\"") } }
            assertEquals("la sesion sigue viva mientras el canal del servidor esta abierto", 1L, rig.done.count)
            rig.session!!.close("manual")
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `a configuration error before the feeder cleans up all null resources`() {
        val rig = Rig(
            config = baseConfig().copy(sampleRate = 0),
            signaling = FakeSignaling(usesCore = true),
        )
        rig.setup()
        try {
            rig.start()
            val result = rig.awaitRun()
            assertFalse(result.ok)
            assertTrue(result.error!!.contains("sampleRate"))
            assertFalse(rig.signaling.completedIds.any())
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `local resources released callback runs and core close failure is swallowed`() {
        val released = AtomicBoolean(false)
        val signaling = FakeSignaling(usesCore = true, closeError = IllegalStateException("close"))
        val rig = Rig(
            config = baseConfig().copy(onLocalResourcesReleased = { released.set(true) }),
            signaling = signaling,
        )
        rig.setup()
        try {
            rig.start()
            rig.completeWithOneFrame()
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            assertTrue(released.get())
            waitUntil { signaling.closedIds.contains("live_test") }
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `complete session failure with message and non null summary are handled`() {
        val signaling1 = FakeSignaling(usesCore = true)
        signaling1.completeError = IllegalStateException("boom")
        val rig1 = Rig(config = baseConfig(), signaling = signaling1)
        rig1.setup()
        try {
            rig1.start()
            rig1.completeWithOneFrame()
            val result = rig1.awaitRun()
            assertTrue(result.error, result.ok)
            assertTrue(signaling1.completedIds.contains("live_test"))
        } finally {
            rig1.close()
        }
        val signaling2 = FakeSignaling(usesCore = true)
        signaling2.complete = { _, _ -> JSONObject() }
        val rig2 = Rig(config = baseConfig(), signaling = signaling2)
        rig2.setup()
        try {
            rig2.start()
            rig2.completeWithOneFrame()
            val result = rig2.awaitRun()
            assertTrue(result.error, result.ok)
            assertTrue(signaling2.completedIds.contains("live_test"))
        } finally {
            rig2.close()
        }
    }

    @Test(timeout = 12_000)
    fun `closing during adm creation hits the closed retry path`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.closeDuringAdm = true
            rig.start()
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            assertTrue(rig.signaling.exchanges.isEmpty())
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `trial with zero duration closes by not addressed after draining`() {
        val rig = Rig(
            config = baseConfig().copy(
                sessionOrigin = SessionOrigin.WAKE_WORD,
                trialMs = 0,
                liveDurationMs = 50,
                speakerUnmuteDelayMs = 0,
            ),
            signaling = FakeSignaling(usesCore = true),
        )
        rig.setup()
        try {
            rig.start()
            assertTrue(rig.awaitRunning())
            val channel = rig.clientChannel
            channel.signalState(DataChannel.State.OPEN)
            channel.deliver("""{"type":"interaction.connected"}""")
            rig.driveOneLiveFrame()
            val result = rig.awaitRun(5_000)
            assertTrue(result.error, result.ok)
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `stub session with null live duration fails by ice after connecting`() {
        val rig = Rig(
            config = baseConfig().copy(liveDurationMs = null),
            signaling = FakeSignaling(usesCore = false, provider = null),
        )
        rig.setup()
        try {
            rig.start()
            assertTrue(rig.awaitRunning())
            rig.observerRef.get()!!.onIceConnectionChange(PeerConnection.IceConnectionState.FAILED)
            val result = rig.awaitRun()
            assertFalse(result.ok)
            assertTrue(result.error!!.contains("ICE failed"))
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `audio record callback failure is reported through ensure still running`() {
        val signaling = FakeSignaling(usesCore = true)
        val rig = Rig(config = baseConfig(), signaling = signaling)
        rig.setup()
        try {
            signaling.exchangeBlock = {
                rig.recordCallback.get()!!.onWebRtcAudioRecordInitError("durante exchange")
            }
            rig.start()
            val result = rig.awaitRun()
            assertFalse(result.ok)
            assertTrue(result.error!!.contains("AudioRecord init: durante exchange"))
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `platform 31 without speaker or focus still completes`() {
        val rig = Rig(
            config = baseConfig().copy(platformSdkInt = 31),
            signaling = FakeSignaling(usesCore = true),
        )
        rig.setup()
        try {
            rig.focusGranted = false
            rig.prefs.values.remove(Settings.KEY_CALL_VOLUME_APPLIED_ONCE)
            Mockito.`when`(rig.audio.availableCommunicationDevices).thenReturn(emptyList())
            rig.start()
            rig.completeWithOneFrame()
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            assertFalse("sin altavoz integrado no se toca el volumen", rig.prefs.values[Settings.KEY_CALL_VOLUME_APPLIED_ONCE] == true)
            Mockito.verify(rig.audio, Mockito.never())
                .setStreamVolume(Mockito.anyInt(), Mockito.anyInt(), Mockito.anyInt())
            Mockito.verify(rig.audio).clearCommunicationDevice()
            Mockito.verify(rig.audio).requestAudioFocus(any(AudioFocusRequest::class.java))
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `platform 31 with builtin speaker checks and clears the communication device`() {
        val rig = Rig(
            config = baseConfig().copy(platformSdkInt = 31),
            signaling = FakeSignaling(usesCore = true),
        )
        rig.setup()
        try {
            rig.prefs.values.remove(Settings.KEY_CALL_VOLUME_APPLIED_ONCE)
            val speaker = Mockito.mock(AudioDeviceInfo::class.java)
            Mockito.`when`(speaker.type).thenReturn(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
            Mockito.`when`(rig.audio.availableCommunicationDevices).thenReturn(listOf(speaker))
            Mockito.`when`(rig.audio.setCommunicationDevice(speaker)).thenReturn(true)
            Mockito.`when`(rig.audio.communicationDevice).thenReturn(speaker)
            rig.start()
            rig.completeWithOneFrame()
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            assertTrue(rig.prefs.values[Settings.KEY_CALL_VOLUME_APPLIED_ONCE] == true)
            Mockito.verify(rig.audio).setCommunicationDevice(speaker)
            Mockito.verify(rig.audio).clearCommunicationDevice()
            Mockito.verify(rig.audio).abandonAudioFocusRequest(any(AudioFocusRequest::class.java))
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 20_000)
    fun `platform 31 device errors and already applied mark are tolerated`() {
        data class DeviceCase(
            val name: String,
            val readsCommunicationDevice: Boolean,
            val configure: (Rig) -> Unit,
        )
        fun speaker(): AudioDeviceInfo = Mockito.mock(AudioDeviceInfo::class.java).also {
            Mockito.`when`(it.type).thenReturn(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        }
        val cases = listOf(
            DeviceCase(
                "set-false",
                readsCommunicationDevice = false,
            ) { r ->
                r.prefs.values.remove(Settings.KEY_CALL_VOLUME_APPLIED_ONCE)
                val device = speaker()
                Mockito.`when`(r.audio.availableCommunicationDevices).thenReturn(listOf(device))
                Mockito.`when`(r.audio.setCommunicationDevice(device)).thenReturn(false)
            },
            DeviceCase(
                "comm-error",
                readsCommunicationDevice = true,
            ) { r ->
                r.prefs.values.remove(Settings.KEY_CALL_VOLUME_APPLIED_ONCE)
                val device = speaker()
                Mockito.`when`(r.audio.availableCommunicationDevices).thenReturn(listOf(device))
                Mockito.`when`(r.audio.setCommunicationDevice(device)).thenReturn(true)
                Mockito.`when`(r.audio.communicationDevice).thenThrow(SecurityException("device"))
            },
            DeviceCase(
                "prefs-error",
                readsCommunicationDevice = true,
            ) { r ->
                r.prefs.values.remove(Settings.KEY_CALL_VOLUME_APPLIED_ONCE)
                r.prefs.throwOnRead = Settings.KEY_CALL_VOLUME_APPLIED_ONCE
                val other = Mockito.mock(AudioDeviceInfo::class.java)
                Mockito.`when`(other.type).thenReturn(AudioDeviceInfo.TYPE_WIRED_HEADSET)
                val device = speaker()
                Mockito.`when`(r.audio.availableCommunicationDevices).thenReturn(listOf(other, device))
                Mockito.`when`(r.audio.setCommunicationDevice(device)).thenReturn(true)
            },
            DeviceCase(
                "comm-null",
                readsCommunicationDevice = true,
            ) { r ->
                r.prefs.values.remove(Settings.KEY_CALL_VOLUME_APPLIED_ONCE)
                val device = speaker()
                Mockito.`when`(r.audio.availableCommunicationDevices).thenReturn(listOf(device))
                Mockito.`when`(r.audio.setCommunicationDevice(device)).thenReturn(true)
                Mockito.`when`(r.audio.communicationDevice).thenReturn(null)
            },
            DeviceCase(
                "comm-other",
                readsCommunicationDevice = true,
            ) { r ->
                r.prefs.values.remove(Settings.KEY_CALL_VOLUME_APPLIED_ONCE)
                val device = speaker()
                val other = Mockito.mock(AudioDeviceInfo::class.java)
                Mockito.`when`(other.type).thenReturn(AudioDeviceInfo.TYPE_WIRED_HEADSET)
                Mockito.`when`(r.audio.availableCommunicationDevices).thenReturn(listOf(device))
                Mockito.`when`(r.audio.setCommunicationDevice(device)).thenReturn(true)
                Mockito.`when`(r.audio.communicationDevice).thenReturn(other)
            },
            DeviceCase(
                "already-applied",
                readsCommunicationDevice = false,
            ) { r ->
                r.prefs.values[Settings.KEY_CALL_VOLUME_APPLIED_ONCE] = true
                val device = speaker()
                Mockito.`when`(r.audio.availableCommunicationDevices).thenReturn(listOf(device))
                Mockito.`when`(r.audio.setCommunicationDevice(device)).thenReturn(true)
                Mockito.`when`(r.audio.communicationDevice).thenThrow(IllegalStateException("no"))
            },
        )
        for (case in cases) {
            val rig = Rig(
                config = baseConfig().copy(platformSdkInt = 31),
                signaling = FakeSignaling(usesCore = true),
            )
            rig.setup()
            try {
                case.configure(rig)
                rig.start()
                rig.completeWithOneFrame()
                val result = rig.awaitRun()
                assertTrue("${case.name}: ${result.error}", result.ok)
                Mockito.verify(rig.audio, Mockito.never())
                    .setStreamVolume(Mockito.anyInt(), Mockito.anyInt(), Mockito.anyInt())
                if (case.readsCommunicationDevice) {
                    Mockito.verify(rig.audio, Mockito.atLeastOnce()).communicationDevice
                } else {
                    Mockito.verify(rig.audio, Mockito.never()).communicationDevice
                }
            } finally {
                rig.close()
            }
        }
    }

    @Test(timeout = 12_000)
    fun `an already applied mark keeps the speaker active for the enforcer`() {
        val rig = Rig(
            config = baseConfig().copy(platformSdkInt = 31),
            signaling = FakeSignaling(usesCore = true),
        )
        rig.setup()
        try {
            rig.prefs.values[Settings.KEY_CALL_VOLUME_APPLIED_ONCE] = true
            rig.prefs.appliedTrueOnlyOnce = true
            val device = Mockito.mock(AudioDeviceInfo::class.java)
            Mockito.`when`(device.type).thenReturn(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
            Mockito.`when`(rig.audio.availableCommunicationDevices).thenReturn(listOf(device))
            Mockito.`when`(rig.audio.setCommunicationDevice(device)).thenReturn(true)
            Mockito.`when`(rig.audio.getStreamVolume(AudioManager.STREAM_VOICE_CALL)).thenReturn(2, 12)
            rig.start()
            rig.completeWithOneFrame()
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            assertEquals(2, rig.prefs.appliedReads)
            Mockito.verify(rig.audio, Mockito.never()).communicationDevice
            Mockito.verify(rig.audio).setStreamVolume(AudioManager.STREAM_VOICE_CALL, 12, 0)
            assertTrue(rig.prefs.values[Settings.KEY_CALL_VOLUME_APPLIED_ONCE] == true)
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `server channel observer registration failure is contained and retired`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.start()
            assertTrue(rig.awaitRunning())
            val unregistered = FakeChannel(label = "events").apply {
                registerError = IllegalStateException("register")
            }
            rig.observerRef.get()!!.onDataChannel(unregistered)
            rig.session!!.close("manual")
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            assertEquals(1L, unregistered.disposes.get())
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `cleanup failures in every resource are contained`() {
        val released = AtomicReference<String?>(null)
        val rig = Rig(
            config = baseConfig().copy(
                platformSdkInt = 31,
                onLocalResourcesReleased = { throw IllegalStateException("release") },
            ),
            signaling = FakeSignaling(usesCore = true, closeError = IllegalStateException("close")),
        )
        rig.setup()
        try {
            val speaker = Mockito.mock(AudioDeviceInfo::class.java)
            Mockito.`when`(speaker.type).thenReturn(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
            Mockito.`when`(rig.audio.availableCommunicationDevices).thenReturn(listOf(speaker))
            Mockito.`when`(rig.audio.setCommunicationDevice(speaker)).thenReturn(true)
            Mockito.`when`(rig.audio.communicationDevice).thenReturn(speaker)
            Mockito.`when`(rig.audio.requestAudioFocus(any(AudioFocusRequest::class.java)))
                .thenReturn(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            val modes = AtomicLong(0)
            Mockito.doAnswer { invocation ->
                if (modes.incrementAndGet() >= 2) throw IllegalStateException("mode")
                null
            }.`when`(rig.audio).setMode(anyInt())
            Mockito.doThrow(IllegalStateException("abandon"))
                .`when`(rig.audio).abandonAudioFocusRequest(any(AudioFocusRequest::class.java))
            Mockito.doThrow(IllegalStateException("clear"))
                .`when`(rig.audio).clearCommunicationDevice()
            Mockito.doThrow(IllegalStateException("wake"))
                .`when`(rig.wakeLock).release()
            Mockito.doThrow(IllegalStateException("audio-track-set"))
                .`when`(rig.audioTrack).setEnabled(false)
            Mockito.doThrow(IllegalStateException("audio-track-dispose"))
                .`when`(rig.audioTrack).dispose()
            Mockito.doThrow(IllegalStateException("audio-source-dispose"))
                .`when`(rig.audioSource).dispose()
            Mockito.doThrow(IllegalStateException("pc-close"))
                .`when`(rig.pc).close()
            Mockito.doThrow(IllegalStateException("pc-dispose"))
                .`when`(rig.pc).dispose()
            Mockito.doThrow(IllegalStateException("factory-dispose"))
                .`when`(rig.factory).dispose()
            Mockito.doThrow(IllegalStateException("adm-release"))
                .`when`(rig.adm).release()
            rig.clientChannel.disposeError = IllegalStateException("channel-dispose")

            rig.start()
            assertTrue(rig.awaitRunning())
            val receiver = Mockito.mock(RtpReceiver::class.java)
            val track = Mockito.mock(MediaStreamTrack::class.java)
            Mockito.`when`(receiver.track()).thenReturn(track)
            rig.observerRef.get()!!.onAddTrack(receiver, emptyArray())
            val throwTrack = AtomicBoolean(true)
            Mockito.doAnswer { invocation ->
                if (!invocation.getArgument<Boolean>(0) && throwTrack.get()) {
                    throw IllegalStateException("track-disable")
                }
                null
            }.`when`(track).setEnabled(anyBoolean())
            track.setEnabled(true)
            rig.clientChannel.signalState(DataChannel.State.OPEN)
            rig.clientChannel.deliver("""{"type":"interaction.connected"}""")
            rig.driveOneLiveFrame()
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            Mockito.verify(rig.pc).close()
            Mockito.verify(rig.pc).dispose()
            Mockito.verify(rig.factory).dispose()
            Mockito.verify(rig.adm).release()
            Mockito.verify(rig.audioTrack).dispose()
            Mockito.verify(rig.audioSource).dispose()
            Mockito.verify(rig.audio).clearCommunicationDevice()
            Mockito.verify(rig.audio).abandonAudioFocusRequest(any(AudioFocusRequest::class.java))
            released.set("done")
            assertEquals("done", released.get())
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `wake lock not held is not released again`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            Mockito.`when`(rig.wakeLock.isHeld).thenReturn(false)
            rig.start()
            rig.completeWithOneFrame()
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            Mockito.verify(rig.wakeLock, Mockito.never()).release()
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `stub failure before exchange leaves no session id to close`() {
        val rig = Rig(
            config = baseConfig(),
            signaling = FakeSignaling(usesCore = false, exchangeError = IllegalStateException("stub")),
        )
        rig.setup()
        try {
            rig.start()
            val result = rig.awaitRun()
            assertFalse(result.ok)
            assertTrue(result.error!!.contains("stub"))
            awaitCoreClose()
            assertTrue(rig.signaling.closedIds.isEmpty())
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `disconnect after audio completed is ignored`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.start()
            rig.connectViaChannel()
            rig.driveOneLiveFrame()
            rig.observerRef.get()!!.onIceConnectionChange(PeerConnection.IceConnectionState.DISCONNECTED)
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 20_000)
    fun `default factory path builds adm and factory for video and audio`() {
        val cases = listOf(
            Triple(false, true, true),
            Triple(true, true, true),
            Triple(true, false, false),
            Triple(true, true, false),
            Triple(false, false, true),
        )
        for ((includeVideo, enableAec, hw) in cases) {
            val rig = Rig(
                config = baseConfig().copy(
                    includeVideoTransceiver = includeVideo,
                    enableAec = enableAec,
                ),
                signaling = FakeSignaling(usesCore = true),
            )
            rig.setup()
            try {
                rig.hwAecSupported = hw
                rig.hwNsSupported = hw
                rig.start()
                rig.completeWithOneFrame()
                val result = rig.awaitRun()
                assertTrue("video=$includeVideo aec=$enableAec hw=$hw: ${result.error}", result.ok)
                Mockito.verify(rig.factoryBuilder).setAudioDeviceModule(rig.adm)
                if (includeVideo) {
                    Mockito.verify(rig.factoryBuilder)
                        .setVideoEncoderFactory(any(org.webrtc.VideoEncoderFactory::class.java))
                } else {
                    Mockito.verify(rig.factoryBuilder, Mockito.never())
                        .setVideoEncoderFactory(any(org.webrtc.VideoEncoderFactory::class.java))
                }
                Mockito.verify(rig.admBuilder).setUseHardwareAcousticEchoCanceler(enableAec && hw)
                Mockito.verify(rig.admBuilder).setUseHardwareNoiseSuppressor(enableAec && hw)
                Mockito.verify(rig.factory).dispose()
                Mockito.verify(rig.adm).release()
            } finally {
                rig.close()
            }
        }
    }

    @Test(timeout = 12_000)
    fun `create offer success with null sdp fails cleanly`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.offerNullSuccess = true
            rig.start()
            val result = rig.awaitRun()
            assertFalse(result.ok)
            assertTrue(result.error != null)
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `closing right after setting the local description returns the partial offer`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.closeOnLocalDesc = true
            rig.start()
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            assertTrue(rig.signaling.exchanges.isEmpty())
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `closing just before the renewable wait loop exits cleanly`() {
        val rig = Rig(
            config = baseConfig(),
            signaling = FakeSignaling(usesCore = true, maxSeconds = 1, renewable = true),
        )
        rig.setup()
        try {
            rig.closeOnSetTrack = true
            rig.start()
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            assertTrue(rig.signaling.completedIds.contains("live_test"))
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 15_000)
    fun `a local description that never answers times out and releases resources`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.setLocalNeverAnswers = true
            rig.start()
            val result = rig.awaitRun(12_000)
            assertFalse(result.ok)
            assertTrue(result.error, result.error!!.contains("Timeout en setLocalDescription"))
            Mockito.verify(rig.pc, Mockito.times(1)).close()
            Mockito.verify(rig.wakeLock, Mockito.times(1)).release()
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 15_000)
    fun `a remote description that never answers times out and releases resources`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.setRemoteNeverAnswers = true
            rig.start()
            val result = rig.awaitRun(12_000)
            assertFalse(result.ok)
            assertTrue(result.error, result.error!!.contains("Timeout en setRemoteDescription"))
            Mockito.verify(rig.pc, Mockito.times(1)).close()
            Mockito.verify(rig.wakeLock, Mockito.times(1)).release()
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 15_000)
    fun `an offer that never answers times out and releases resources`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            rig.offerNeverAnswers = true
            rig.start()
            val result = rig.awaitRun(12_000)
            assertFalse(result.ok)
            assertTrue(result.error!!.contains("Timeout en createOffer"))
            Mockito.verify(rig.adm, Mockito.times(1)).release()
            Mockito.verify(rig.factory, Mockito.times(1)).dispose()
            Mockito.verify(rig.pc, Mockito.times(1)).close()
            Mockito.verify(rig.pc, Mockito.times(1)).dispose()
            Mockito.verify(rig.wakeLock, Mockito.times(1)).release()
            assertEquals(1L, rig.clientChannel.disposes.get())
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `an interrupted stats wait during close still completes after asking stats`() {
        val rig = Rig(config = baseConfig(), signaling = FakeSignaling(usesCore = true))
        rig.setup()
        try {
            val statsRequested = AtomicBoolean(false)
            rig.statsBehavior = {
                statsRequested.set(true)
                Thread.currentThread().interrupt()
            }
            rig.start()
            rig.completeWithOneFrame()
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            assertTrue("no se pidieron las estadisticas", statsRequested.get())
            Mockito.verify(rig.pc, Mockito.times(1))
                .getStats(any(RTCStatsCollectorCallback::class.java))
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `a renewal extends the session and refreshes the wake lock`() {
        val signaling = FakeSignaling(
            usesCore = true,
            maxSeconds = 2,
            renewable = true,
            renew = { RenewOutcome.Extended(20) },
        )
        val rig = Rig(config = baseConfig(), signaling = signaling)
        rig.setup()
        try {
            rig.clockStartMs = -1_500L
            rig.start()
            assertTrue(rig.awaitRunning())
            waitUntil(timeoutMs = 4_000) { rig.wakeLockRequests.get() >= 2L }
            assertTrue(rig.statuses.any { it.contains("renovada hasta 20 s") })
            rig.session!!.close("manual")
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            Mockito.verify(rig.power, Mockito.times(2)).newWakeLock(
                Mockito.eq(PowerManager.PARTIAL_WAKE_LOCK),
                Mockito.eq("webrtc:session"),
            )
            Mockito.verify(rig.wakeLock, Mockito.times(2)).release()
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `trial gate opens on doubt and mutes a foreign response on the remote track`() {
        val rig = Rig(
            config = baseConfig().copy(
                sessionOrigin = SessionOrigin.WAKE_WORD,
                liveDurationMs = 500,
            ),
            signaling = FakeSignaling(usesCore = true),
        )
        rig.setup()
        try {
            rig.clockStartMs = -10_000L
            val enabled = AtomicBoolean(false)
            val enabledTrue = CountDownLatch(1)
            val receiver = Mockito.mock(RtpReceiver::class.java)
            val remoteTrack = Mockito.mock(MediaStreamTrack::class.java)
            Mockito.`when`(receiver.track()).thenReturn(remoteTrack)
            Mockito.doAnswer { invocation ->
                val value = invocation.getArgument<Boolean>(0)
                enabled.set(value)
                if (value) enabledTrue.countDown()
                null
            }.`when`(remoteTrack).setEnabled(anyBoolean())
            rig.start()
            assertTrue(rig.awaitRunning())
            rig.clientChannel.signalState(DataChannel.State.OPEN)
            rig.deliver("""{"type":"interaction.connected"}""")
            rig.observerRef.get()!!.onAddTrack(receiver, emptyArray())
            rig.driveOneLiveFrame()
            rig.deliver("""{"type":"output.audio.start","stream_id":"s1"}""")
            assertTrue(
                "la pista remota no se abrio: done=${rig.done.count} states=${rig.states} statuses=${rig.statuses}",
                enabledTrue.await(3, TimeUnit.SECONDS),
            )
            rig.clockStartMs = 1_000L
            rig.deliver(
                """{"type":"output.transcript.delta","source":"user","transcript_id":"t1",""" +
                    """"text":"esto es la television del vecino de fondo"}""",
            )
            waitUntil { !enabled.get() }
            rig.session!!.close("manual")
            val result = rig.awaitRun()
            assertTrue(result.error, result.ok)
            assertFalse("la pista remota debe quedar muda tras el descarte", enabled.get())
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `trial gate discards a muted response so silence closes the session`() {
        val schedulerClock = AtomicLong(0L)
        val rig = Rig(
            config = baseConfig().copy(
                sessionOrigin = SessionOrigin.WAKE_WORD,
                liveDurationMs = 500,
                idleMs = 5_000L,
            ),
            signaling = FakeSignaling(usesCore = true),
        )
        rig.setup()
        try {
            rig.schedulerClockMs = schedulerClock
            rig.clockStartMs = 0L
            val enabled = AtomicBoolean(false)
            val enabledTrue = CountDownLatch(1)
            val receiver = Mockito.mock(RtpReceiver::class.java)
            val remoteTrack = Mockito.mock(MediaStreamTrack::class.java)
            Mockito.`when`(receiver.track()).thenReturn(remoteTrack)
            Mockito.doAnswer { invocation ->
                val value = invocation.getArgument<Boolean>(0)
                enabled.set(value)
                if (value) enabledTrue.countDown()
                null
            }.`when`(remoteTrack).setEnabled(anyBoolean())
            rig.start()
            assertTrue(rig.awaitRunning())
            rig.clientChannel.signalState(DataChannel.State.OPEN)
            rig.deliver("""{"type":"interaction.connected"}""")
            rig.observerRef.get()!!.onAddTrack(receiver, emptyArray())
            rig.driveOneLiveFrame()
            schedulerClock.set(1_000L)
            rig.clockStartMs = 1_000L
            rig.deliver("""{"type":"output.audio.start","stream_id":"s1"}""")
            schedulerClock.set(2_000L)
            assertTrue(
                "la pista remota no se abrio: done=${rig.done.count} states=${rig.states} statuses=${rig.statuses}",
                enabledTrue.await(3, TimeUnit.SECONDS),
            )
            rig.clockStartMs = 2_000L
            rig.deliver(
                """{"type":"output.transcript.delta","source":"user","transcript_id":"t1",""" +
                    """"text":"esto es la television del vecino de fondo"}""",
            )
            assertFalse(
                "la sesion no debe cerrarse antes del plazo de silencio",
                rig.done.await(1_500, TimeUnit.MILLISECONDS),
            )
            schedulerClock.set(7_000L)
            val result = rig.awaitRun(6_000)
            assertTrue(result.error, result.ok)
            assertFalse("la pista remota debe quedar muda tras el descarte", enabled.get())
            val transcriptsDir = File(rig.tempDir, "transcripts")
            if (BuildConfig.DEBUG) {
                val closeLines = transcriptsDir
                    .listFiles { file -> file.isFile && file.name.endsWith(".jsonl") }
                    .orEmpty()
                    .flatMap { it.readLines() }
                    .filter { JsonMini.stringField(it, "type") == "close" }
                assertEquals("el cierre debe quedar en la transcripcion: $closeLines", 1, closeLines.size)
                assertEquals("idle", JsonMini.stringField(closeLines.single(), "reason"))
            } else {
                assertFalse("release no debe crear la carpeta transcripts", transcriptsDir.exists())
            }
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 12_000)
    fun `trial poll holds the close while a response is active`() {
        val rig = Rig(
            config = baseConfig().copy(
                sessionOrigin = SessionOrigin.WAKE_WORD,
                trialMs = 0,
                liveDurationMs = 500,
            ),
            signaling = FakeSignaling(usesCore = true),
        )
        rig.setup()
        try {
            rig.start()
            assertTrue(rig.awaitRunning())
            rig.clientChannel.signalState(DataChannel.State.OPEN)
            rig.clientChannel.deliver("""{"type":"interaction.connected"}""")
            rig.clientChannel.deliver("""{"type":"output.audio.start","stream_id":"s1"}""")
            rig.driveOneLiveFrame()
            rig.assertStillOpenFor(600)
            rig.clientChannel.deliver("""{"type":"output.audio.stop","stream_id":"s1"}""")
            val result = rig.awaitRun(3_000)
            assertTrue(result.error, result.ok)
        } finally {
            rig.close()
        }
    }

    private fun Rig.assertStillOpenFor(timeoutMs: Long) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            assertTrue("la sesion se cerro mientras la respuesta estaba activa", done.count == 1L)
            Thread.sleep(5)
        }
    }

    /**
     * El cierre en Core va por el hilo aparte `core-close`, que arranca antes de que termine
     * `run()`. Llamar con la sesión ya terminada y antes de mirar `closedIds`: al volver, ese hilo
     * anotó todo lo que iba a anotar.
     */
    internal fun awaitCoreClose(timeoutMs: Long = 3_000) {
        Thread.getAllStackTraces().keys.filter { it.name == "core-close" }.forEach {
            it.join(timeoutMs)
            assertFalse("el cierre en Core no termino", it.isAlive)
        }
    }

    internal fun waitUntil(timeoutMs: Long = 3_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(5)
        assertTrue("condicion no cumplida", condition())
    }

    private fun awaitToolThreadsIdle(timeoutMs: Long = 3_000) {
        waitUntil(timeoutMs) {
            Thread.getAllStackTraces().keys.none { thread ->
                thread.name == "gemini-tool" &&
                    thread.isAlive &&
                    thread.state !in setOf(
                        Thread.State.WAITING,
                        Thread.State.TIMED_WAITING,
                        Thread.State.TERMINATED,
                    )
            }
        }
    }
}
