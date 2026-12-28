package ai.symbiotic.app.ui.inference

import ai.symbiotic.app.SymbioticContainer
import ai.symbiotic.app.runtime.ConversationController
import ai.symbiotic.app.runtime.ConversationState
import ai.symbiotic.app.runtime.ProvisionWorker
import ai.symbiotic.core.contracts.mesh.ChatMessage
import ai.symbiotic.core.contracts.mesh.ChatRole
import ai.symbiotic.core.contracts.mesh.DeltaOverrunException
import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.ExecutionLocation
import ai.symbiotic.core.contracts.mesh.GenerateText
import ai.symbiotic.core.contracts.mesh.GenerateTextInput
import ai.symbiotic.core.contracts.mesh.GenerateTextOutput
import ai.symbiotic.core.contracts.mesh.JobHandle
import ai.symbiotic.core.contracts.mesh.JobPriority
import ai.symbiotic.core.contracts.mesh.ModelPin
import ai.symbiotic.core.contracts.mesh.PrivacyScope
import ai.symbiotic.core.contracts.mesh.RequestOptions
import ai.symbiotic.core.contracts.mesh.WavAudio
import ai.symbiotic.core.contracts.mesh.orThrow
import ai.symbiotic.core.contracts.mesh.readBytes
import ai.symbiotic.core.domain.DispatchResult
import ai.symbiotic.core.domain.EditProposal
import ai.symbiotic.core.domain.Project
import ai.symbiotic.core.host.install.BundleInspector
import ai.symbiotic.core.host.install.InstallPhase
import ai.symbiotic.core.host.install.ModelFile
import ai.symbiotic.core.host.install.StarterCatalog
import ai.symbiotic.core.spi.BundleManifest
import ai.symbiotic.core.peer.MacEndpoint
import ai.symbiotic.core.peer.PairedPeer
import ai.symbiotic.feature.companion.CompanionSession
import ai.symbiotic.feature.companion.Turn
import ai.symbiotic.feature.notebook.NotebookAnswer
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ModelRow(
  val digest: Digest,
  val name: String,
  val status: String,
  val progress: Float?,
  val installed: Boolean,
  val installing: Boolean,
  val isDefault: Boolean,
  val writesText: Boolean,
)

data class InferenceUiState(
  val models: List<ModelRow> = emptyList(),
  /** The running action, or null. Actions run one at a time on this screen. */
  val busy: String? = null,
  val message: String? = null,
  val error: String? = null,
  val pin: Digest? = null,
  val allowMac: Boolean = false,
  val output: String = "",
  val receipt: String? = null,
  val documents: List<String> = emptyList(),
  val answer: String? = null,
  val sessions: List<CompanionSession> = emptyList(),
  val session: CompanionSession? = null,
  val turns: List<Turn> = emptyList(),
  val typing: String = "",
  val macName: String? = null,
  val pairingOpen: Boolean = false,
  val selectedMac: MacEndpoint? = null,
  val challenge: PairedPeer.Challenge? = null,
  val project: Project? = null,
  val beatId: String? = null,
  val recordingNote: Boolean = false,
  val proposals: List<EditProposal> = emptyList(),
  val conversation: ConversationState = ConversationState(),
)

/** Exercises every on-device path by hand: install, switch, generate, cancel and inspect. */
class InferenceViewModel(private val container: SymbioticContainer) : ViewModel() {
  private val _state = MutableStateFlow(InferenceUiState())
  val state: StateFlow<InferenceUiState> = _state.asStateFlow()

  private var action: Job? = null
  private val conversation = ConversationController(container.host, container.audioBridge, viewModelScope)

  init {
    viewModelScope.launch { container.installer.status.collect { refreshModels() } }
    viewModelScope.launch { container.project.proposals.collect { all -> _state.update { it.copy(proposals = all) } } }
    viewModelScope.launch {
      container.project.project.collect { p -> _state.update { it.copy(project = p, beatId = it.beatId ?: p.beats.first().id) } }
    }
    viewModelScope.launch { conversation.state.collect { live -> _state.update { it.copy(conversation = live) } } }
    run("Loading") { refreshAll() }
  }

  private suspend fun refreshAll() {
    refreshModels()
    val documents = io { container.notebookStore.sources().map { it.title } }
    val sessions = io { container.companionStore.sessions() }
    val selected = _state.value.session ?: sessions.firstOrNull()
    val turns = selected?.let { io { container.companionStore.turns(it.id) } }.orEmpty()
    _state.update {
      it.copy(documents = documents, sessions = sessions, session = selected, turns = turns, macName = container.pairedMac.peerName)
    }
  }

