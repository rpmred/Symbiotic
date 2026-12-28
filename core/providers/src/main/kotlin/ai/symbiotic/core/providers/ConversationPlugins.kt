package ai.symbiotic.core.providers

import ai.symbiotic.core.contracts.DuplexEvent
import ai.symbiotic.core.contracts.RealtimeDuplexCapability
import ai.symbiotic.core.contracts.ServiceNodeConfig
import ai.symbiotic.core.contracts.mesh.ArtifactRef
import ai.symbiotic.core.contracts.mesh.ArtifactStore
import ai.symbiotic.core.contracts.mesh.ChatMessage
import ai.symbiotic.core.contracts.mesh.ChatRole
import ai.symbiotic.core.contracts.mesh.ConversationConfig
import ai.symbiotic.core.contracts.mesh.ConversationInput
import ai.symbiotic.core.contracts.mesh.ConversationOutput
import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.ExecutionLocation
import ai.symbiotic.core.contracts.mesh.GenerateText
import ai.symbiotic.core.contracts.mesh.GenerateTextInput
import ai.symbiotic.core.contracts.mesh.JobPriority
import ai.symbiotic.core.contracts.mesh.LiveSessionSpec
import ai.symbiotic.core.contracts.mesh.MeshClient
import ai.symbiotic.core.contracts.mesh.Operation
import ai.symbiotic.core.contracts.mesh.Packet
import ai.symbiotic.core.contracts.mesh.PersistenceClass
import ai.symbiotic.core.contracts.mesh.RequestOptions
import ai.symbiotic.core.contracts.mesh.Synthesize
import ai.symbiotic.core.contracts.mesh.SynthesizeInput
import ai.symbiotic.core.contracts.mesh.Transcribe
import ai.symbiotic.core.contracts.mesh.TranscribeInput
import ai.symbiotic.core.contracts.mesh.VoiceConversation
import ai.symbiotic.core.contracts.mesh.WavAudio
import ai.symbiotic.core.contracts.mesh.orThrow
import ai.symbiotic.core.contracts.mesh.readBytes
import ai.symbiotic.core.spi.ArtifactAccess
import ai.symbiotic.core.spi.BundleOrigin
import ai.symbiotic.core.spi.CancelSignal
import ai.symbiotic.core.spi.InventorySource
import ai.symbiotic.core.spi.LiveModel
import ai.symbiotic.core.spi.LoadConfig
import ai.symbiotic.core.spi.LoadedModel
import ai.symbiotic.core.spi.PluginResult
import ai.symbiotic.core.spi.ProbeLevel
import ai.symbiotic.core.spi.ProbeVerdict
import ai.symbiotic.core.spi.RuntimePlugin
import ai.symbiotic.core.spi.VerifiedBundle
import ai.symbiotic.core.spi.write
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Shared by providers that only run live sessions. */
internal abstract class SessionOnlyModel(bundle: VerifiedBundle, override val actualBackend: String) : LiveModel {
  override val bundleDigest = bundle.digest
  override val estimatedFootprintBytes = 0L

  override suspend fun <I : Any, D : Any, O : Any> execute(
    operation: Operation<I, D, O>,
    input: I,
    artifacts: ArtifactAccess,
    emitDelta: suspend (D) -> Unit,
    cancelSignal: CancelSignal,
  ): PluginResult<O> = error("This provider only runs live sessions")

  override suspend fun unload() = Unit

  @Suppress("UNCHECKED_CAST")
  final override suspend fun <Cfg : Any, InPkt : Any, OutPkt : Any> stream(
    spec: LiveSessionSpec<Cfg, InPkt, OutPkt>,
    config: Cfg,
    input: Flow<Packet<InPkt>>,
    currentEpoch: () -> Long,
    artifacts: ArtifactAccess,
    emit: suspend (Packet<OutPkt>) -> Unit,
    cancelSignal: CancelSignal,
  ) = converse(
    config as ConversationConfig,
    input as Flow<Packet<ConversationInput>>,
    currentEpoch,
    artifacts,
    emit as suspend (Packet<ConversationOutput>) -> Unit,
    cancelSignal,
  )

  abstract suspend fun converse(
    config: ConversationConfig,
    input: Flow<Packet<ConversationInput>>,
    currentEpoch: () -> Long,
    artifacts: ArtifactAccess,
    emit: suspend (Packet<ConversationOutput>) -> Unit,
    cancelSignal: CancelSignal,
  )
}

/**
 * Spoken turns built from ordinary jobs, so every stage takes its slot from the host's arbiter.
 * It works offline whenever the three stages do.
 */
