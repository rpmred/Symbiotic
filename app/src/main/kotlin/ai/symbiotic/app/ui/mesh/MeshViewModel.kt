package ai.symbiotic.app.ui.mesh

import ai.symbiotic.app.SymbioticContainer
import ai.symbiotic.app.data.PersistedMeshState
import ai.symbiotic.core.contracts.AvatarEngineStatus
import ai.symbiotic.core.contracts.DuplexEvent
import ai.symbiotic.core.contracts.DuplexSession
import ai.symbiotic.core.contracts.KnowledgeSearchHit
import ai.symbiotic.core.contracts.MediaQueueStatus
import ai.symbiotic.core.contracts.NotebookSummary
import ai.symbiotic.core.contracts.RoutingPolicy
import ai.symbiotic.core.contracts.ServiceHealth
import ai.symbiotic.core.contracts.ServiceKind
import ai.symbiotic.core.contracts.ServiceNodeConfig
import ai.symbiotic.core.contracts.SourceIngestRequest
import ai.symbiotic.core.contracts.SpeechSynthesisRequest
import ai.symbiotic.core.contracts.VoiceDescriptor
import ai.symbiotic.core.contracts.mesh.ConversationConfig
import ai.symbiotic.core.contracts.mesh.ConversationInput
import ai.symbiotic.core.contracts.mesh.ConversationOutput
import ai.symbiotic.core.contracts.mesh.ExecutionLocation
import ai.symbiotic.core.contracts.mesh.GenerateImage
import ai.symbiotic.core.contracts.mesh.GenerateImageInput
import ai.symbiotic.core.contracts.mesh.GenerateImageOutput
import ai.symbiotic.core.contracts.mesh.JobHandle
import ai.symbiotic.core.contracts.mesh.LiveSession
import ai.symbiotic.core.contracts.mesh.PrivacyScope
import ai.symbiotic.core.contracts.mesh.RequestOptions
import ai.symbiotic.core.contracts.mesh.SessionAdmission
import ai.symbiotic.core.contracts.mesh.SessionOptions
import ai.symbiotic.core.contracts.mesh.VoiceConversation
import ai.symbiotic.core.contracts.mesh.orThrow
import ai.symbiotic.core.providers.ComfyTemplate
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class MeshUiState(
  val sharedHost: String = "127.0.0.1",
  val routingPolicy: RoutingPolicy = RoutingPolicy.ON_DEVICE_ONLY,
  val configs: Map<ServiceKind, ServiceNodeConfig> = emptyMap(),
  val health: Map<ServiceKind, ServiceHealth> = emptyMap(),
  val probingKinds: Set<ServiceKind> = emptySet(),
  val busyMessage: String? = null,
  val lastActionStatus: String? = null,
  val lastError: String? = null,
  // Voicebox workspace state
  val voices: List<VoiceDescriptor> = emptyList(),
  val selectedVoiceId: String = "",
  val isRecording: Boolean = false,
  val lastTranscript: String = "",
  // Open Notebook workspace state
  val notebooks: List<NotebookSummary> = emptyList(),
  val selectedNotebookId: String = "",
  val searchHits: List<KnowledgeSearchHit> = emptyList(),
  // ComfyUI workspace state
  val comfyQueue: MediaQueueStatus? = null,
  val comfyImage: File? = null,
  // Duplex (AIRI / Sophon) live session state
  val duplexConnectedKind: ServiceKind? = null,
  val duplexLog: List<String> = emptyList(),
  // LocAvatar live status
  val locAvatarStatus: AvatarEngineStatus? = null,
  // Xybrid extracted models
  val xybridModels: List<String> = emptyList(),
)