  private suspend fun refreshModels() {
    val installed = container.installer.bundles().map { it.digest }.toSet()
    val status = container.installer.status.value
    val rows = StarterCatalog.all.map { manifest ->
      val digest = manifest.digest
      val install = status[digest]
      val problem = container.device.info.problemWith(manifest.constraints)
      val active = install?.phase in setOf(InstallPhase.WAITING, InstallPhase.DOWNLOADING, InstallPhase.VERIFYING)
      ModelRow(
        digest = digest,
        name = "${manifest.id} (${manifest.downloadBytes shr 20} MB)",
        status = when {
          digest in installed -> "Installed"
          problem != null -> problem
          install == null -> "Not installed"
          else -> listOfNotNull(install.phase.name.lowercase().replaceFirstChar { it.uppercase() }, install.problem).joinToString(": ")
        },
        progress = install?.takeIf { active && it.totalBytes > 0 }?.let { it.doneBytes.toFloat() / it.totalBytes },
        installed = digest in installed,
        installing = active,
        isDefault = digest == container.profiles.defaultFor(manifest.mainOperation),
        writesText = GenerateText.id in manifest.operations,
      )
    }
    _state.update { it.copy(models = rows) }
  }

  fun install(digest: Digest) {
    ProvisionWorker.enqueue(container.appContext, digest)
    _state.update { it.copy(message = "The download starts on Wi-Fi and continues in the background") }
  }

  /** Installs a reviewed model from a file on this phone, with the same digest check as a download. */
  fun import(digest: Digest, uri: Uri) = run("Checking the file") {
    val manifest = StarterCatalog.all.first { it.digest == digest }
    container.installer.importLocal(manifest) { container.appContext.contentResolver.openInputStream(uri) }
    refreshModels()
    done("Installed from the file")
  }

  fun makeDefault(digest: Digest) = run("Testing the model") {
    container.host.activate(StarterCatalog.all.first { it.digest == digest }.mainOperation, digest).getOrThrow()
    refreshModels()
    done("This model is now the default")
  }

  fun remove(digest: Digest) = run("Waiting for running work, then removing") {
    container.host.removeBundle(digest)
    if (_state.value.pin == digest) pin(null)
    refreshModels()
    done("Removed")
  }

  fun inspect(uri: Uri) = run("Reading the file") {
    val resolver = container.appContext.contentResolver
    val report = io {
      val file = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { row ->
        if (!row.moveToFirst()) return@use null
        ModelFile(row.getString(0), row.getLong(1)) { checkNotNull(resolver.openInputStream(uri)) { "The file cannot be read" } }
      }
      BundleInspector.inspectFiles(listOf(checkNotNull(file) { "The file cannot be read" }))
    }
    val kind = listOfNotNull(report.format, report.architecture, report.quantization).joinToString()
    done(
      if (report.problems.isEmpty()) "$kind. Nothing rules this file out, but only reviewed models can be installed."
      else "$kind. ${report.problems.joinToString(". ")}.",
    )
  }

  fun pin(digest: Digest?) = _state.update { it.copy(pin = digest) }

  fun allowMac(allow: Boolean) = _state.update { it.copy(allowMac = allow) }

  fun generate(prompt: String) = run("Generating") {
    _state.update { it.copy(output = "", receipt = null) }
    val current = _state.value
    val job = container.host.submit(
      GenerateText,
      GenerateTextInput(listOf(ChatMessage(ChatRole.USER, prompt))),
      RequestOptions(
        callerId = "inference-screen",
        idempotencyKey = UUID.randomUUID().toString(),
        priority = JobPriority.INTERACTIVE,
        allowedLocations = if (current.allowMac) ExecutionLocation.entries - ExecutionLocation.CONFIGURED_SERVICE else listOf(ExecutionLocation.ON_DEVICE),
        inlineScope = if (current.allowMac) PrivacyScope.PAIRED_PEER_ALLOWED else PrivacyScope.DEVICE_ONLY,
        modelPin = current.pin?.let { ModelPin(it) },
      ),
    ).orThrow()
    follow(job)
  }

