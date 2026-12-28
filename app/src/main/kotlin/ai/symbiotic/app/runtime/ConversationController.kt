package ai.symbiotic.app.runtime

import ai.symbiotic.app.audio.AndroidAudioBridge
import ai.symbiotic.app.audio.StreamingSpeaker
import ai.symbiotic.core.contracts.mesh.ConversationConfig
import ai.symbiotic.core.contracts.mesh.ConversationInput
import ai.symbiotic.core.contracts.mesh.ConversationOutput
import ai.symbiotic.core.contracts.mesh.ExecutionLocation
import ai.symbiotic.core.contracts.mesh.LiveSession
import ai.symbiotic.core.contracts.mesh.MeshClient
import ai.symbiotic.core.contracts.mesh.PrivacyScope
import ai.symbiotic.core.contracts.mesh.SessionAdmission
import ai.symbiotic.core.contracts.mesh.SessionOptions
import ai.symbiotic.core.contracts.mesh.VoiceConversation
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ConversationState(
  val open: Boolean = false,
  val listening: Boolean = false,
  /** Finished lines, newest last. */
  val lines: List<String> = emptyList(),
  /** The reply as it is being written. */
  val reply: String = "",
)

/** One spoken conversation: microphone in, voice out, and a way to talk over the reply. */
class ConversationController(
  private val client: MeshClient,
  private val audio: AndroidAudioBridge,
  private val scope: CoroutineScope,
) {
  private val _state = MutableStateFlow(ConversationState())
  val state: StateFlow<ConversationState> = _state.asStateFlow()

  private var session: LiveSession<ConversationInput, ConversationOutput>? = null
  private var microphone: Job? = null

  /** With only [ExecutionLocation.ON_DEVICE] allowed, nothing that is said leaves the phone. */
  suspend fun open(location: ExecutionLocation) {
    check(session == null) { "A conversation is already open" }
    val private = location == ExecutionLocation.ON_DEVICE
    val admission = client.openSession(
      VoiceConversation,
      ConversationConfig(),
      SessionOptions(
        callerId = "conversation",
        allowedLocations = listOf(location),
        inlineScope = if (private) PrivacyScope.DEVICE_ONLY else PrivacyScope.PAIRED_PEER_ALLOWED,
        owner = scope.coroutineContext[Job],
      ),
    )
    val opened = when (admission) {
      is SessionAdmission.Opened -> admission.session
      is SessionAdmission.Overloaded -> error("The host is busy (${admission.scope})")
      is SessionAdmission.Rejected -> error(admission.reason)
    }
    session = opened
    _state.value = ConversationState(open = true)
    scope.launch { follow(opened) }
  }

  private suspend fun follow(session: LiveSession<ConversationInput, ConversationOutput>) {
    val speaker = StreamingSpeaker()
    val speech = Channel<Pair<Long, ConversationOutput.Speech>>(Channel.UNLIMITED)
    val playback = scope.launch {
      for ((epoch, sound) in speech) {
        // Playback runs behind the session, so speech from before an interruption is dropped here too.
        if (epoch != session.telemetry.epoch) continue
        try {
          speaker.play(sound.pcm16, sound.sampleRateHz)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          line("The reply could not be played: ${e.message}")
        }
      }
    }
    silence = speaker::silence
    try {
      session.output.collect { packet ->
        when (val output = packet.value) {
          is ConversationOutput.Heard -> line("You: ${output.text}")
          is ConversationOutput.Token -> _state.update { it.copy(reply = it.reply + output.text) }
          is ConversationOutput.Speech -> speech.send(packet.epoch to output)
          is ConversationOutput.TurnDone -> {
            _state.update { it.copy(reply = "") }
            line("Reply: ${output.reply}")
          }
          is ConversationOutput.TurnFailed -> {
            _state.update { it.copy(reply = "") }
            line("The turn failed: ${output.message}")
          }
        }
      }
      line("Ended: ${session.awaitEnd().endReason}")
    } finally {
      silence = {}
      playback.cancel()
      speaker.release()
      if (this.session === session) this.session = null
      microphone?.cancel()
      _state.update { it.copy(open = false, listening = false, reply = "") }
    }
  }

  @Volatile
  private var silence: () -> Unit = {}

  /** Starts listening. Talking over a reply stops it. */
  suspend fun listen() {
    val live = current()
    if (microphone?.isActive == true) return
    interrupt()
    _state.update { it.copy(listening = true) }
    microphone = scope.launch {
      try {
        audio.microphone().collect { live.send(ConversationInput.Audio(it), nowUs()) }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        line(e.message ?: "The microphone stopped")
      } finally {
        _state.update { it.copy(listening = false) }
      }
    }
  }

  suspend fun finishSpeaking() {
    microphone?.cancelAndJoin()
    microphone = null
    session?.send(ConversationInput.EndOfSpeech, nowUs())
  }

  suspend fun say(text: String) {
    line("You: $text")
    current().send(ConversationInput.Text(text), nowUs())
  }

  suspend fun interrupt() {
    current().interrupt()
    silence()
    _state.update { it.copy(reply = "") }
  }

  suspend fun close() {
    microphone?.cancelAndJoin()
    session?.close()
    session = null
  }

  private fun current() = checkNotNull(session) { "Start a conversation first" }

  private fun nowUs() = SystemClock.elapsedRealtimeNanos() / 1_000

  private fun line(text: String) = _state.update { it.copy(lines = (it.lines + text).takeLast(MAX_LINES)) }

  private companion object {
    const val MAX_LINES = 30
  }
}
