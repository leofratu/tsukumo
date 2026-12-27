package app.tsukumo.live.webrtc

import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.ExecutorService
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.atomic.AtomicReference

/**
 * Lo que una sesión crea y hay que soltar al terminar. Cada campo se llena al
 * crearse el recurso; [release] suelta lo que haya, en orden fijo y en el hilo
 * que la llama. Un fallo al soltar uno no detiene a los siguientes.
 */
internal class LiveResources(
    private val dataChannelGuard: DataChannelGuard,
    private val communicationAudio: CommunicationAudio,
    private val remoteTrackRef: AtomicReference<MediaStreamTrack?>,
) {
    var factory: PeerConnectionFactory? = null
    var adm: JavaAudioDeviceModule? = null
    var peerConnection: PeerConnection? = null
    var audioSource: AudioSource? = null
    var audioTrack: AudioTrack? = null
    var endScheduler: ScheduledExecutorService? = null
    var toolExecutor: ExecutorService? = null
    var toolRelay: ToolRelay? = null
    var renewExecutor: ExecutorService? = null
    var trialPlayout: TrialAudioPlayout? = null

    fun release() {
        // Cierra el carril del playout antes de soltar la pista: la
        // silencia, suelta el target y termina el ejecutor para que
        // ningún setEnabled llegue después de dispose().
        runCatching { trialPlayout?.close() }
        runCatching { remoteTrackRef.get()?.setEnabled(false) }
        runCatching { audioTrack?.setEnabled(false) }
        runCatching { audioTrack?.dispose() }
        runCatching { audioSource?.dispose() }
        val tools = toolExecutor
        dataChannelGuard.retire {
            runCatching { toolRelay?.close() }
            runCatching { tools?.shutdownNow() }
        }
        runCatching { peerConnection?.close() }
        runCatching { peerConnection?.dispose() }
        runCatching { factory?.dispose() }
        runCatching { adm?.release() }
        communicationAudio.restore()
        runCatching { renewExecutor?.shutdownNow() }
        runCatching { endScheduler?.shutdownNow() }
    }
}
