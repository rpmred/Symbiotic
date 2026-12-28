package ai.symbiotic.app.ui.mesh

import ai.symbiotic.app.SymbioticContainer
import ai.symbiotic.app.data.LocalNetworkAccess
import ai.symbiotic.app.data.PersistedMeshState
import ai.symbiotic.app.runtime.ConversationController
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
import ai.symbiotic.core.contracts.mesh.ExecutionLocation
import ai.symbiotic.core.contracts.mesh.GenerateImage
import ai.symbiotic.core.contracts.mesh.GenerateImageInput
import ai.symbiotic.core.contracts.mesh.GenerateVideo
import ai.symbiotic.core.contracts.mesh.GenerateVideoInput
import ai.symbiotic.core.contracts.mesh.JobHandle
import ai.symbiotic.core.contracts.mesh.PrivacyScope
import ai.symbiotic.core.contracts.mesh.RequestOptions
import ai.symbiotic.core.contracts.mesh.orThrow
import ai.symbiotic.core.providers.ComfyTemplate
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class MeshUiState(
  val sharedHost: String = "127.0.0.1",
  val routingPolicy: RoutingPolicy = RoutingPolicy.ON_DEVICE_ONLY,
  val configs: Map<ServiceKind, ServiceNodeConfig> = emptyMap(),
  val health: Map<ServiceKind, ServiceHealth> = emptyMap(),
  val probingKinds: Set<ServiceKind> = emptySet(),
  /** Services on the local network that Android is blocking, with the host each one uses. */
  val blockedLocalHosts: Map<ServiceKind, String> = emptyMap(),
  val busyMessage: String? = null,
  val lastActionStatus: String? = null,
  val lastError: String? = null,
  // Voicebox workspace state
  val voices: List<VoiceDescriptor> = emptyList(),
  val selectedVoiceId: String = "",
  val isRecording: Boolean = false,
  val isTalking: Boolean = false,
  val lastTranscript: String = "",
  // Open Notebook workspace state
  val notebooks: List<NotebookSummary> = emptyList(),
  val selectedNotebookId: String = "",
  val searchHits: List<KnowledgeSearchHit> = emptyList(),
  // ComfyUI workspace state
  val comfyQueue: MediaQueueStatus? = null,
  val comfyImage: File? = null,
  val comfyVideo: File? = null,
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
  private val conversation = ConversationController(container.host, container.audioBridge, viewModelScope)
  private var duplexJob: Job? = null

  private val _localNetworkRequests = Channel<Unit>(Channel.CONFLATED)

  /** Each item asks the UI to show Android's local network permission dialog once. */
  val localNetworkRequests: Flow<Unit> = _localNetworkRequests.receiveAsFlow()
  private var localNetworkAnswer: CompletableDeferred<Unit>? = null
  private var blockedHostsJob: Job? = null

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
        refreshLocalNetworkAccess()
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

  // -------------------- Local network access --------------------

  /** Re-reads the permission, which the user can also change in system settings. */
  fun refreshLocalNetworkAccess() {
    blockedHostsJob?.cancel()
    blockedHostsJob = viewModelScope.launch {
      val blocked = if (container.localNetworkAccess.isGranted()) {
        emptyMap()
      } else {
        localHostsFor(ServiceKind.entries)
      }
      _uiState.update { it.copy(blockedLocalHosts = blocked) }
    }
  }

  fun onLocalNetworkAnswer() {
    localNetworkAnswer?.complete(Unit)
    localNetworkAnswer = null
    refreshLocalNetworkAccess()
  }

  /** Asks for access if any of [kinds] is on the local network, and waits for the user's answer. */
  private suspend fun ensureLocalNetworkAccess(kinds: Collection<ServiceKind>) {
    if (container.localNetworkAccess.isGranted() || localHostsFor(kinds).isEmpty()) return
    val answer = localNetworkAnswer ?: CompletableDeferred<Unit>().also {
      localNetworkAnswer = it
      _localNetworkRequests.trySend(Unit)
    }
    answer.await()
  }

  private suspend fun localHostsFor(kinds: Collection<ServiceKind>): Map<ServiceKind, String> {
    val urls = kinds.associateWith { container.registry.configFor(it).baseUrl }
    val hosts = urls.values.distinct().associateWith { LocalNetworkAccess.localHostOf(it) }
    return urls.mapNotNull { (kind, url) -> hosts[url]?.let { kind to it } }.toMap()
  }

  // -------------------- Mesh settings & probes --------------------

  fun applySharedHost(host: String) {
    val clean = host.trim()
    if (clean.isEmpty()) return
    container.registry.applySharedHost(clean)
    _uiState.update { it.copy(sharedHost = clean, lastActionStatus = "Applied host $clean to remote services", lastError = null) }
    persistCurrentState(sharedHostOverride = clean)
    viewModelScope.launch { ensureLocalNetworkAccess(ServiceKind.entries) }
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
        ensureLocalNetworkAccess(listOf(kind))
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
        ensureLocalNetworkAccess(allKinds)
        container.registry.probeAll()
      } finally {
        _uiState.update { it.copy(probingKinds = emptySet()) }
      }
    }
  }

  // -------------------- Voicebox --------------------

  fun loadVoiceboxVoices() = runTracked("Loading Voicebox voices...", listOf(ServiceKind.VOICEBOX)) {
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

  fun synthesizeAndPlay(text: String) = runTracked("Synthesizing speech...", speechHosts()) {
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
    // Asked here, not before the block, so the microphone is off while the dialog is up.
    ensureLocalNetworkAccess(speechHosts())
    val result = container.orchestrator.transcribeSpeech(wavBytes)
    _uiState.update {
      it.copy(
        lastTranscript = result.text,
        lastActionStatus = "Transcribed via ${result.provider.label()}",
      )
    }
  }

  fun sendTranscriptToOpenNotebook(title: String) = runTracked("Ingesting transcript into Open Notebook...", listOf(ServiceKind.OPEN_NOTEBOOK)) {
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

  fun loadNotebooks() = runTracked("Loading Open Notebook list...", listOf(ServiceKind.OPEN_NOTEBOOK)) {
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

  fun createNotebook(name: String, description: String) = runTracked("Creating notebook...", listOf(ServiceKind.OPEN_NOTEBOOK)) {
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

  fun addTextSource(title: String, content: String) = runTracked("Adding source to notebook...", listOf(ServiceKind.OPEN_NOTEBOOK)) {
    val notebookId = _uiState.value.selectedNotebookId
    require(notebookId.isNotBlank()) { "Select or create a notebook first" }
    val cfg = container.registry.configFor(ServiceKind.OPEN_NOTEBOOK)
    val source = container.openNotebookAdapter.addSource(
      cfg,
      SourceIngestRequest(notebookId = notebookId, title = title, content = content),
    )
    _uiState.update { it.copy(lastActionStatus = "Added source '${source.title}' (${source.id})") }
  }

  fun searchOpenNotebook(query: String) = runTracked("Searching Open Notebook...", listOf(ServiceKind.OPEN_NOTEBOOK)) {
    val cfg = container.registry.configFor(ServiceKind.OPEN_NOTEBOOK)
    val hits = container.openNotebookAdapter.search(cfg, query)
    _uiState.update {
      it.copy(
        searchHits = hits,
        lastActionStatus = "Found ${hits.size} result(s) for \"$query\"",
      )
    }
  }

  fun speakOpenNotebookSearch(query: String) = runTracked("Running Open Notebook -> Voicebox pipeline...", speechHosts() + ServiceKind.OPEN_NOTEBOOK) {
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

  fun refreshComfyQueue() = runTracked("Fetching ComfyUI queue...", listOf(ServiceKind.COMFY_UI)) {
    val cfg = container.registry.configFor(ServiceKind.COMFY_UI)
    val queue = container.comfyUiAdapter.queueStatus(cfg)
    _uiState.update {
      it.copy(
        comfyQueue = queue,
        lastActionStatus = "ComfyUI queue: ${queue.runningCount} running, ${queue.pendingCount} pending",
      )
    }
  }

  private var comfyJob: JobHandle<Float, *>? = null

  /** Runs a reviewed template. The host owns the job, so it can be cancelled and leaves a receipt. */
  fun generateImage(prompt: String, checkpoint: String) = runTracked("Generating an image in ComfyUI...", listOf(ServiceKind.COMFY_UI)) {
    val job = container.host.submit(
      GenerateImage,
      GenerateImageInput(
        templateId = ComfyTemplate.textToImage.id,
        prompt = prompt,
        seed = System.nanoTime() and Long.MAX_VALUE,
        parameters = if (checkpoint.isBlank()) emptyMap() else mapOf("checkpoint" to checkpoint.trim()),
      ),
      comfyOptions(),
    ).orThrow()
    comfyJob = job
    try {
      val done = job.await().orThrow()
      val file = container.artifacts.file(done.value.image)
      _uiState.update { it.copy(comfyImage = file, comfyVideo = null, lastActionStatus = "ComfyUI finished in ${done.receipt.totalMs} ms") }
    } finally {
      comfyJob = null
    }
  }

  fun generateVideo(prompt: String) = runTracked("Generating a video in ComfyUI. This can take several minutes...", listOf(ServiceKind.COMFY_UI)) {
    val job = container.host.submit(
      GenerateVideo,
      GenerateVideoInput(
        templateId = ComfyTemplate.textToVideo.id,
        prompt = prompt,
        seed = System.nanoTime() and Long.MAX_VALUE,
      ),
      comfyOptions(),
    ).orThrow()
    comfyJob = job
    try {
      val done = job.await().orThrow()
      val file = container.artifacts.file(done.value.video)
      _uiState.update { it.copy(comfyVideo = file, comfyImage = null, lastActionStatus = "ComfyUI finished in ${done.receipt.totalMs} ms") }
    } finally {
      comfyJob = null
    }
  }

  private fun comfyOptions() = RequestOptions(
    callerId = "comfy-panel",
    idempotencyKey = UUID.randomUUID().toString(),
    // Pressing the button for a named endpoint is the permission to send this prompt there.
    allowedLocations = listOf(ExecutionLocation.CONFIGURED_SERVICE),
    inlineScope = PrivacyScope.PAIRED_PEER_ALLOWED,
  )

  fun cancelGeneration() {
    val job = comfyJob ?: return
    viewModelScope.launch { job.cancel() }
  }

  fun sendImageToLocAvatar() = runTracked("Sending the image to LocAvatar...", listOf(ServiceKind.LOCAVATAR)) {
    val file = requireNotNull(_uiState.value.comfyImage) { "Generate an image first" }
    val bytes = withContext(Dispatchers.IO) { file.readBytes() }
    container.locAvatarAdapter.uploadPortrait(container.registry.configFor(ServiceKind.LOCAVATAR), bytes, "portrait.png")
    _uiState.update { it.copy(lastActionStatus = "Uploaded the image to LocAvatar") }
  }

  // -------------------- AIRI & Sophon Duplex --------------------

  fun connectDuplex(kind: ServiceKind, pathOverride: String? = null) = runTracked("Connecting to ${kind.displayName}...", listOf(kind)) {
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
    conversation.close()
    conversation.open(ExecutionLocation.CONFIGURED_SERVICE)
    _uiState.update { it.copy(duplexConnectedKind = ServiceKind.SOPHON_REALTIME) }
    duplexJob = viewModelScope.launch {
      conversation.state.takeWhile { it.open }.collect { live ->
        val lines = live.lines.asReversed()
        _uiState.update { it.copy(isTalking = live.listening, duplexLog = if (live.reply.isEmpty()) lines else listOf(live.reply) + lines) }
      }
      _uiState.update { it.copy(duplexConnectedKind = null, isTalking = false) }
    }
  }

  fun sendDuplexText(text: String) = runTracked("Sending message...") {
    if (conversation.state.value.open) {
      conversation.say(text)
    } else {
      requireNotNull(activeDuplexSession) { "Connect a duplex session first" }.sendText(text)
      _uiState.update { it.copy(duplexLog = (listOf("you: $text") + it.duplexLog).take(30)) }
    }
  }

  fun startTalking() = runTracked("Listening...") { conversation.listen() }

  fun stopTalking() = runTracked("Sending speech...") { conversation.finishSpeaking() }

  fun interruptDuplex() = runTracked("Sending interrupt...") {
    if (conversation.state.value.open) {
      conversation.interrupt()
    } else {
      requireNotNull(activeDuplexSession) { "No active duplex session" }.interrupt()
      _uiState.update { it.copy(duplexLog = (listOf("Sent barge-in interrupt") + it.duplexLog).take(30)) }
    }
  }

  fun disconnectDuplex() {
    duplexJob?.cancel()
    duplexJob = null
    viewModelScope.launch { conversation.close() }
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

  fun refreshLocAvatarStatus() = runTracked("Querying LocAvatar status...", listOf(ServiceKind.LOCAVATAR)) {
    val cfg = container.registry.configFor(ServiceKind.LOCAVATAR)
    val status = container.locAvatarAdapter.status(cfg)
    _uiState.update {
      it.copy(
        locAvatarStatus = status,
        lastActionStatus = "LocAvatar engine: ${status.activeEngine ?: "unknown"}",
      )
    }
  }

  fun switchLocAvatarEngine(engine: String) = runTracked("Switching LocAvatar engine...", listOf(ServiceKind.LOCAVATAR)) {
    val cfg = container.registry.configFor(ServiceKind.LOCAVATAR)
    container.locAvatarAdapter.selectEngine(cfg, engine)
    refreshLocAvatarStatus()
  }

  fun switchLocAvatarVoice(voice: String) = runTracked("Switching LocAvatar voice...", listOf(ServiceKind.LOCAVATAR)) {
    val cfg = container.registry.configFor(ServiceKind.LOCAVATAR)
    container.locAvatarAdapter.selectVoice(cfg, voice)
    refreshLocAvatarStatus()
  }

  /** Services speech goes to first; none when the user routes speech to the phone only. */
  private fun speechHosts(): List<ServiceKind> =
    if (container.registry.routingPolicy.value == RoutingPolicy.ON_DEVICE_ONLY) emptyList() else listOf(ServiceKind.VOICEBOX)

  /** Runs [block], first asking for local network access if one of [hosts] needs it. */
  private fun runTracked(
    busyText: String,
    hosts: List<ServiceKind> = emptyList(),
    block: suspend () -> Unit,
  ) {
    viewModelScope.launch {
      _uiState.update { it.copy(busyMessage = busyText, lastError = null) }
      ensureLocalNetworkAccess(hosts)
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
