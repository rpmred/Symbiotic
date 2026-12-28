package ai.symbiotic.core.contracts

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

/** Base contract implemented by every Symbiotic service adapter. */
interface SymbioticServiceAdapter {
  val kind: ServiceKind

  /** Executes a live health & capability probe against the real configured node or local runtime. */
  suspend fun probe(config: ServiceNodeConfig): ServiceHealth
}

// ---------------------------------------------------------------------------
// 1. Speech Synthesis (Voicebox, Xybrid)
// ---------------------------------------------------------------------------

@Serializable
data class VoiceDescriptor(
  val id: String,
  val name: String,
  val provider: ServiceKind,
  val engine: String? = null,
  val language: String? = null,
)

@Serializable
data class SpeechSynthesisRequest(
  val text: String,
  val voiceId: String? = null,
  val model: String? = null,
  val responseFormat: String = "wav",
  val speed: Float = 1.0f,
  val instructions: String? = null,
)

data class AudioPayload(
  val bytes: ByteArray,
  val mimeType: String,
  val sampleRateHz: Int? = null,
  /** Null when a provider that is not one of the named services produced it, such as Android's own voice. */
  val provider: ServiceKind?,
  val voiceId: String? = null,
) {
  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is AudioPayload) return false
    return bytes.contentEquals(other.bytes) &&
      mimeType == other.mimeType &&
      sampleRateHz == other.sampleRateHz &&
      provider == other.provider &&
      voiceId == other.voiceId
  }

  override fun hashCode(): Int {
    var result = bytes.contentHashCode()
    result = 31 * result + mimeType.hashCode()
    result = 31 * result + (sampleRateHz ?: 0)
    result = 31 * result + provider.hashCode()
    result = 31 * result + (voiceId?.hashCode() ?: 0)
    return result
  }
}

interface SpeechSynthesisCapability : SymbioticServiceAdapter {
  suspend fun listVoices(config: ServiceNodeConfig): List<VoiceDescriptor>

  suspend fun synthesize(config: ServiceNodeConfig, request: SpeechSynthesisRequest): AudioPayload
}

// ---------------------------------------------------------------------------
// 2. Speech Recognition / Dictation (Voicebox, Xybrid)
// ---------------------------------------------------------------------------

@Serializable
data class TranscriptSegment(
  val startSeconds: Double,
  val endSeconds: Double,
  val text: String,
)

@Serializable
data class TranscriptResult(
  val text: String,
  val language: String? = null,
  val segments: List<TranscriptSegment> = emptyList(),
  val provider: ServiceKind?,
)

interface SpeechRecognitionCapability : SymbioticServiceAdapter {
  suspend fun transcribe(
    config: ServiceNodeConfig,
    audioBytes: ByteArray,
    fileName: String = "dictation.wav",
    mimeType: String = "audio/wav",
    language: String? = null,
    model: String? = null,
  ): TranscriptResult
}

// ---------------------------------------------------------------------------
// 3. Knowledge / Document Research (Open Notebook)
// ---------------------------------------------------------------------------

@Serializable
data class NotebookSummary(
  val id: String,
  val name: String,
  val description: String = "",
  val archived: Boolean = false,
)

@Serializable
data class SourceIngestRequest(
  val notebookId: String,
  val title: String,
  val content: String,
  val sourceType: String = "text",
)

@Serializable
data class SourceSummary(
  val id: String,
  val title: String,
  val status: String? = null,
)

@Serializable
data class KnowledgeSearchHit(
  val id: String,
  val title: String,
  val snippet: String,
  val score: Double? = null,
)

interface KnowledgeCapability : SymbioticServiceAdapter {
  suspend fun listNotebooks(config: ServiceNodeConfig): List<NotebookSummary>

  suspend fun createNotebook(
    config: ServiceNodeConfig,
    name: String,
    description: String = "",
  ): NotebookSummary

  suspend fun addSource(config: ServiceNodeConfig, request: SourceIngestRequest): SourceSummary

  suspend fun search(
    config: ServiceNodeConfig,
    query: String,
    limit: Int = 10,
  ): List<KnowledgeSearchHit>
}

// ---------------------------------------------------------------------------
// 4. Media Graph Execution (ComfyUI)
// ---------------------------------------------------------------------------