class ConversationPipelinePlugin(
  private val client: MeshClient,
  private val store: ArtifactStore,
) : RuntimePlugin {
  override val pluginId = PLUGIN_ID
  override val supportedOperations = emptySet<String>()
  override val supportedSessions = setOf(VoiceConversation.id)

  override suspend fun probe(bundle: VerifiedBundle, level: ProbeLevel) = ProbeVerdict.Pass

  override suspend fun load(bundle: VerifiedBundle, config: LoadConfig): LoadedModel = Pipeline(bundle)

  private inner class Pipeline(bundle: VerifiedBundle) : SessionOnlyModel(bundle, "pipeline") {
    override suspend fun converse(
      config: ConversationConfig,
      input: Flow<Packet<ConversationInput>>,
      currentEpoch: () -> Long,
      artifacts: ArtifactAccess,
      emit: suspend (Packet<ConversationOutput>) -> Unit,
      cancelSignal: CancelSignal,
    ): Unit = coroutineScope {
      val session = UUID.randomUUID().toString()
      val history = mutableListOf<ChatMessage>()
      val speech = ByteArrayOutputStream()
      var speechEpoch = 0L
      var turn: Job? = null
      val root = coroutineContext[Job]!!
      cancelSignal.onCancel { root.cancel(CancellationException("The session closed")) }.use {
        input.collect { packet ->
          if (packet.epoch != speechEpoch) {
            speech.reset()
            speechEpoch = packet.epoch
          }
          val message = packet.value
          if (message is ConversationInput.Audio) {
            speech.write(message.pcm16)
            return@collect
          }
          // One turn at a time. A new utterance in the same epoch waits for the last reply.
          turn?.join()
          val audio = speech.toByteArray().takeIf { message is ConversationInput.EndOfSpeech }
          speech.reset()
          turn = launch {
            val work = launch {
              Turn(session, packet, config, history, artifacts, emit).run(audio, (message as? ConversationInput.Text)?.text)
            }
            while (work.isActive) {
              if (currentEpoch() != packet.epoch) work.cancelAndJoin() else delay(EPOCH_POLL_MS)
            }
          }
        }
        turn?.join()
      }
      Unit
    }
  }

  private inner class Turn(
    private val session: String,
    private val packet: Packet<ConversationInput>,
    private val config: ConversationConfig,
    private val history: MutableList<ChatMessage>,
    private val artifacts: ArtifactAccess,
    private val emit: suspend (Packet<ConversationOutput>) -> Unit,
  ) {
    private val turnId = UUID.randomUUID().toString()

    suspend fun run(audio: ByteArray?, text: String?) {
      try {
        val heard = text ?: transcribe(audio ?: return) ?: return
        val messages = listOf(ChatMessage(ChatRole.SYSTEM, config.systemPrompt)) + history + ChatMessage(ChatRole.USER, heard)
        val reply = stage(
          "reply", GenerateText, GenerateTextInput(messages, maxOutputTokens = config.maxOutputTokens),
        ) { send(ConversationOutput.Token(it)) }.text
        sentences(reply).forEachIndexed { i, sentence -> speak(i, sentence) }
        // An interrupted turn never reaches this line, so it leaves no trace in the context.
        history += ChatMessage(ChatRole.USER, heard)
        history += ChatMessage(ChatRole.ASSISTANT, reply)
        send(ConversationOutput.TurnDone(reply))
      } catch (e: CancellationException) {
        throw e
      } catch (e: IllegalStateException) {
        send(ConversationOutput.TurnFailed(e.message ?: "The turn failed"))
      }
    }

    private suspend fun transcribe(pcm: ByteArray): String? {
      if (pcm.isEmpty()) return null
      val ref: ArtifactRef = artifacts.write(WavAudio.MIME_TYPE, WavAudio(SPEECH_RATE, pcm).encode())
      val text = stage("hear", Transcribe, TranscribeInput(ref, config.languageHint)) {}.text.trim()
      send(ConversationOutput.Heard(text))
      return text.ifEmpty { null }
    }

    private suspend fun speak(index: Int, sentence: String) {
      var streamed = false
      val output = stage("speak-$index", Synthesize, SynthesizeInput(sentence, config.voiceId)) {
        streamed = true
        send(ConversationOutput.Speech(it.sampleRateHz, it.pcm16))
      }
      if (streamed) return
      val wav = WavAudio.decode(store.readBytes(output.audio)) ?: error("The voice returned ${output.audio.mimeType}, not PCM")
      wav.pcm16.asIterable().chunked(wav.sampleRateHz / 5 * 2).forEach {
        send(ConversationOutput.Speech(wav.sampleRateHz, it.toByteArray()))
      }
    }

    private suspend fun <I : Any, D : Any, O : Any> stage(
      name: String,
      operation: Operation<I, D, O>,
      input: I,
      onDelta: suspend (D) -> Unit,
    ): O = coroutineScope {
      val options = RequestOptions(
        callerId = "conversation:$session",
        idempotencyKey = "$turnId/$name",
        priority = JobPriority.INTERACTIVE,
        persistence = PersistenceClass.PROCESS_BOUND,
      )
      val job = client.submit(operation, input, options).orThrow()
      try {
        val deltas = launch { job.deltas().collect { onDelta(it) } }
        val outcome = job.await()
        deltas.join()
        outcome.orThrow().value
      } catch (e: CancellationException) {
        withContext(NonCancellable) { job.cancel() }
        throw e
      }
    }

    private suspend fun send(output: ConversationOutput) = emit(Packet(packet.epoch, packet.timestampUs, output))
  }

  companion object {
    const val PLUGIN_ID = "symbiotic.conversation"
    private const val SPEECH_RATE = 16_000
    private const val EPOCH_POLL_MS = 10L

    /** Listed separately from the plugin, because the plugin needs the host that lists it. */
    private val BUNDLE = VerifiedBundle(
      digest = Digest.ofParts(PLUGIN_ID, "1"),
      displayName = "Voice conversation 1",
      origin = BundleOrigin.BUILT_IN,
      pluginIds = setOf(PLUGIN_ID),
      operations = setOf(VoiceConversation.id),
      footprintBytes = 0,
      diskBytes = 0,
    )

    val inventory = object : InventorySource {
      override val sourceId = "pipelines"

      override suspend fun bundles() = listOf(BUNDLE)
    }

    internal fun sentences(text: String): List<String> =
      text.split(Regex("(?<=[.!?。！？])\\s+")).map { it.trim() }.filter { it.isNotEmpty() }
  }
}

