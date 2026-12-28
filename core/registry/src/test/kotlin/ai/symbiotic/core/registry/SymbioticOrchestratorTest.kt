package ai.symbiotic.core.registry

import ai.symbiotic.core.contracts.AudioPayload
import ai.symbiotic.core.contracts.KnowledgeCapability
import ai.symbiotic.core.contracts.KnowledgeSearchHit
import ai.symbiotic.core.contracts.NotebookSummary
import ai.symbiotic.core.contracts.RoutingPolicy
import ai.symbiotic.core.contracts.ServiceHealth
import ai.symbiotic.core.contracts.ServiceKind
import ai.symbiotic.core.contracts.ServiceNodeConfig
import ai.symbiotic.core.contracts.ServiceReachability
import ai.symbiotic.core.contracts.SourceIngestRequest
import ai.symbiotic.core.contracts.SourceSummary
import ai.symbiotic.core.contracts.SpeechRecognitionCapability
import ai.symbiotic.core.contracts.SpeechSynthesisCapability
import ai.symbiotic.core.contracts.SpeechSynthesisRequest
import ai.symbiotic.core.contracts.TranscriptResult
import ai.symbiotic.core.contracts.VoiceDescriptor
import ai.symbiotic.core.contracts.mesh.JobFailedException
import ai.symbiotic.core.host.DeviceProfiles
import ai.symbiotic.core.host.FileArtifactStore
import ai.symbiotic.core.host.InferenceHost
import ai.symbiotic.core.host.SqlJobJournal
import ai.symbiotic.core.host.testing.TestDatabase
import ai.symbiotic.core.providers.RemoteSpeechPlugin
import ai.symbiotic.core.providers.ServiceInventory
import ai.symbiotic.core.spi.RuntimePlugin
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SymbioticOrchestratorTest {

  @Test
  fun dictateToNotebookComposesVoiceboxAndOpenNotebook() = runTest {
    val ingested = mutableListOf<SourceIngestRequest>()
    val fakeVoicebox = object : SpeechSynthesisCapability, SpeechRecognitionCapability {
      override val kind = ServiceKind.VOICEBOX
      override suspend fun probe(config: ServiceNodeConfig) = ServiceHealth(kind, ServiceReachability.ONLINE)
      override suspend fun listVoices(config: ServiceNodeConfig) = listOf(VoiceDescriptor("v1", "Studio", kind))
      override suspend fun synthesize(config: ServiceNodeConfig, request: SpeechSynthesisRequest) =
        AudioPayload(byteArrayOf(7, 8, 9), "audio/wav", 24000, kind, request.voiceId)
      override suspend fun transcribe(
        config: ServiceNodeConfig,
        audioBytes: ByteArray,
        fileName: String,
        mimeType: String,
        language: String?,
        model: String?,
      ) = TranscriptResult(text = "Architecture notes from field walk", language = "en", provider = kind)
    }
    val fakeNotebook = object : KnowledgeCapability {
      override val kind = ServiceKind.OPEN_NOTEBOOK
      override suspend fun probe(config: ServiceNodeConfig) = ServiceHealth(kind, ServiceReachability.ONLINE)
      override suspend fun listNotebooks(config: ServiceNodeConfig) = listOf(NotebookSummary("nb:1", "Core"))
      override suspend fun createNotebook(config: ServiceNodeConfig, name: String, description: String) =
        NotebookSummary("nb:2", name, description)
      override suspend fun addSource(config: ServiceNodeConfig, request: SourceIngestRequest): SourceSummary {
        ingested += request
        return SourceSummary("src:1", request.title, "queued")
      }
      override suspend fun search(config: ServiceNodeConfig, query: String, limit: Int) =
        listOf(KnowledgeSearchHit("src:1", "Core", "Unified architecture summary", 0.99))
    }

    val registry = ServiceMeshRegistry(
      listOf(fakeVoicebox, fakeNotebook), initialRoutingPolicy = RoutingPolicy.PREFER_HOST_FALLBACK_ON_DEVICE,
    )
    val orchestrator = orchestrator(registry, listOf(RemoteSpeechPlugin(fakeVoicebox) { registry.configFor(ServiceKind.VOICEBOX) }))

    val result = orchestrator.dictateToNotebook(
      audioBytes = byteArrayOf(1, 2, 3),
      notebookId = "nb:1",
      title = "Walk Memo",
    )
    assertEquals("Architecture notes from field walk", result.transcript.text)
    assertEquals("src:1", result.ingestedSource.id)
    assertEquals(1, ingested.size)
    assertEquals("nb:1", ingested[0].notebookId)

    val speech = orchestrator.researchToSpeech(query = "architecture", voiceId = "v1")
    assertEquals(1, speech.hitCount)
    assertEquals(ServiceKind.VOICEBOX, speech.audio.provider)
    assertTrue(speech.synthesizedText.contains("Unified architecture summary"))
  }

  @Test
  fun sharedHostRewritesAllRemoteServicesOnly() {
    val registry = ServiceMeshRegistry(emptyList())
    registry.applySharedHost("studio.example.ts.net")

    assertEquals("http://studio.example.ts.net:17493", registry.configFor(ServiceKind.VOICEBOX).baseUrl)
    assertEquals("http://studio.example.ts.net:5055", registry.configFor(ServiceKind.OPEN_NOTEBOOK).baseUrl)
    assertEquals("http://studio.example.ts.net:8188", registry.configFor(ServiceKind.COMFY_UI).baseUrl)
    assertEquals("http://studio.example.ts.net:8780", registry.configFor(ServiceKind.SOPHON_REALTIME).baseUrl)
    assertEquals("http://studio.example.ts.net:8894", registry.configFor(ServiceKind.LOCAVATAR).baseUrl)
    assertEquals("", registry.configFor(ServiceKind.XYBRID).baseUrl)
    assertEquals("", registry.configFor(ServiceKind.STREAMING_SWAP).baseUrl)
  }

  @Test
  fun speechStaysOnTheDeviceUntilTheUserChoosesTheHost() = runTest {
    val voicebox = object : SpeechSynthesisCapability, SpeechRecognitionCapability {
      override val kind = ServiceKind.VOICEBOX
      var online = true
      override suspend fun probe(config: ServiceNodeConfig) =
        ServiceHealth(kind, if (online) ServiceReachability.ONLINE else ServiceReachability.UNREACHABLE)
      override suspend fun listVoices(config: ServiceNodeConfig) = emptyList<VoiceDescriptor>()
      override suspend fun synthesize(config: ServiceNodeConfig, request: SpeechSynthesisRequest) =
        AudioPayload(byteArrayOf(4, 5), "audio/mpeg", null, kind)
      override suspend fun transcribe(
        config: ServiceNodeConfig, audioBytes: ByteArray, fileName: String, mimeType: String, language: String?, model: String?,
      ) = error("not used")
    }
    val registry = ServiceMeshRegistry(listOf(voicebox))
    val orchestrator = orchestrator(registry, listOf(RemoteSpeechPlugin(voicebox) { registry.configFor(ServiceKind.VOICEBOX) }))
    val request = SpeechSynthesisRequest("Offline check")

    val refused = runCatching { orchestrator.synthesizeSpeech(request) }.exceptionOrNull()
    assertTrue(refused is JobFailedException)
    registry.setRoutingPolicy(RoutingPolicy.PREFER_HOST_FALLBACK_ON_DEVICE)
    assertEquals(ServiceKind.VOICEBOX, orchestrator.synthesizeSpeech(request).provider)
    voicebox.online = false
    assertTrue(runCatching { orchestrator.synthesizeSpeech(request) }.isFailure)
  }

  private fun orchestrator(registry: ServiceMeshRegistry, plugins: List<RuntimePlugin>): SymbioticOrchestrator {
    val store = FileArtifactStore(createTempDirectory("orchestrator").toFile())
    val host = InferenceHost(
      store, SqlJobJournal(TestDatabase()), plugins, listOf(ServiceInventory { registry.configs.value }), DeviceProfiles(null, "test"),
    )
    return SymbioticOrchestrator(registry, host, store)
  }

  @Test
  fun changingHostDropsOldCredentialsAndHealthButPreservesHttpsAndIpv6() = runTest {
    var calls = 0
    val adapter = object : SpeechSynthesisCapability, SpeechRecognitionCapability {
      override suspend fun transcribe(
        config: ServiceNodeConfig, audioBytes: ByteArray, fileName: String, mimeType: String, language: String?, model: String?,
      ) = error("not used")
      override val kind = ServiceKind.VOICEBOX
      override suspend fun probe(config: ServiceNodeConfig) = ServiceHealth(kind, ServiceReachability.ONLINE)
      override suspend fun listVoices(config: ServiceNodeConfig) = emptyList<VoiceDescriptor>()
      override suspend fun synthesize(config: ServiceNodeConfig, request: SpeechSynthesisRequest): AudioPayload =
        error("Disabled service was used ${++calls}")
    }
    val registry = ServiceMeshRegistry(listOf(adapter))
    registry.updateConfig(registry.configFor(adapter.kind).copy(authToken = "test-only"))
    registry.probe(adapter.kind)
    registry.applySharedHost("https://[fd12:3456::1]")
    val config = registry.configFor(adapter.kind)
    assertEquals("https://[fd12:3456::1]:17493", config.baseUrl)
    assertEquals("", config.authToken)
    assertEquals(ServiceReachability.UNPROBED, registry.health.value.getValue(adapter.kind).reachability)
    registry.updateConfig(config.copy(enabled = false))
    registry.probeAll()
    assertEquals(ServiceReachability.UNPROBED, registry.health.value.getValue(adapter.kind).reachability)
    registry.setRoutingPolicy(RoutingPolicy.HOST_ONLY)
    val services = orchestrator(registry, listOf(RemoteSpeechPlugin(adapter) { registry.configFor(adapter.kind) }))
    val result = runCatching { services.synthesizeSpeech(SpeechSynthesisRequest("Do not send")) }
    assertTrue(result.isFailure)
    assertEquals(0, calls)
  }

  @Test
  fun cancelledHostSpeechDoesNotStartLocalInference() = runTest {
    val started = CompletableDeferred<Unit>()
    val calls = mutableListOf<ServiceKind>()
    val voice = object : SpeechSynthesisCapability, SpeechRecognitionCapability {
      override val kind = ServiceKind.VOICEBOX
      override suspend fun probe(config: ServiceNodeConfig) = ServiceHealth(kind, ServiceReachability.ONLINE)
      override suspend fun listVoices(config: ServiceNodeConfig) = emptyList<VoiceDescriptor>()
      override suspend fun transcribe(
        config: ServiceNodeConfig, audioBytes: ByteArray, fileName: String, mimeType: String, language: String?, model: String?,
      ) = error("not used")
      override suspend fun synthesize(config: ServiceNodeConfig, request: SpeechSynthesisRequest): AudioPayload {
        calls += kind
        started.complete(Unit)
        kotlinx.coroutines.awaitCancellation()
      }
    }
    val registry = ServiceMeshRegistry(listOf(voice))
    registry.setRoutingPolicy(RoutingPolicy.PREFER_HOST_FALLBACK_ON_DEVICE)
    val services = orchestrator(registry, listOf(RemoteSpeechPlugin(voice) { registry.configFor(voice.kind) }))
    val call = async { services.synthesizeSpeech(SpeechSynthesisRequest("Cancelled")) }
    started.await()
    call.cancel()
    assertTrue(runCatching { call.await() }.exceptionOrNull() is kotlinx.coroutines.CancellationException)
    assertEquals(listOf(ServiceKind.VOICEBOX), calls)
  }

  @Test
  fun changingRouteAffectsNextRequestWithoutRestartingOrRedirectingTheFirst() = runTest {
    val started = CompletableDeferred<Unit>()
    val finish = CompletableDeferred<Unit>()
    val calls = mutableListOf<String>()
    fun voice(provider: ServiceKind) = object : SpeechSynthesisCapability, SpeechRecognitionCapability {
      override suspend fun transcribe(
        config: ServiceNodeConfig, audioBytes: ByteArray, fileName: String, mimeType: String, language: String?, model: String?,
      ) = error("not used")
      override val kind = provider
      override suspend fun probe(config: ServiceNodeConfig) = ServiceHealth(kind, ServiceReachability.ONLINE)
      override suspend fun listVoices(config: ServiceNodeConfig) = emptyList<VoiceDescriptor>()
      override suspend fun synthesize(config: ServiceNodeConfig, request: SpeechSynthesisRequest): AudioPayload {
        calls += "${kind.id} ${config.baseUrl} ${request.text}"
        if (request.text == "first") {
          started.complete(Unit)
          finish.await()
        }
        return AudioPayload(byteArrayOf(1, 2), "audio/pcm", 24000, kind)
      }
    }
    val adapter = voice(ServiceKind.VOICEBOX)
    val registry = ServiceMeshRegistry(listOf(adapter))
    val orchestrator = orchestrator(registry, listOf(RemoteSpeechPlugin(adapter) { registry.configFor(adapter.kind) }))
    registry.setRoutingPolicy(RoutingPolicy.HOST_ONLY)
    val first = async { orchestrator.synthesizeSpeech(SpeechSynthesisRequest("first")) }
    started.await()
    registry.applySharedHost("second.example")
    registry.setRoutingPolicy(RoutingPolicy.ON_DEVICE_ONLY)
    // No device runtime is installed in this JVM fixture. Device-only must never reach the host.
    assertTrue(runCatching { orchestrator.synthesizeSpeech(SpeechSynthesisRequest("phone")) }.isFailure)
    registry.setRoutingPolicy(RoutingPolicy.HOST_ONLY)
    assertEquals(ServiceKind.VOICEBOX, orchestrator.synthesizeSpeech(SpeechSynthesisRequest("third")).provider)
    finish.complete(Unit)
    assertEquals(ServiceKind.VOICEBOX, first.await().provider)
    assertEquals(listOf("voicebox http://127.0.0.1:17493 first",
      "voicebox http://second.example:17493 third"), calls)
  }

  @Test
  fun staleProbeCannotMarkANewEndpointHealthy() = runTest {
    val started = CompletableDeferred<Unit>()
    val finish = CompletableDeferred<Unit>()
    val adapter = object : ai.symbiotic.core.contracts.SymbioticServiceAdapter {
      override val kind = ServiceKind.COMFY_UI
      override suspend fun probe(config: ServiceNodeConfig): ServiceHealth {
        started.complete(Unit)
        finish.await()
        return ServiceHealth(kind, ServiceReachability.ONLINE)
      }
    }
    val registry = ServiceMeshRegistry(listOf(adapter))
    val pending = async { registry.probe(adapter.kind) }
    started.await()
    registry.updateConfig(registry.configFor(adapter.kind).copy(baseUrl = "https://studio.example"))
    finish.complete(Unit)
    pending.await()
    assertEquals(ServiceReachability.UNPROBED, registry.health.value.getValue(adapter.kind).reachability)
  }
}