@Serializable
data class MediaQueueStatus(
  val runningCount: Int,
  val pendingCount: Int,
)

@Serializable
data class MediaJobSubmission(
  val promptId: String,
  val queuePosition: Int? = null,
)

@Serializable
data class MediaOutputRef(
  val filename: String,
  val subfolder: String = "",
  val type: String = "output",
  val viewUrl: String,
)

sealed interface MediaGraphEvent {
  data class QueueRemaining(val remaining: Int) : MediaGraphEvent

  data class NodeExecuting(val promptId: String?, val nodeId: String?) : MediaGraphEvent

  data class SamplingProgress(val promptId: String?, val value: Int, val max: Int) : MediaGraphEvent

  data class Completed(val promptId: String) : MediaGraphEvent

  data class RawEvent(val type: String, val payload: String) : MediaGraphEvent
}

interface MediaGraphCapability : SymbioticServiceAdapter {
  suspend fun queueStatus(config: ServiceNodeConfig): MediaQueueStatus

  suspend fun submitWorkflow(
    config: ServiceNodeConfig,
    workflowJson: String,
    clientId: String,
  ): MediaJobSubmission

  suspend fun fetchHistoryOutputs(
    config: ServiceNodeConfig,
    promptId: String,
  ): List<MediaOutputRef>

  suspend fun fetchAssetBytes(config: ServiceNodeConfig, ref: MediaOutputRef): ByteArray

  suspend fun uploadImage(
    config: ServiceNodeConfig,
    bytes: ByteArray,
    filename: String,
  ): MediaOutputRef

  suspend fun interrupt(config: ServiceNodeConfig)

  fun observeEvents(config: ServiceNodeConfig, clientId: String): Flow<MediaGraphEvent>
}

// ---------------------------------------------------------------------------
// 5. Realtime Duplex Audio / Companion Bus (Sophon-Realtime, AIRI)
// ---------------------------------------------------------------------------

sealed interface DuplexEvent {
  data class Connected(val endpointUrl: String) : DuplexEvent

  data class TextChunk(val text: String, val source: String? = null) : DuplexEvent

  data class AudioChunk(val pcmBytes: ByteArray, val sampleRateHz: Int) : DuplexEvent

  data class ProtocolFrame(val eventType: String, val payloadJson: String) : DuplexEvent

  data class Disconnected(val reason: String?) : DuplexEvent
}

interface DuplexSession {
  val events: Flow<DuplexEvent>

  suspend fun sendText(text: String)

  suspend fun sendAudioPcm(pcmBytes: ByteArray)

  suspend fun interrupt()

  suspend fun close()
}

interface RealtimeDuplexCapability : SymbioticServiceAdapter {
  suspend fun openSession(config: ServiceNodeConfig, sessionPath: String? = null): DuplexSession
}

// ---------------------------------------------------------------------------
// 6. Generative Video Avatar & Streaming Frame Transform (LocAvatar, StreamingSwap)
// ---------------------------------------------------------------------------

@Serializable
data class WebRtcSdp(
  val type: String,
  val sdp: String,
  val language: String = "en",
)

@Serializable
data class AvatarEngineStatus(
  val ready: Boolean,
  val activeEngine: String? = null,
  val activeVoice: String? = null,
  val gpuInfo: String? = null,
  val rawJson: String = "",
)

interface VideoAvatarCapability : SymbioticServiceAdapter {
  suspend fun status(config: ServiceNodeConfig): AvatarEngineStatus

  suspend fun negotiateWebRtc(config: ServiceNodeConfig, offer: WebRtcSdp): WebRtcSdp

  suspend fun uploadPortrait(
    config: ServiceNodeConfig,
    imageBytes: ByteArray,
    filename: String = "portrait.png",
  ): String

  suspend fun selectEngine(config: ServiceNodeConfig, engine: String)

  suspend fun selectVoice(config: ServiceNodeConfig, voice: String)
}

interface VideoFrameTransformCapability : SymbioticServiceAdapter {
  val isUpstreamRuntimeReleased: Boolean

  /** One binary JPEG request followed by one binary JPEG response, in order. */
  fun transform(config: ServiceNodeConfig, frames: Flow<ByteArray>): Flow<ByteArray>
}