class MeshViewModel(
  private val container: SymbioticContainer,
) : ViewModel() {

  private val _uiState = MutableStateFlow(
    MeshUiState(
      configs = container.registry.configs.value,
      health = container.registry.health.value,
      routingPolicy = container.registry.routingPolicy.value,
    ),
  )
  val uiState: StateFlow<MeshUiState> = _uiState.asStateFlow()

  private var activeDuplexSession: DuplexSession? = null
  private var conversation: LiveSession<ConversationInput, ConversationOutput>? = null
  private var duplexJob: Job? = null

  init {
    viewModelScope.launch {
      val persisted = container.settingsStore.stateFlow.first()
      container.registry.replaceAllConfigs(persisted.nodes)
      container.registry.setRoutingPolicy(persisted.routingPolicy)
      _uiState.update {
        it.copy(
          sharedHost = persisted.sharedHost,
          routingPolicy = persisted.routingPolicy,
          configs = persisted.nodes,
        )
      }
      // Probe Xybrid on-device runtime honestly at startup (local check, zero network).
      probeNode(ServiceKind.XYBRID)
    }

    viewModelScope.launch {
      container.registry.configs.collect { cfgs ->
        _uiState.update { it.copy(configs = cfgs) }
      }
    }
    viewModelScope.launch {
      container.registry.health.collect { h ->
        val xybridModels = h[ServiceKind.XYBRID]?.discoveredCapabilities
          ?.filterNot { it == "Runtime initialized" }
          .orEmpty()
        _uiState.update { it.copy(health = h, xybridModels = xybridModels) }
      }
    }
    viewModelScope.launch {
      container.registry.routingPolicy.collect { policy ->
        _uiState.update { it.copy(routingPolicy = policy) }
      }
    }
  }

  private fun persistCurrentState(sharedHostOverride: String? = null) {
    val host = sharedHostOverride ?: _uiState.value.sharedHost
    val snapshot = PersistedMeshState(
      sharedHost = host,
      routingPolicy = container.registry.routingPolicy.value,
      nodes = container.registry.configs.value,
    )
    viewModelScope.launch {
      container.settingsStore.save(snapshot)
    }
  }

  fun applySharedHost(host: String) {
    val clean = host.trim()
    if (clean.isEmpty()) return
    container.registry.applySharedHost(clean)
    _uiState.update { it.copy(sharedHost = clean, lastActionStatus = "Applied host $clean to remote services", lastError = null) }
    persistCurrentState(sharedHostOverride = clean)
  }

  fun setRoutingPolicy(policy: RoutingPolicy) {
    container.registry.setRoutingPolicy(policy)
    _uiState.update { it.copy(routingPolicy = policy, lastActionStatus = "Routing policy saved: ${policy.label}", lastError = null) }
    persistCurrentState()
  }

  fun saveNodeConfig(config: ServiceNodeConfig, probeAfter: Boolean = false) {
    container.registry.updateConfig(config)
    _uiState.update { it.copy(lastActionStatus = "Saved ${config.kind.displayName} configuration", lastError = null) }
    persistCurrentState()
    if (probeAfter) {
      probeNode(config.kind)
    }
  }

  fun probeNode(kind: ServiceKind) {
    viewModelScope.launch {
      _uiState.update { it.copy(probingKinds = it.probingKinds + kind, lastError = null) }
      try {
        container.registry.probe(kind)
      } finally {
        _uiState.update { it.copy(probingKinds = it.probingKinds - kind) }
      }
    }
  }

  fun probeAll() {
    viewModelScope.launch {
      val allKinds = ServiceKind.entries.toSet()
      _uiState.update { it.copy(probingKinds = allKinds, lastError = null) }
      try {
        container.registry.probeAll()
      } finally {
        _uiState.update { it.copy(probingKinds = emptySet()) }
      }
    }
  }

  // -------------------- Voicebox --------------------

  fun loadVoiceboxVoices() = runTracked("Loading Voicebox voices...") {
    val cfg = container.registry.configFor(ServiceKind.VOICEBOX)
    val voices = container.voiceboxAdapter.listVoices(cfg)
    _uiState.update { state ->
      val selected = state.selectedVoiceId.takeIf { id -> voices.any { it.id == id } }
        ?: voices.firstOrNull()?.id.orEmpty()
      state.copy(
        voices = voices,
        selectedVoiceId = selected,
        lastActionStatus = "Loaded ${voices.size} voice(s) from Voicebox",
      )
    }
  }

  fun selectVoice(voiceId: String) {
    _uiState.update { it.copy(selectedVoiceId = voiceId) }
  }

  fun synthesizeAndPlay(text: String) = runTracked("Synthesizing speech...") {
    val audio = container.orchestrator.synthesizeSpeech(
      SpeechSynthesisRequest(
        text = text,
        voiceId = _uiState.value.selectedVoiceId.ifBlank { null },
      ),
    )
    container.audioBridge.playAudio(audio.bytes, audio.mimeType, audio.sampleRateHz)
    _uiState.update {
      it.copy(lastActionStatus = "Playing ${audio.bytes.size} bytes from ${audio.provider.label()}")
    }
  }

  fun startDictationRecording() {
    runCatching {
      container.audioBridge.startRecording(viewModelScope)
      _uiState.update { it.copy(isRecording = true, lastActionStatus = "Recording microphone audio...", lastError = null) }
    }.onFailure { err ->
      _uiState.update { it.copy(isRecording = false, lastError = err.message ?: "Failed to start recording") }
    }
  }

  fun stopRecordingAndTranscribe() = runTracked("Transcribing dictation...") {
    val wavBytes = container.audioBridge.stopRecordingAndBuildWav()
    _uiState.update { it.copy(isRecording = false) }
    require(wavBytes.isNotEmpty()) { "No audio captured from microphone" }
    val result = container.orchestrator.transcribeSpeech(wavBytes)
    _uiState.update {
      it.copy(
        lastTranscript = result.text,
        lastActionStatus = "Transcribed via ${result.provider.label()}",
      )
    }
  }

  fun sendTranscriptToOpenNotebook(title: String) = runTracked("Ingesting transcript into Open Notebook...") {
    val transcript = _uiState.value.lastTranscript
    require(transcript.isNotBlank()) { "Record and transcribe speech first" }
    val notebookId = _uiState.value.selectedNotebookId.ifBlank {
      val fetched = container.openNotebookAdapter.listNotebooks(container.registry.configFor(ServiceKind.OPEN_NOTEBOOK))
      fetched.firstOrNull()?.id ?: error("No Open Notebook found. Load or create a notebook first.")
    }
    val source = container.openNotebookAdapter.addSource(
      config = container.registry.configFor(ServiceKind.OPEN_NOTEBOOK),
      request = SourceIngestRequest(
        notebookId = notebookId,
        title = title.ifBlank { "Voicebox Dictation" },
        content = transcript,
      ),
    )
    _uiState.update {
      it.copy(lastActionStatus = "Ingested source '${source.title}' (${source.id}) into Open Notebook")
    }
  }

  // -------------------- Open Notebook --------------------

  fun loadNotebooks() = runTracked("Loading Open Notebook list...") {
    val cfg = container.registry.configFor(ServiceKind.OPEN_NOTEBOOK)
    val notebooks = container.openNotebookAdapter.listNotebooks(cfg)
    _uiState.update { state ->
      val selected = state.selectedNotebookId.takeIf { id -> notebooks.any { it.id == id } }
        ?: notebooks.firstOrNull()?.id.orEmpty()
      state.copy(
        notebooks = notebooks,
        selectedNotebookId = selected,
        lastActionStatus = "Loaded ${notebooks.size} notebook(s)",
      )
    }
  }

  fun selectNotebook(notebookId: String) {
    _uiState.update { it.copy(selectedNotebookId = notebookId) }
  }

  fun createNotebook(name: String, description: String) = runTracked("Creating notebook...") {
    val cfg = container.registry.configFor(ServiceKind.OPEN_NOTEBOOK)
    val created = container.openNotebookAdapter.createNotebook(cfg, name, description)
    _uiState.update { state ->
      state.copy(
        notebooks = listOf(created) + state.notebooks,
        selectedNotebookId = created.id,
        lastActionStatus = "Created notebook '${created.name}'",
      )
    }
  }

  fun addTextSource(title: String, content: String) = runTracked("Adding source to notebook...") {
    val notebookId = _uiState.value.selectedNotebookId
    require(notebookId.isNotBlank()) { "Select or create a notebook first" }
    val cfg = container.registry.configFor(ServiceKind.OPEN_NOTEBOOK)
    val source = container.openNotebookAdapter.addSource(
      cfg,
      SourceIngestRequest(notebookId = notebookId, title = title, content = content),
    )
    _uiState.update { it.copy(lastActionStatus = "Added source '${source.title}' (${source.id})") }
  }

  fun searchOpenNotebook(query: String) = runTracked("Searching Open Notebook...") {
    val cfg = container.registry.configFor(ServiceKind.OPEN_NOTEBOOK)
    val hits = container.openNotebookAdapter.search(cfg, query)
    _uiState.update {
      it.copy(
        searchHits = hits,
        lastActionStatus = "Found ${hits.size} result(s) for \"$query\"",
      )
    }
  }

  fun speakOpenNotebookSearch(query: String) = runTracked("Running Open Notebook -> Voicebox pipeline...") {
    val res = container.orchestrator.researchToSpeech(
      query = query,
      voiceId = _uiState.value.selectedVoiceId.ifBlank { null },
    )
    container.audioBridge.playAudio(res.audio.bytes, res.audio.mimeType, res.audio.sampleRateHz)
    _uiState.update {
      it.copy(lastActionStatus = "Spoke ${res.hitCount} Open Notebook hit(s) via ${res.audio.provider.label()}")
    }
  }

  // -------------------- ComfyUI --------------------

  fun refreshComfyQueue() = runTracked("Fetching ComfyUI queue...") {
    val cfg = container.registry.configFor(ServiceKind.COMFY_UI)
    val queue = container.comfyUiAdapter.queueStatus(cfg)
    _uiState.update {
      it.copy(
        comfyQueue = queue,
        lastActionStatus = "ComfyUI queue: ${queue.runningCount} running, ${queue.pendingCount} pending",
      )
    }
  }

  private var imageJob: JobHandle<Float, GenerateImageOutput>? = null

  /** Runs a reviewed template. The host owns the job, so it can be cancelled and leaves a receipt. */
  fun generateImage(prompt: String, checkpoint: String) = runTracked("Generating an image in ComfyUI...") {
    val job = container.host.submit(
      GenerateImage,
      GenerateImageInput(
        templateId = ComfyTemplate.textToImage.id,
        prompt = prompt,
        seed = System.nanoTime() and Long.MAX_VALUE,
        parameters = if (checkpoint.isBlank()) emptyMap() else mapOf("checkpoint" to checkpoint.trim()),
      ),
      RequestOptions(
        callerId = "comfy-panel",
        idempotencyKey = UUID.randomUUID().toString(),
        // Pressing the button for a named endpoint is the permission to send this prompt there.
        allowedLocations = listOf(ExecutionLocation.CONFIGURED_SERVICE),
        inlineScope = PrivacyScope.PAIRED_PEER_ALLOWED,
      ),
    ).orThrow()
    imageJob = job
    try {
      val done = job.await().orThrow()
      val file = container.artifacts.file(done.value.image)
      _uiState.update { it.copy(comfyImage = file, lastActionStatus = "ComfyUI finished in ${done.receipt.totalMs} ms") }
    } finally {
      imageJob = null
    }
  }

  fun cancelImage() {
    val job = imageJob ?: return
    viewModelScope.launch { job.cancel() }
  }

  fun sendImageToLocAvatar() = runTracked("Sending the image to LocAvatar...") {
    val file = requireNotNull(_uiState.value.comfyImage) { "Generate an image first" }
    val bytes = withContext(Dispatchers.IO) { file.readBytes() }
    container.locAvatarAdapter.uploadPortrait(container.registry.configFor(ServiceKind.LOCAVATAR), bytes, "portrait.png")
    _uiState.update { it.copy(lastActionStatus = "Uploaded the image to LocAvatar") }
  }

  // -------------------- AIRI & Sophon Duplex --------------------

  fun connectDuplex(kind: ServiceKind, pathOverride: String? = null) = runTracked("Connecting to ${kind.displayName}...") {
    disconnectDuplex()
    if (kind == ServiceKind.SOPHON_REALTIME) return@runTracked openConversation()
    require(kind == ServiceKind.AIRI) { "${kind.displayName} does not support realtime duplex sessions" }
    // AIRI's server is a chat peer, not an inference provider, so the host has nothing to schedule here.
    val session = container.airiAdapter.openSession(container.registry.configFor(kind), pathOverride)
    activeDuplexSession = session
    _uiState.update { it.copy(duplexConnectedKind = kind, duplexLog = listOf("Session opened for ${kind.displayName}")) }
    duplexJob = viewModelScope.launch {
      session.events.collect { evt ->
        val line = when (evt) {
          is DuplexEvent.Connected -> "Connected: ${evt.endpointUrl}"
          is DuplexEvent.TextChunk -> "${evt.source ?: kind.id}: ${evt.text}"
          is DuplexEvent.AudioChunk -> "Audio chunk (${evt.pcmBytes.size} B @ ${evt.sampleRateHz} Hz)"
          is DuplexEvent.ProtocolFrame -> "[${evt.eventType}] ${evt.payloadJson.take(120)}"
          is DuplexEvent.Disconnected -> {
            _uiState.update { it.copy(duplexConnectedKind = null) }
            "Disconnected: ${evt.reason ?: "closed"}"
          }
        }
        _uiState.update { it.copy(duplexLog = (listOf(line) + it.duplexLog).take(30)) }
      }
    }
  }

  private suspend fun openConversation() {
    val admission = container.host.openSession(
      VoiceConversation,
      ConversationConfig(),
      SessionOptions(
        callerId = "duplex-panel",
        allowedLocations = listOf(ExecutionLocation.CONFIGURED_SERVICE),
        inlineScope = PrivacyScope.PAIRED_PEER_ALLOWED,
        owner = viewModelScope.coroutineContext[Job],
      ),
    )
    val session = when (admission) {
      is SessionAdmission.Opened -> admission.session
      is SessionAdmission.Overloaded -> error("The host is busy (${admission.scope})")
      is SessionAdmission.Rejected -> error(admission.reason)
    }
    conversation = session
    logDuplex("Session opened for ${ServiceKind.SOPHON_REALTIME.displayName}")
    _uiState.update { it.copy(duplexConnectedKind = ServiceKind.SOPHON_REALTIME) }
    duplexJob = viewModelScope.launch {
      session.output.collect { packet ->
        when (val output = packet.value) {
          is ConversationOutput.Heard -> logDuplex("Heard: ${output.text}")
          is ConversationOutput.TurnDone -> logDuplex("Reply: ${output.reply}")
          is ConversationOutput.TurnFailed -> logDuplex("Failed: ${output.message}")
          is ConversationOutput.Speech, is ConversationOutput.Token -> Unit
        }
      }
      val receipt = session.awaitEnd()
      logDuplex("Ended: ${receipt.endReason}")
      _uiState.update { it.copy(duplexConnectedKind = null) }
    }
  }

  private fun logDuplex(line: String) = _uiState.update { it.copy(duplexLog = (listOf(line) + it.duplexLog).take(30)) }

  fun sendDuplexText(text: String) = runTracked("Sending message...") {
    val live = conversation
    if (live != null) {
      live.send(ConversationInput.Text(text), System.nanoTime() / 1_000)
    } else {
      requireNotNull(activeDuplexSession) { "Connect a duplex session first" }.sendText(text)
    }
    _uiState.update { it.copy(duplexLog = (listOf("you: $text") + it.duplexLog).take(30)) }
  }

  fun interruptDuplex() = runTracked("Sending interrupt...") {
    val live = conversation
    if (live != null) live.interrupt() else requireNotNull(activeDuplexSession) { "No active duplex session" }.interrupt()
    _uiState.update { it.copy(duplexLog = (listOf("Sent barge-in interrupt") + it.duplexLog).take(30)) }
  }

  fun disconnectDuplex() {
    duplexJob?.cancel()
    duplexJob = null
    conversation?.let { live -> viewModelScope.launch { live.close() } }
    conversation = null
    val session = activeDuplexSession
    activeDuplexSession = null
    if (session != null) {
      viewModelScope.launch {
        try { session.close() } catch (_: Throwable) {}
      }
    }
    _uiState.update { it.copy(duplexConnectedKind = null) }
  }

  // -------------------- Xybrid On-Device --------------------

  fun downloadXybridModel(modelId: String) = runTracked("Downloading Xybrid model '$modelId'...") {
    val extracted = container.xybridAdapter.downloadModel(modelId)
    container.registry.probe(ServiceKind.XYBRID)
    _uiState.update {
      it.copy(
        xybridModels = extracted,
        lastActionStatus = "Extracted Xybrid model '$modelId' (${extracted.size} cached)",
      )
    }
  }

  fun releaseIdleModels() = runTracked("Releasing idle models...") {
    val released = container.host.evictIdleModels()
    _uiState.update { it.copy(lastActionStatus = "Released $released idle model(s)") }
  }

  // -------------------- LocAvatar --------------------

  fun refreshLocAvatarStatus() = runTracked("Querying LocAvatar status...") {
    val cfg = container.registry.configFor(ServiceKind.LOCAVATAR)
    val status = container.locAvatarAdapter.status(cfg)
    _uiState.update {
      it.copy(
        locAvatarStatus = status,
        lastActionStatus = "LocAvatar engine: ${status.activeEngine ?: "unknown"}",
      )
    }
  }

  fun switchLocAvatarEngine(engine: String) = runTracked("Switching LocAvatar engine...") {
    val cfg = container.registry.configFor(ServiceKind.LOCAVATAR)
    container.locAvatarAdapter.selectEngine(cfg, engine)
    refreshLocAvatarStatus()
  }

  fun switchLocAvatarVoice(voice: String) = runTracked("Switching LocAvatar voice...") {
    val cfg = container.registry.configFor(ServiceKind.LOCAVATAR)
    container.locAvatarAdapter.selectVoice(cfg, voice)
    refreshLocAvatarStatus()
  }

  private fun runTracked(busyText: String, block: suspend () -> Unit) {
    viewModelScope.launch {
      _uiState.update { it.copy(busyMessage = busyText, lastError = null) }
      runCatching { block() }.onFailure { err ->
        _uiState.update { it.copy(lastError = err.message ?: err::class.simpleName) }
      }
      _uiState.update { it.copy(busyMessage = null) }
    }
  }

  override fun onCleared() {
    super.onCleared()
    disconnectDuplex()
    container.audioBridge.stopPlayback()
    container.audioBridge.stopRecordingAndBuildWav()
  }

  private fun ServiceKind?.label() = this?.displayName ?: "Android's own voice"

  class Factory(private val container: SymbioticContainer) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T = MeshViewModel(container) as T
  }
}
