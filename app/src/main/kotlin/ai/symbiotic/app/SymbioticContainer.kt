package ai.symbiotic.app

import ai.symbiotic.adapter.airi.AiriAdapter
import ai.symbiotic.adapter.comfyui.ComfyUiAdapter
import ai.symbiotic.adapter.frontier.LocAvatarAdapter
import ai.symbiotic.adapter.frontier.SophonRealtimeAdapter
import ai.symbiotic.adapter.frontier.StreamingSwapAdapter
import ai.symbiotic.adapter.opennotebook.OpenNotebookAdapter
import ai.symbiotic.adapter.voicebox.VoiceboxAdapter
import ai.symbiotic.adapter.xybrid.XybridOnDeviceAdapter
import ai.symbiotic.adapter.xybrid.XybridPlugin
import ai.symbiotic.app.audio.AndroidAudioBridge
import ai.symbiotic.app.data.LocalNetworkAccess
import ai.symbiotic.app.data.AndroidSqlDatabase
import ai.symbiotic.app.data.EvidenceLog
import ai.symbiotic.app.data.MeshSettingsStore
import ai.symbiotic.app.runtime.AndroidDevice
import ai.symbiotic.app.runtime.ProvisionWorker
import ai.symbiotic.app.runtime.SystemSpeechPlugin
import ai.symbiotic.core.contracts.ServiceKind
import ai.symbiotic.core.contracts.SymbioticServiceAdapter
import ai.symbiotic.core.contracts.mesh.AnimatePortrait
import ai.symbiotic.core.contracts.mesh.DetectScenes
import ai.symbiotic.core.contracts.mesh.GenerateText
import ai.symbiotic.core.contracts.mesh.RenderAvatar
import ai.symbiotic.core.contracts.mesh.TransformFrames
import ai.symbiotic.core.domain.Beat
import ai.symbiotic.core.domain.BeatKind
import ai.symbiotic.core.domain.FileProjectPersistence
import ai.symbiotic.core.domain.Project
import ai.symbiotic.core.domain.ProjectSnapshot
import ai.symbiotic.core.domain.ProjectStore
import ai.symbiotic.core.host.DeviceProfiles
import ai.symbiotic.core.host.FileArtifactStore
import ai.symbiotic.core.host.InferenceHost
import ai.symbiotic.core.host.Pressure
import ai.symbiotic.core.host.SqlJobJournal
import ai.symbiotic.core.host.install.ManagedBundleInstaller
import ai.symbiotic.core.host.install.StarterCatalog
import ai.symbiotic.core.peer.PairedPeer
import ai.symbiotic.core.peer.PeerIdentity
import ai.symbiotic.core.providers.BlockedServicePlugin
import ai.symbiotic.core.providers.ComfyTemplatePlugin
import ai.symbiotic.core.providers.ConversationPipelinePlugin
import ai.symbiotic.core.providers.RemoteDuplexPlugin
import ai.symbiotic.core.providers.RemoteSpeechPlugin
import ai.symbiotic.core.providers.SceneDetectorPlugin
import ai.symbiotic.core.providers.ServiceInventory
import ai.symbiotic.core.registry.ServiceMeshRegistry
import ai.symbiotic.core.registry.SymbioticOrchestrator
import ai.symbiotic.core.transport.SymbioticTransport
import ai.symbiotic.core.workflow.BeatWorkflows
import ai.symbiotic.core.workflow.WorkflowLedger
import ai.symbiotic.engine.media3.PlatformClipExtractor
import ai.symbiotic.feature.companion.CompanionChat
import ai.symbiotic.feature.companion.CompanionStore
import ai.symbiotic.feature.notebook.Notebook
import ai.symbiotic.feature.notebook.NotebookStore
import ai.symbiotic.runtime.litertlm.LiteRtLmPlugin
import ai.symbiotic.runtime.llamacpp.LlamaCppPlugin
import ai.symbiotic.runtime.scenes.SceneModelPlugin
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.util.Log
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

