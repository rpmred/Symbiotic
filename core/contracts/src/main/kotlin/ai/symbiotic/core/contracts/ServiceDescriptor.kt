package ai.symbiotic.core.contracts

import kotlinx.serialization.Serializable

@Serializable
enum class RolloutPhase(val title: String) {
  CORE_TRIAD("Phase 1 · Core Triad"),
  PHONE_INTERFACE("Phase 2 · Phone Interface"),
  FRONTIER_EXPERIMENT("Phase 3 · Frontier"),
}

@Serializable
enum class ExecutionLocality {
  REMOTE_HOST,
  ON_DEVICE,
  RESEARCH_PENDING,
}

@Serializable
enum class CapabilityKind {
  SPEECH_SYNTHESIS,
  SPEECH_RECOGNITION,
  KNOWLEDGE,
  MEDIA_GRAPH,
  REALTIME_DUPLEX,
  VIDEO_AVATAR,
  VIDEO_FRAME_TRANSFORM,
}

@Serializable
enum class ServiceKind(
  val id: String,
  val displayName: String,
  val shortRole: String,
  val phase: RolloutPhase,
  val locality: ExecutionLocality,
  val defaultPort: Int?,
  val defaultWsPath: String?,
  val capabilities: Set<CapabilityKind>,
  val upstreamRepo: String,
  val hardwareNote: String,
  val supportsBearerAuth: Boolean = false,
) {
  VOICEBOX(
    id = "voicebox",
    displayName = "Voicebox",
    shortRole = "Local dictation, transcription, and TTS",
    phase = RolloutPhase.CORE_TRIAD,
    locality = ExecutionLocality.REMOTE_HOST,
    defaultPort = 17493,
    defaultWsPath = null,
    capabilities = setOf(CapabilityKind.SPEECH_SYNTHESIS, CapabilityKind.SPEECH_RECOGNITION),
    upstreamRepo = "https://github.com/jamiepine/voicebox",
    hardwareNote = "Apple Silicon MLX/MPS, CUDA, ROCm, or CPU host",
  ),
  OPEN_NOTEBOOK(
    id = "open_notebook",
    displayName = "Open Notebook",
    shortRole = "Document research, RAG, and podcasts",
    phase = RolloutPhase.CORE_TRIAD,
    locality = ExecutionLocality.REMOTE_HOST,
    defaultPort = 5055,
    defaultWsPath = null,
    capabilities = setOf(CapabilityKind.KNOWLEDGE),
    upstreamRepo = "https://github.com/lfnovo/open-notebook",
    hardwareNote = "Laptop or server with SurrealDB + local model providers",
    supportsBearerAuth = true,
  ),
  COMFY_UI(
    id = "comfyui",
    displayName = "ComfyUI",
    shortRole = "Node-graph image and video workflows",
    phase = RolloutPhase.CORE_TRIAD,
    locality = ExecutionLocality.REMOTE_HOST,
    defaultPort = 8188,
    defaultWsPath = "/ws",
    capabilities = setOf(CapabilityKind.MEDIA_GRAPH),
    upstreamRepo = "https://github.com/Comfy-Org/ComfyUI",
    hardwareNote = "MPS on Apple Silicon or CUDA GPU workstation",
  ),
  AIRI(
    id = "airi",
    displayName = "AIRI",
    shortRole = "Cross-device voice companion bus",
    phase = RolloutPhase.PHONE_INTERFACE,
    locality = ExecutionLocality.REMOTE_HOST,
    defaultPort = 6121,
    defaultWsPath = "/ws",
    capabilities = setOf(CapabilityKind.REALTIME_DUPLEX),
    upstreamRepo = "https://github.com/moeru-ai/airi",
    hardwareNote = "Node/TS server-runtime with WebSocket event bus",
    supportsBearerAuth = true,
  ),
  XYBRID(
    id = "xybrid",
    displayName = "Xybrid",
    shortRole = "Offline on-device phone inference",
    phase = RolloutPhase.PHONE_INTERFACE,
    locality = ExecutionLocality.ON_DEVICE,
    defaultPort = null,
    defaultWsPath = null,
    capabilities = setOf(CapabilityKind.SPEECH_SYNTHESIS, CapabilityKind.SPEECH_RECOGNITION),
    upstreamRepo = "https://github.com/xybrid-ai/xybrid",
    hardwareNote = "Runs natively on Android ARM64 via Rust + ONNX Runtime (minSdk 29)",
  ),
  SOPHON_REALTIME(
    id = "sophon_realtime",
    displayName = "Sophon-Realtime",
    shortRole = "Interruptible full-duplex voice",
    phase = RolloutPhase.FRONTIER_EXPERIMENT,
    locality = ExecutionLocality.REMOTE_HOST,
    defaultPort = 8780,
    defaultWsPath = "/v1/realtime",
    capabilities = setOf(CapabilityKind.REALTIME_DUPLEX),
    upstreamRepo = "https://github.com/adventists-ai/sophon-realtime",
    hardwareNote = "v2 MLX needs ~23 GB unified RAM on Apple Silicon, or CUDA GPU via vLLM-Omni",
    supportsBearerAuth = true,
  ),
  LOCAVATAR(
    id = "locavatar",
    displayName = "LocAvatar",
    shortRole = "Generative real-time video avatars",
    phase = RolloutPhase.FRONTIER_EXPERIMENT,
    locality = ExecutionLocality.REMOTE_HOST,
    defaultPort = 8894,
    defaultWsPath = null,
    capabilities = setOf(CapabilityKind.VIDEO_AVATAR),
    upstreamRepo = "https://github.com/locraftapp/locavatar",
    hardwareNote = "24 GB+ Apple Silicon unified memory (MLX) or RTX 4090/5090 CUDA",
  ),
  STREAMING_SWAP(
    id = "streaming_swap",
    displayName = "StreamingSwap",
    shortRole = "Custom live video transformation",
    phase = RolloutPhase.FRONTIER_EXPERIMENT,
    locality = ExecutionLocality.RESEARCH_PENDING,
    defaultPort = 8900,
    defaultWsPath = "/ws/transform",
    supportsBearerAuth = true,
    capabilities = setOf(CapabilityKind.VIDEO_FRAME_TRANSFORM),
    upstreamRepo = "https://github.com/aim-uofa/StreamingSwap",
    hardwareNote = "RTX 4090 (~20 fps); upstream repository currently contains paper/README only",
  ),
}

@Serializable
data class ServiceNodeConfig(
  val kind: ServiceKind,
  val baseUrl: String,
  val authToken: String = "",
  val enabled: Boolean = true,
  val preferredModelId: String = "",
  val transcriptionModelId: String = "",
)

@Serializable
enum class RoutingPolicy(val label: String) {
  PREFER_HOST_FALLBACK_ON_DEVICE("Host first, Xybrid offline fallback"),
  HOST_ONLY("Remote host only"),
  ON_DEVICE_ONLY("On-device Xybrid only"),
}
