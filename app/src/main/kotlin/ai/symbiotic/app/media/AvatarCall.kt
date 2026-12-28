package ai.symbiotic.app.media

import ai.symbiotic.core.contracts.ServiceNodeConfig
import ai.symbiotic.core.contracts.VideoAvatarCapability
import ai.symbiotic.core.contracts.WebRtcSdp
import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import org.webrtc.*

/** LocAvatar uses one complete offer (no trickle ICE), a microphone and an avatar data channel. */
class AvatarCall(private val context: Context) {
  companion object {
    @Volatile private var initialized = false
    @Synchronized private fun initialize(context: Context) {
      if (initialized) return
      PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
        .createInitializationOptions())
      initialized = true
    }
  }

  private class Description : SdpObserver {
    val result = CompletableDeferred<SessionDescription?>()
    override fun onCreateSuccess(sdp: SessionDescription) { result.complete(sdp) }
    override fun onSetSuccess() { result.complete(null) }
    override fun onCreateFailure(reason: String) { result.completeExceptionally(IllegalStateException(reason)) }
    override fun onSetFailure(reason: String) = onCreateFailure(reason)
  }

  suspend fun run(
    adapter: VideoAvatarCapability,
    config: ServiceNodeConfig,
    language: String,
    renderer: SurfaceViewRenderer?,
    microphone: Boolean,
    onAnswer: () -> Unit = {},
  ) {
    initialize(context)
    val gathered = CompletableDeferred<Unit>()
    val connected = CompletableDeferred<Unit>()
    val failed = CompletableDeferred<String>()
    val egl = EglBase.create()
    val factory = PeerConnectionFactory.builder()
      .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
      .createPeerConnectionFactory()
    val settings = PeerConnection.RTCConfiguration(emptyList()).apply {
      sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
    }
    val observer = object : PeerConnection.Observer {
      override fun onSignalingChange(state: PeerConnection.SignalingState) {}
      override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {}
      override fun onIceConnectionReceivingChange(receiving: Boolean) {}
      override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
        if (state == PeerConnection.IceGatheringState.COMPLETE) gathered.complete(Unit)
      }
      override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
        if (state == PeerConnection.PeerConnectionState.CONNECTED) connected.complete(Unit)
        if (state == PeerConnection.PeerConnectionState.FAILED || state == PeerConnection.PeerConnectionState.CLOSED) {
          connected.completeExceptionally(IllegalStateException("Avatar connection failed"))
          failed.complete("Avatar session ended")
        }
      }
      override fun onIceCandidate(candidate: IceCandidate) {}
      override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}
      override fun onAddStream(stream: MediaStream) {}
      override fun onRemoveStream(stream: MediaStream) {}
      override fun onDataChannel(channel: DataChannel) {}
      override fun onRenegotiationNeeded() {}
      override fun onTrack(transceiver: RtpTransceiver) {
        val track = transceiver.receiver.track()
        if (track is VideoTrack && renderer != null) track.addSink(renderer)
      }
    }
    var channel: DataChannel? = null
    var source: AudioSource? = null
    var audio: AudioTrack? = null
    var connection: PeerConnection? = null
    try {
      renderer?.init(egl.eglBaseContext, null)
      val peer = checkNotNull(factory.createPeerConnection(settings, observer))
      connection = peer
      val receive = RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
      if (microphone) {
        source = factory.createAudioSource(MediaConstraints())
        audio = factory.createAudioTrack("voice", source)
        peer.addTrack(audio, listOf("conversation"))
      } else {
        peer.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO, receive)
      }
      peer.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO, receive)
      channel = peer.createDataChannel("avatar", DataChannel.Init())
      withTimeout(25_000) {
        val create = Description()
        peer.createOffer(create, MediaConstraints())
        val local = Description()
        peer.setLocalDescription(local, requireNotNull(create.result.await()))
        local.result.await()
        gathered.await()
        val offer = WebRtcSdp("offer", peer.localDescription.description, language)
        val answer = adapter.negotiateWebRtc(config, offer)
        require(answer.type == "answer") { "Expected a WebRTC answer" }
        val remote = Description()
        peer.setRemoteDescription(remote, SessionDescription(SessionDescription.Type.ANSWER, answer.sdp))
        remote.result.await()
        onAnswer()
        connected.await()
      }
      error(failed.await())
    } finally {
      channel?.close()
      channel?.dispose()
      connection?.dispose()
      audio?.dispose()
      source?.dispose()
      factory.dispose()
      renderer?.release()
      egl.release()
    }
  }
}