class SymbioticContainer(
  val appContext: Context,
) {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val power = appContext.getSystemService(PowerManager::class.java)

  val httpClient: HttpClient = SymbioticTransport.createHttpClient()
  val settingsStore: MeshSettingsStore = MeshSettingsStore(appContext)
  val audioBridge: AndroidAudioBridge = AndroidAudioBridge(appContext)
  val localNetworkAccess: LocalNetworkAccess = LocalNetworkAccess(appContext)

  val voiceboxAdapter = VoiceboxAdapter(httpClient)
  val openNotebookAdapter = OpenNotebookAdapter(httpClient)
  val comfyUiAdapter = ComfyUiAdapter(httpClient)
  val airiAdapter = AiriAdapter(httpClient)
  val xybridAdapter = XybridOnDeviceAdapter(appContext)
  val sophonAdapter = SophonRealtimeAdapter(httpClient)
  val locAvatarAdapter = LocAvatarAdapter(httpClient)
  val streamingSwapAdapter = StreamingSwapAdapter(httpClient)

  val registry: ServiceMeshRegistry = ServiceMeshRegistry(
    adapters = listOf(
      voiceboxAdapter,
      openNotebookAdapter,
      comfyUiAdapter,
      airiAdapter,
      xybridAdapter,
      sophonAdapter,
      locAvatarAdapter,
      streamingSwapAdapter,
    ),
  )

  val device = AndroidDevice(appContext)
  val artifacts = FileArtifactStore(appContext.filesDir.resolve("artifacts"))
  val evidence = EvidenceLog(appContext, device::memoryBytes)
  val installer = ManagedBundleInstaller(
    root = appContext.filesDir.resolve("models"),
    catalog = StarterCatalog.all,
    device = device.info,
    http = OkHttpClient(),
    downloadPolicy = { device.downloadProblem() },
  )
  val profiles = DeviceProfiles(appContext.filesDir.resolve("device-profiles.json"), device.info.fingerprint)
  val pairedMac = PairedPeer(
    PeerIdentity.loadOrCreate(appContext.noBackupFilesDir.resolve("peer-identity.pem"), "symbiotic-phone"),
    appContext.noBackupFilesDir.resolve("paired-mac.json"),
    Build.MODEL,
  )
  private val xybrid = XybridPlugin(xybridAdapter)
  private val systemSpeech = SystemSpeechPlugin(appContext)
  private val scenes = SceneDetectorPlugin()

  /** The only thing in the application that loads or runs a model. */
  val host = InferenceHost(
    artifacts = artifacts,
    journal = SqlJobJournal(AndroidSqlDatabase(appContext, "jobs.db")),
    plugins = listOf(
      LiteRtLmPlugin(appContext, device.info),
      LiteRtLmPlugin(appContext, device.info, gpu = true),
      LlamaCppPlugin(device.info, device.inferenceThreads, device::llamaCppProblem),
      xybrid,
      systemSpeech,
      scenes,
      SceneModelPlugin(device.info),
      RemoteSpeechPlugin(voiceboxAdapter) { registry.configFor(ServiceKind.VOICEBOX) },
      ComfyTemplatePlugin(comfyUiAdapter, { registry.configFor(ServiceKind.COMFY_UI) }),
      RemoteDuplexPlugin(sophonAdapter) { registry.configFor(ServiceKind.SOPHON_REALTIME) },
      blocked(
        locAvatarAdapter, setOf(AnimatePortrait.id), setOf(RenderAvatar.id),
        "LocAvatar sends video over WebRTC, which this build does not include",
      ),
      blocked(
        streamingSwapAdapter, emptySet(), setOf(TransformFrames.id),
        "StreamingSwap has not published its server or model",
      ),
      pairedMac,
    ),
    inventories = listOf(
      installer, xybrid, systemSpeech, scenes, ServiceInventory { registry.configs.value },
      ConversationPipelinePlugin.inventory, pairedMac,
    ),
    profiles = profiles,
    provisioner = installer,
    evidence = evidence,
    memoryBytes = device::memoryBytes,
    pipelines = { client -> listOf(ConversationPipelinePlugin(client, artifacts)) },
  )

  val orchestrator: SymbioticOrchestrator = SymbioticOrchestrator(registry, host, artifacts)

  val notebookStore by lazy { NotebookStore(AndroidSqlDatabase(appContext, "notebook.db")) }
  val notebook by lazy { Notebook(notebookStore, host) }
  val companionStore by lazy { CompanionStore(AndroidSqlDatabase(appContext, "companion.db")) }
  val companion by lazy { CompanionChat(companionStore, host) }

  val project: ProjectStore by lazy {
    val persistence = FileProjectPersistence(appContext.filesDir.resolve("project.json"))
    val starter = Project("project", beats = BeatKind.entries.map { Beat("beat-${it.name.lowercase()}", it) })
    ProjectStore(persistence.load() ?: ProjectSnapshot(starter), persistence)
  }
  val workflows by lazy {
    BeatWorkflows(
      host, artifacts, WorkflowLedger(appContext.filesDir.resolve("workflows")), PlatformClipExtractor(artifacts::file), { project },
    )
  }

  /** Finishes what the last process left, then makes sure one local text model gets installed. */
  fun start() {
    watchTemperature()
    scope.launch {
      host.start()
      host.collectGarbage()
      if (installer.bundles().none { GenerateText.id in it.operations }) {
        installer.installableFor(GenerateText.id, pin = null)?.let { ProvisionWorker.enqueue(appContext, it.digest) }
      }
      useSceneModel()
      workflows.resumeAll().forEach { result ->
        result.onFailure { Log.w(TAG, "A workflow could not resume: ${it.message}") }
      }
    }
  }

  /** Prefers the small vision model to the comparison of brightness, which stays as the fallback. */
  suspend fun useSceneModel() {
    val model = StarterCatalog.sceneModel
    if (profiles.defaultFor(DetectScenes.id) == model.digest) return
    if (installer.bundles().any { it.digest == model.digest }) {
      host.activate(DetectScenes.id, model.digest).onFailure { Log.w(TAG, "The scene model does not work here: ${it.message}") }
    } else if (device.info.problemWith(model.constraints) == null) {
      ProvisionWorker.enqueue(appContext, model.digest)
    }
  }

  /** Android wants memory back. Sharing memory between models returns after a quiet period. */
  fun onLowMemory() {
    host.onPressure(Pressure.CRITICAL)
    host.onPressure(thermalPressure(power.currentThermalStatus))
  }

  private fun watchTemperature() = power.addThermalStatusListener { host.onPressure(thermalPressure(it)) }

  private fun thermalPressure(status: Int) = when {
    status >= PowerManager.THERMAL_STATUS_SEVERE -> Pressure.CRITICAL
    status >= PowerManager.THERMAL_STATUS_MODERATE -> Pressure.ELEVATED
    else -> Pressure.NORMAL
  }

  private fun blocked(adapter: SymbioticServiceAdapter, operations: Set<String>, sessions: Set<String>, reason: String) =
    BlockedServicePlugin(adapter, { registry.configFor(adapter.kind) }, operations, sessions, reason)

  private companion object {
    const val TAG = "Symbiotic"
  }
}
