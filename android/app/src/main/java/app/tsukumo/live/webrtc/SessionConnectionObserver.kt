package app.tsukumo.live.webrtc

import android.util.Log
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.RtpReceiver
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Un canal del servidor se adopta solo si corresponde al proveedor y al cap de
 * Core. Si se ignora, se cierra y se libera aqui: `dispose()` solo suelta la
 * referencia JNI, asi que sin `close()` el par remoto sigue viendo el canal
 * abierto. libwebrtc no lo recicla por su cuenta.
 */
internal fun adoptServerChannel(
    dc: DataChannel,
    usesCoreCap: Boolean,
    liveProvider: String,
    onAdopt: (DataChannel) -> Unit,
) {
    val label = runCatching { dc.label() }.getOrNull().orEmpty()
    if (!usesCoreCap || !isServerEventsChannel(liveProvider, label)) {
        Log.i(LiveWebRtcSession.TAG, "canal del servidor ignorado label=$label")
        runCatching { dc.close() }
            .onFailure { error ->
                Log.w(
                    LiveWebRtcSession.TAG,
                    "canal del servidor no se pudo cerrar: ${error.javaClass.simpleName}",
                )
            }
        runCatching { dc.dispose() }
            .onFailure { error ->
                Log.w(
                    LiveWebRtcSession.TAG,
                    "canal del servidor no se pudo liberar: ${error.javaClass.simpleName}",
                )
            }
        return
    }
    Log.i(LiveWebRtcSession.TAG, "canal del servidor adoptado label=$label")
    onAdopt(dc)
}

/**
 * Lo que la conexión y sus canales de datos avisan mientras dura una sesión:
 * estado de ICE, candidatos, pista remota y mensajes. Uno por sesión y sin
 * hilos ni candados propios: corre en los hilos de WebRTC que lo llaman.
 */