  private suspend fun follow(job: JobHandle<String, GenerateTextOutput>) {
    val stream = viewModelScope.launch {
      try {
        job.deltas().collect { piece -> _state.update { it.copy(output = it.output + piece) } }
      } catch (_: DeltaOverrunException) {
        // The complete text replaces this below.
      }
    }
    val steps = viewModelScope.launch {
      job.milestones().collect { step -> _state.update { it.copy(message = "${step.state} ${step.detail}".trim()) } }
    }
    try {
      val result = job.await().orThrow()
      val r = result.receipt
      _state.update {
        it.copy(
          output = result.value.text,
          receipt = """
            Provider: ${r.pluginId} on ${r.location}
            Backend: ${r.actualBackend}
            Why: ${r.placementReason}
            Model: ${r.bundleDigest.short}, ${if (r.warmStart) "already loaded" else "loaded in ${r.coldLoadMs} ms"}
            Waited ${r.queueWaitMs} ms, first text after ${r.firstDeltaMs ?: "?"} ms, ${r.totalMs} ms in total
            Attempt ${r.attempt}, job ${r.jobId.value}
          """.trimIndent(),
        )
      }
    } catch (e: CancellationException) {
      withContext(NonCancellable) { job.cancel() }
      throw e
    } finally {
      stream.cancel()
      steps.cancel()
    }
  }

  fun cancel() {
    action?.cancel()
  }

  fun addDocument(title: String, text: String) = run("Adding the document") {
    io { container.notebookStore.add(title.ifBlank { "Untitled" }, text) }
    refreshAll()
    // Search works on words alone until the embeddings are there, so a missing model is no failure.
    val indexed = try {
      container.notebook.embedNewPassages()
      true
    } catch (e: CancellationException) {
      throw e
    } catch (_: IllegalStateException) {
      false
    }
    done(if (indexed) "Added" else "Added. Search uses words only until a model that can compare meaning is installed")
  }

  fun ask(question: String) = run("Reading the documents") {
    val text = when (val answer = container.notebook.ask(question)) {
      is NotebookAnswer.NotFound -> answer.reason
      is NotebookAnswer.Grounded -> answer.text + answer.citations.joinToString("") {
        "\n\n“${it.quote}”\n${it.sourceTitle}, characters ${it.start} to ${it.end}"
      }
    }
    _state.update { it.copy(answer = text) }
  }

  fun newSession(name: String) = run("Starting a conversation") {
    val session = io { container.companionStore.create(name, "You are $name, a warm and concise companion.") }
    _state.update { it.copy(session = session) }
    refreshAll()
  }

  fun openSession(session: CompanionSession) = run("Opening") {
    _state.update { it.copy(session = session) }
    refreshAll()
  }

  fun chat(text: String) = run("Replying") {
    val session = requireNotNull(_state.value.session) { "Start a conversation first" }
    _state.update { it.copy(typing = "") }
    try {
      container.companion.send(session, text) { piece -> _state.update { it.copy(typing = it.typing + piece) } }
    } finally {
      withContext(NonCancellable) {
        _state.update { it.copy(typing = "") }
        refreshAll()
      }
    }
  }

  fun speak(turn: Turn) = run("Speaking") {
    val audio = container.companion.speak(turn)
    container.audioBridge.playAudio(container.artifacts.readBytes(audio), audio.mimeType)
  }

  fun openConversation() = run("Starting the voice conversation") { conversation.open(ExecutionLocation.ON_DEVICE) }

  fun closeConversation() = live { close() }

  fun listen() = live { listen() }

  fun finishSpeaking() = live { finishSpeaking() }

  fun interrupt() = live { interrupt() }

  /** Outside [run], because talking over a reply must not wait for anything. */
  private fun live(block: suspend ConversationController.() -> Unit) {
    viewModelScope.launch {
      try {
        conversation.block()
      } catch (e: IllegalStateException) {
        if (e is CancellationException) throw e
        _state.update { it.copy(error = e.message) }
      }
    }
  }

  fun selectBeat(id: String) = _state.update { it.copy(beatId = id) }

  fun undo() = run("Undoing") { done(if (container.project.undo() == null) "Nothing to undo" else "Undone") }

  fun redo() = run("Redoing") { done(if (container.project.redo() == null) "Nothing to redo" else "Redone") }

  fun startNote() {
    try {
      container.audioBridge.startRecording(viewModelScope)
      _state.update { it.copy(recordingNote = true, error = null) }
    } catch (e: IllegalStateException) {
      _state.update { it.copy(error = e.message) }
    }
  }

