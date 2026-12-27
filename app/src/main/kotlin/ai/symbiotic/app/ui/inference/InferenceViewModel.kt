package ai.symbiotic.app.ui.inference

import ai.symbiotic.app.SymbioticContainer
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
import ai.symbiotic.core.contracts.mesh.orThrow
import ai.symbiotic.core.domain.DispatchResult
import ai.symbiotic.core.domain.EditProposal
import ai.symbiotic.core.host.install.BundleInspector
import ai.symbiotic.core.host.install.InstallPhase
import ai.symbiotic.core.host.install.ModelFile
import ai.symbiotic.core.host.install.StarterCatalog
import ai.symbiotic.core.peer.PairingCode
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
  val proposals: List<EditProposal> = emptyList(),
)

/** Exercises every on-device path by hand: install, switch, generate, cancel and inspect. */
class InferenceViewModel(private val container: SymbioticContainer) : ViewModel() {
  private val _state = MutableStateFlow(InferenceUiState())
  val state: StateFlow<InferenceUiState> = _state.asStateFlow()

  private var action: Job? = null

  init {
    viewModelScope.launch { container.installer.status.collect { refreshModels() } }
    viewModelScope.launch { container.project.proposals.collect { all -> _state.update { it.copy(proposals = all) } } }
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
    val default = container.profiles.defaultFor(GenerateText.id)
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
        isDefault = digest == default,
      )
    }
    _state.update { it.copy(models = rows) }
  }

  fun install(digest: Digest) {
    ProvisionWorker.enqueue(container.appContext, digest)
    _state.update { it.copy(message = "The download starts on Wi-Fi and continues in the background") }
  }

  fun makeDefault(digest: Digest) = run("Testing the model") {
    container.host.activate(GenerateText.id, digest).getOrThrow()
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
    done("Added")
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

  fun proposeFromClip(uri: Uri) = run("Reading the clip") {
    val clip = io { container.appContext.contentResolver.openInputStream(uri) }.let { requireNotNull(it) { "The clip cannot be read" } }
    val type = container.appContext.contentResolver.getType(uri) ?: "video/mp4"
    val id = UUID.randomUUID().toString()
    val ref = container.artifacts.put(type, PrivacyScope.DEVICE_ONLY, "clip:$id", clip)
    try {
      _state.update { it.copy(output = "") }
      container.workflows.proposeFromClip(id, ref, container.project.project.value.beats.first().id) { piece ->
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

  fun pair(code: String) = run("Pairing") {
    container.pairedMac.pair(requireNotNull(PairingCode.parse(code)) { "That is not a pairing code" })
    refreshAll()
    done("Paired with ${container.pairedMac.peerName}")
  }

  fun unpair() = run("Forgetting the Mac") {
    io { container.pairedMac.forget() }
    allowMac(false)
    refreshAll()
  }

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

  private suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) { block() }

  class Factory(private val container: SymbioticContainer) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T = InferenceViewModel(container) as T
  }
}