internal class SessionConnectionObserver(
    private val usesCoreCap: Boolean,
    private val liveProvider: String,
    private val channelLabel: String,
    private val endController: LiveSessionEndController,
    private val connectedLatch: CountDownLatch,
    private val iceFailRef: AtomicReference<String?>,
    private val remoteTrackRef: AtomicReference<MediaStreamTrack?>,
    private val trialPlayout: TrialAudioPlayout,
    private val dataChannelGuard: DataChannelGuard,
    private val dispatcher: LiveEventDispatcher,
    private val serverEnded: AtomicBoolean,
    private val dataChannelOpened: AtomicBoolean,
    private val serverDataChannelOpened: AtomicBoolean,
    private val close: (reason: String) -> Unit,
) : PeerConnection.Observer {
    val gatherGate = IceGatherGate()
    val gatheredCandidates = CopyOnWriteArrayList<IceCandidate>()

    /** El canal que abre la app; el del servidor llega por [onDataChannel]. */
    fun attachClientChannel(dc: DataChannel) = attachChannel(dc, fromServer = false)

    private fun attachChannel(dc: DataChannel, fromServer: Boolean) {
        val role = if (fromServer) DataChannelGuard.Role.SERVER else DataChannelGuard.Role.CLIENT
        if (!dataChannelGuard.attach(role, dc)) {
            // Llego tarde, con la sesion cerrándose, o es un segundo
            // canal del mismo rol. El hilo de señalizacion no se
            // bloquea ni se cae; el canal se libera aqui. Un segundo
            // canal del servidor se cierra antes de soltarlo, igual
            // que uno ignorado: `dispose()` solo suelta la referencia
            // JNI y el par remoto seguiria viendolo abierto.
            Log.i(LiveWebRtcSession.TAG, "canal ${if (fromServer) "del servidor" else "del cliente"} descartado (cierre o duplicado)")
            if (fromServer) {
                runCatching { dc.close() }
                    .onFailure { error ->
                        Log.w(
                            LiveWebRtcSession.TAG,
                            "canal del servidor duplicado no se pudo cerrar: ${error.javaClass.simpleName}",
                        )
                    }
            }
            runCatching { dc.dispose() }
            return
        }
        if (runCatching { dc.state() == DataChannel.State.OPEN }.getOrDefault(false)) {
            // libwebrtc entrega los canales recibidos ya OPEN y no
            // repite onStateChange: el reporte se marca al adjuntar.
            if (fromServer) serverDataChannelOpened.set(true) else dataChannelOpened.set(true)
        }
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) = Unit

            override fun onStateChange() {
                val st = runCatching { dc.state() }.getOrNull() ?: return
                val label = runCatching { dc.label() }.getOrNull() ?: channelLabel
                Log.i(LiveWebRtcSession.TAG, "$label state=$st")
                // CONNECTING y CLOSING tampoco estan abiertos.
                dataChannelGuard.noteOpen(role, open = st == DataChannel.State.OPEN)
                if (st == DataChannel.State.OPEN) {
                    if (fromServer) {
                        serverDataChannelOpened.set(true)
                    } else {
                        dataChannelOpened.set(true)
                    }
                } else if (st == DataChannel.State.CLOSED) {
                    // El otro extremo cerro: no se encola un cancel inutil.
                    if (fromServer) serverEnded.set(true)
                    // Los eventos solo llegan por el canal del
                    // servidor: si se cierra, la sesion termina
                    // siempre. Si solo se cierra el del cliente, la
                    // sesion sigue por el del servidor.
                    if (!sessionEndsOnChannelClose(fromServer, dataChannelGuard.otherChannelOpen(role))) {
                        return
                    }
                    serverEnded.set(true)
                    if (remoteChannelCloseIsNormal(iceFailRef.get() != null)) {
                        close("cierre del canal de datos")
                    } else if (!endController.hasConnected()) {
                        iceFailRef.compareAndSet(null, "canal de datos cerrado antes de conectar")
                        connectedLatch.countDown()
                        endController.onClosed("canal de datos")
                    } else {
                        endController.onClosed("canal de datos")
                    }
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer) {
                // Callback JNI: ninguna excepcion puede escapar.
                runCatching {
                    // Nunca registrar texto de usuario; solo el tipo de evento.
                    val bytes = ByteArray(buffer.data.remaining())
                    buffer.data.get(bytes)
                    dispatcher.onMessage(String(bytes, StandardCharsets.UTF_8))
                }
            }
        })
    }

    override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit

    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
        Log.i(LiveWebRtcSession.TAG, "ICE state=$state")
        when (state) {
            PeerConnection.IceConnectionState.CONNECTED,
            PeerConnection.IceConnectionState.COMPLETED,
            -> {
                endController.onConnected()
                connectedLatch.countDown()
            }
            PeerConnection.IceConnectionState.FAILED -> {
                iceFailRef.compareAndSet(null, "ICE failed")
                connectedLatch.countDown()
                endController.onFailed("ICE failed")
            }
            PeerConnection.IceConnectionState.DISCONNECTED ->
                endController.onDisconnected("ICE")
            PeerConnection.IceConnectionState.CLOSED -> {
                if (!endController.hasConnected()) {
                    iceFailRef.compareAndSet(null, "ICE closed antes de conectar")
                    connectedLatch.countDown()
                }
                endController.onClosed("ICE")
            }
            else -> Unit
        }
    }

    override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
        Log.i(LiveWebRtcSession.TAG, "PC state=$newState")
        when (newState) {
            PeerConnection.PeerConnectionState.CONNECTED -> {
                endController.onConnected()
                connectedLatch.countDown()
            }
            PeerConnection.PeerConnectionState.FAILED -> {
                iceFailRef.compareAndSet(null, "PeerConnection failed")
                connectedLatch.countDown()
                endController.onFailed("PeerConnection failed")
            }
            PeerConnection.PeerConnectionState.DISCONNECTED ->
                endController.onDisconnected("PeerConnection")
            PeerConnection.PeerConnectionState.CLOSED -> {
                if (!endController.hasConnected()) {
                    iceFailRef.compareAndSet(null, "PeerConnection closed antes de conectar")
                    connectedLatch.countDown()
                }
                endController.onClosed("PeerConnection")
            }
            else -> Unit
        }
    }

    override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
        Log.i(LiveWebRtcSession.TAG, "ICE gathering=$state")
        gatherGate.onGatheringState(state)
    }

    override fun onIceCandidate(candidate: IceCandidate?) {
        if (candidate != null) gatherGate.onCandidate(candidate, gatheredCandidates)
    }
    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
    override fun onAddStream(stream: MediaStream?) = Unit
    override fun onRemoveStream(stream: MediaStream?) = Unit

    override fun onDataChannel(dc: DataChannel?) {
        // Callback JNI: nada puede escapar hacia WebRTC.
        runCatching {
            if (dc == null) return
            adoptServerChannel(
                dc = dc,
                usesCoreCap = usesCoreCap,
                liveProvider = liveProvider,
            ) { adopted ->
                attachChannel(adopted, fromServer = true)
            }
        }.onFailure { error ->
            Log.w(LiveWebRtcSession.TAG, "onDataChannel fallo: ${error.javaClass.simpleName}")
        }
    }
    override fun onRenegotiationNeeded() = Unit

    override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
        val track = receiver?.track() ?: return
        remoteTrackRef.set(track)
        // Ya estamos en el hilo de señalización: la pista
        // nueva recibe el valor vigente aquí mismo, sin
        // candado y antes de volver; luego se pide una pasada
        // por si algo cambió entretanto.
        trialPlayout.applyToNewTarget { enabled -> track.setEnabled(enabled) }
        Log.i(LiveWebRtcSession.TAG, "pista remota enabled=${trialPlayout.isEffective()}")
    }
}