/** A full-duplex voice endpoint the user configured, such as Sophon-Realtime. */
class RemoteDuplexPlugin(
  private val adapter: RealtimeDuplexCapability,
  private val config: () -> ServiceNodeConfig,
) : RuntimePlugin {
  override val pluginId = adapter.kind.id
  override val supportedOperations = emptySet<String>()
  override val supportedSessions = setOf(VoiceConversation.id)
  override val location = ExecutionLocation.CONFIGURED_SERVICE

  override suspend fun probe(bundle: VerifiedBundle, level: ProbeLevel) = adapter.verdict(config())

  override suspend fun load(bundle: VerifiedBundle, config: LoadConfig): LoadedModel =
    object : SessionOnlyModel(bundle, "remote ${adapter.kind.displayName}") {
      override suspend fun converse(
        config: ConversationConfig,
        input: Flow<Packet<ConversationInput>>,
        currentEpoch: () -> Long,
        artifacts: ArtifactAccess,
        emit: suspend (Packet<ConversationOutput>) -> Unit,
        cancelSignal: CancelSignal,
      ) = relay(input, currentEpoch, emit, cancelSignal)
    }

  private suspend fun relay(
    input: Flow<Packet<ConversationInput>>,
    currentEpoch: () -> Long,
    emit: suspend (Packet<ConversationOutput>) -> Unit,
    signal: CancelSignal,
  ) = coroutineScope {
    val session = adapter.openSession(config())
    val root = coroutineContext[Job]!!
    // The server labels nothing with our epoch. After an interrupt, output counts as stale until
    // the server confirms that the cancelled response ended.
    val lock = Mutex()
    var seen = currentEpoch()
    var serverEpoch = seen
    var responding = false

    /** Passes an interruption on once. It has to reach the server before anything the user says next. */
    suspend fun followEpoch() = lock.withLock {
      val now = currentEpoch()
      if (now != seen) {
        seen = now
        // A quiet server confirms nothing, so the new epoch starts at once.
        if (!responding) serverEpoch = now
        session.interrupt()
      }
    }

    /** The epoch that output arriving now belongs to. */
    suspend fun outputEpoch(startsResponse: Boolean) = lock.withLock {
      if (startsResponse) responding = true
      serverEpoch
    }

    /** Ends the server's response and returns the epoch that it belonged to. */
    suspend fun endResponse() = lock.withLock {
      serverEpoch.also {
        serverEpoch = currentEpoch()
        responding = false
      }
    }

    try {
      signal.onCancel { root.cancel(CancellationException("The session closed")) }.use {
        val events = launch {
          val reply = StringBuilder()
          session.events.collect { event ->
            val output = when (event) {
              is DuplexEvent.TextChunk -> ConversationOutput.Token(event.text).also { reply.append(event.text) }
              is DuplexEvent.AudioChunk -> ConversationOutput.Speech(event.sampleRateHz, event.pcmBytes)
              is DuplexEvent.ProtocolFrame -> when (event.eventType) {
                "response.done", "response.cancelled" -> {
                  val done = ConversationOutput.TurnDone(reply.toString())
                  reply.clear()
                  emit(Packet(endResponse(), 0, done))
                  null
                }
                "error" -> ConversationOutput.TurnFailed(event.payloadJson.take(200))
                else -> null
              }
              is DuplexEvent.Disconnected -> error("The endpoint disconnected: ${event.reason ?: "closed"}")
              is DuplexEvent.Connected -> null
            }
            if (output != null) {
              val startsResponse = event is DuplexEvent.TextChunk || event is DuplexEvent.AudioChunk
              emit(Packet(outputEpoch(startsResponse), 0, output))
            }
          }
        }
        val interrupts = launch {
          while (isActive) {
            followEpoch()
            delay(10)
          }
        }
        input.collect { packet ->
          followEpoch()
          when (val message = packet.value) {
            is ConversationInput.Audio -> session.sendAudioPcm(message.pcm16)
            is ConversationInput.Text -> {
              lock.withLock { responding = true }
              session.sendText(message.text)
            }
            // The server detects the end of speech itself.
            ConversationInput.EndOfSpeech -> Unit
          }
        }
        interrupts.cancel()
        events.cancel()
      }
    } finally {
      withContext(NonCancellable) { runCatching { session.close() } }
    }
  }
}
