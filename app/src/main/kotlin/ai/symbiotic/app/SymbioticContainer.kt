package ai.symbiotic.app

import ai.symbiotic.adapter.airi.AiriAdapter
import ai.symbiotic.adapter.comfyui.ComfyUiAdapter
import ai.symbiotic.adapter.frontier.LocAvatarAdapter
import ai.symbiotic.adapter.frontier.SophonRealtimeAdapter
import ai.symbiotic.adapter.frontier.StreamingSwapAdapter
import ai.symbiotic.adapter.opennotebook.OpenNotebookAdapter
import ai.symbiotic.adapter.voicebox.VoiceboxAdapter
import ai.symbiotic.adapter.xybrid.XybridOnDeviceAdapter
import ai.symbiotic.app.audio.AndroidAudioBridge
import ai.symbiotic.app.data.LocalNetworkAccess
import ai.symbiotic.app.data.MeshSettingsStore
import ai.symbiotic.core.registry.ServiceMeshRegistry
import ai.symbiotic.core.registry.SymbioticOrchestrator
import ai.symbiotic.core.transport.SymbioticTransport
import android.content.Context
import io.ktor.client.HttpClient

class SymbioticContainer(
  appContext: Context,
) {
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

  val orchestrator: SymbioticOrchestrator = SymbioticOrchestrator(registry)
}