  /** The spoken instruction becomes a proposed rewrite of the selected part. */
  fun finishNote() {
    val wav = container.audioBridge.stopRecordingAndBuildWav()
    _state.update { it.copy(recordingNote = false) }
    run("Listening to your note") {
      check(wav.isNotEmpty()) { "Nothing was recorded" }
      val id = UUID.randomUUID().toString()
      val ref = container.artifacts.put(WavAudio.MIME_TYPE, PrivacyScope.DEVICE_ONLY, "note:$id", wav.inputStream())
      try {
        _state.update { it.copy(output = "") }
        container.workflows.rewriteFromVoice(id, ref, selectedBeat()) { piece -> _state.update { it.copy(output = it.output + piece) } }
        done("A proposal is ready for review")
      } finally {
        withContext(NonCancellable) { container.artifacts.release("note:$id") }
      }
    }
  }

  private fun selectedBeat(): String = checkNotNull(_state.value.beatId) { "Choose a part of the script first" }

  fun proposeFromClip(uri: Uri) = run("Reading the clip") {
    val clip = io { container.appContext.contentResolver.openInputStream(uri) }.let { requireNotNull(it) { "The clip cannot be read" } }
    val type = container.appContext.contentResolver.getType(uri) ?: "video/mp4"
    val id = UUID.randomUUID().toString()
    val ref = container.artifacts.put(type, PrivacyScope.DEVICE_ONLY, "clip:$id", clip)
    try {
      _state.update { it.copy(output = "") }
      container.workflows.proposeFromClip(id, ref, selectedBeat()) { piece ->
        _state.update { it.copy(output = it.output + piece) }
      }
      done("A proposal is ready for review")
    } finally {
      withContext(NonCancellable) { container.artifacts.release("clip:$id") }
    }
  }

  fun accept(proposal: EditProposal) = run("Applying") {
    when (val result = container.project.acceptProposal(proposal.id)) {
      is DispatchResult.Applied, is DispatchResult.AlreadyApplied -> done("Applied")
      is DispatchResult.Conflict -> error("The script changed after this proposal was written")
      is DispatchResult.Rejected -> error(result.reason)
    }
  }

  fun reject(proposal: EditProposal) = run("Rejecting") {
    container.project.rejectProposal(proposal.id)
  }

  val localNetworkAccess get() = container.localNetworkAccess

  fun showPairing(open: Boolean) {
    _state.update { it.copy(pairingOpen = open, selectedMac = null, challenge = null, error = null) }
  }

  fun selectMac(endpoint: MacEndpoint) = run("Connecting") {
    _state.update { it.copy(selectedMac = endpoint, challenge = null) }
    val challenge = container.pairedMac.beginPairing(endpoint)
    _state.update { it.copy(challenge = challenge) }
  }

  fun pair(code: String) = run("Pairing") {
    val challenge = checkNotNull(_state.value.challenge)
    container.pairedMac.pair(challenge, code)
    val name = container.pairedMac.peerName
    _state.update { it.copy(macName = name, allowMac = false, challenge = null, selectedMac = null) }
    done("Paired with $name")
  }

  fun unpair() = run("Forgetting the Mac") {
    io { container.pairedMac.forget() }
    allowMac(false)
    refreshAll()
  }

  /** Text generation, or the only thing that a model without it does. */
  private val BundleManifest.mainOperation get() = GenerateText.id.takeIf { it in operations } ?: operations.first()

  private fun done(message: String) = _state.update { it.copy(message = message) }

  private fun run(label: String, block: suspend () -> Unit) {
    if (action?.isActive == true) return
    action = viewModelScope.launch {
      _state.update { it.copy(busy = label, error = null, message = null) }
      try {
        block()
      } catch (e: CancellationException) {
        _state.update { it.copy(message = "Cancelled") }
        throw e
      } catch (e: Exception) {
        _state.update { it.copy(error = e.message ?: e.javaClass.simpleName) }
      } finally {
        _state.update { it.copy(busy = null) }
      }
    }
  }

  override fun onCleared() {
    container.audioBridge.stopPlayback()
    if (_state.value.recordingNote) container.audioBridge.stopRecordingAndBuildWav()
  }

  private suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) { block() }

  class Factory(private val container: SymbioticContainer) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T = InferenceViewModel(container) as T
  }
}
