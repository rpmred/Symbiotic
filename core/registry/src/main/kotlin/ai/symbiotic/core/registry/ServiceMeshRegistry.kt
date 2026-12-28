package ai.symbiotic.core.registry

import ai.symbiotic.core.contracts.AudioPayload
import ai.symbiotic.core.contracts.KnowledgeCapability
import ai.symbiotic.core.contracts.MediaGraphCapability
import ai.symbiotic.core.contracts.MediaOutputRef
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
import ai.symbiotic.core.contracts.SymbioticServiceAdapter
import ai.symbiotic.core.contracts.TranscriptResult
import ai.symbiotic.core.contracts.VideoAvatarCapability
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

object ServiceMeshDefaults {
  const val DEFAULT_HOST = "127.0.0.1"

  fun defaultConfigs(host: String = DEFAULT_HOST): Map<ServiceKind, ServiceNodeConfig> =
    ServiceKind.entries.associateWith { kind ->
      val baseUrl = when {
        kind.defaultPort != null && kind.locality != ai.symbiotic.core.contracts.ExecutionLocality.RESEARCH_PENDING ->
          "http://$host:${kind.defaultPort}"
        else -> ""
      }
      ServiceNodeConfig(
        kind = kind,
        baseUrl = baseUrl,
        enabled = kind.locality != ai.symbiotic.core.contracts.ExecutionLocality.RESEARCH_PENDING,
      )
    }

  fun initialHealth(): Map<ServiceKind, ServiceHealth> =
    ServiceKind.entries.associateWith { kind ->
      val reachability = if (kind.locality == ai.symbiotic.core.contracts.ExecutionLocality.RESEARCH_PENDING) {
        ServiceReachability.RESEARCH_PENDING
      } else {
        ServiceReachability.UNPROBED
      }
      ServiceHealth(
        kind = kind,
        reachability = reachability,
        summary = if (reachability == ServiceReachability.RESEARCH_PENDING) {
          "Configure a custom worker for live video filters. StreamingSwap weights are not bundled."
        } else {
          "Not probed yet"
        },
      )
    }
}

class ServiceMeshRegistry(
  adapters: List<SymbioticServiceAdapter>,
  initialConfigs: Map<ServiceKind, ServiceNodeConfig> = ServiceMeshDefaults.defaultConfigs(),
  initialRoutingPolicy: RoutingPolicy = RoutingPolicy.PREFER_HOST_FALLBACK_ON_DEVICE,
) {
  private val adapterMap: Map<ServiceKind, SymbioticServiceAdapter> = adapters.associateBy { it.kind }

  private val _configs = MutableStateFlow(initialConfigs)
  val configs: StateFlow<Map<ServiceKind, ServiceNodeConfig>> = _configs.asStateFlow()

  private val _health = MutableStateFlow(ServiceMeshDefaults.initialHealth())
  val health: StateFlow<Map<ServiceKind, ServiceHealth>> = _health.asStateFlow()

  private val _routingPolicy = MutableStateFlow(initialRoutingPolicy)
  val routingPolicy: StateFlow<RoutingPolicy> = _routingPolicy.asStateFlow()

  fun adapterFor(kind: ServiceKind): SymbioticServiceAdapter? = adapterMap[kind]

  inline fun <reified T : SymbioticServiceAdapter> capabilityFor(kind: ServiceKind): T? =
    adapterFor(kind) as? T

  fun configFor(kind: ServiceKind): ServiceNodeConfig =
    _configs.value[kind] ?: ServiceMeshDefaults.defaultConfigs()[kind]!!

  fun updateConfig(config: ServiceNodeConfig) {
    if (config != configFor(config.kind)) {
      _health.update { it + (config.kind to ServiceMeshDefaults.initialHealth().getValue(config.kind)) }
    }
    _configs.update { current -> current + (config.kind to config) }
  }

  fun replaceAllConfigs(configs: Map<ServiceKind, ServiceNodeConfig>) {
    _configs.value = configs
  }

  fun applySharedHost(host: String) {
    val raw = host.trim().trimEnd('/')
    val scheme = if (raw.startsWith("https://", true)) "https" else "http"
    val address = raw.substringAfter("://")
    val authority = if (address.count { it == ':' } > 1 && !address.startsWith("[")) "[$address]" else address
    val uri = runCatching { java.net.URI("$scheme://$authority") }.getOrNull()
    require(uri?.host != null && uri.userInfo == null && uri.path.isEmpty() && uri.query == null && uri.fragment == null) {
      "Enter a hostname or IP address without a path"
    }
    val cleanHost = uri!!.host
    val previous = _configs.value
    _configs.update { current ->
      current.mapValues { (kind, cfg) ->
        if (kind.defaultPort != null && kind.locality == ai.symbiotic.core.contracts.ExecutionLocality.REMOTE_HOST) {
          val endpoint = "$scheme://$cleanHost:${kind.defaultPort}"
          cfg.copy(baseUrl = endpoint, authToken = if (endpoint == cfg.baseUrl) cfg.authToken else "")
        } else {
          cfg
        }
      }
    }
    val defaults = ServiceMeshDefaults.initialHealth()
    _health.update { current ->
      current.mapValues { (kind, prior) -> if (previous[kind] == configFor(kind)) prior else defaults.getValue(kind) }
    }
  }

  fun setRoutingPolicy(policy: RoutingPolicy) {
    _routingPolicy.value = policy
  }

  suspend fun probe(kind: ServiceKind): ServiceHealth {
    val adapter = adapterMap[kind]
      ?: return ServiceHealth(
        kind = kind,
        reachability = ServiceReachability.UNREACHABLE,
        checkedAtEpochMs = System.currentTimeMillis(),
        errorDetail = "No adapter registered for ${kind.displayName}",
      )
    val config = configFor(kind)
    if (!config.enabled) return _health.value.getValue(kind)
    val result = adapter.probe(config)
    if (configFor(kind) != config) return _health.value.getValue(kind)
    _health.update { current -> current + (kind to result) }
    return result
  }

  suspend fun probeAll(): Map<ServiceKind, ServiceHealth> = coroutineScope {
    val results = ServiceKind.entries.map { kind ->
      async { kind to probe(kind) }
    }.awaitAll().toMap()
    results
  }
}

data class DictateToNotebookResult(
  val transcript: TranscriptResult,
  val ingestedSource: SourceSummary,
)

data class ResearchToSpeechResult(
  val synthesizedText: String,
  val audio: AudioPayload,
  val hitCount: Int,
)

/**
 * Cross-project orchestrator composing the 6 capability contracts across independent services
 * without modifying upstream servers.
 */
class SymbioticOrchestrator(
  private val registry: ServiceMeshRegistry,
) {
  suspend fun synthesizeSpeech(request: SpeechSynthesisRequest): AudioPayload {
    val policy = registry.routingPolicy.value
    val voiceboxAdapter = registry.capabilityFor<SpeechSynthesisCapability>(ServiceKind.VOICEBOX)
    val xybridAdapter = registry.capabilityFor<SpeechSynthesisCapability>(ServiceKind.XYBRID)
    val voiceboxCfg = registry.configFor(ServiceKind.VOICEBOX)
    val xybridCfg = registry.configFor(ServiceKind.XYBRID)

    return when (policy) {
      RoutingPolicy.HOST_ONLY -> {
        check(voiceboxCfg.enabled) { "Voicebox is disabled" }
        requireNotNull(voiceboxAdapter) { "Voicebox adapter not registered" }
        voiceboxAdapter.synthesize(voiceboxCfg, request)
      }
      RoutingPolicy.ON_DEVICE_ONLY -> {
        check(xybridCfg.enabled) { "Xybrid is disabled" }
        requireNotNull(xybridAdapter) { "Xybrid on-device adapter not registered" }
        xybridAdapter.synthesize(xybridCfg, request)
      }
      RoutingPolicy.PREFER_HOST_FALLBACK_ON_DEVICE -> {
        val primaryError = if (voiceboxAdapter != null && voiceboxCfg.enabled && voiceboxCfg.baseUrl.isNotBlank()) {
          runCatching { return voiceboxAdapter.synthesize(voiceboxCfg, request) }.exceptionOrNull()
        } else {
          null
        }
        if (primaryError is kotlinx.coroutines.CancellationException) throw primaryError
        val xybridHealth = registry.health.value[ServiceKind.XYBRID]
        if (xybridAdapter != null && xybridCfg.enabled && xybridHealth?.reachability == ServiceReachability.ON_DEVICE_READY) {
          xybridAdapter.synthesize(xybridCfg, request.copy(voiceId = null, model = null))
        } else {
          throw primaryError ?: IllegalStateException("Neither Voicebox host nor on-device Xybrid is ready")
        }
      }
    }
  }

  suspend fun transcribeSpeech(
    audioBytes: ByteArray,
    fileName: String = "dictation.wav",
    language: String? = null,
  ): TranscriptResult {
    val policy = registry.routingPolicy.value
    val voiceboxAdapter = registry.capabilityFor<SpeechRecognitionCapability>(ServiceKind.VOICEBOX)
    val xybridAdapter = registry.capabilityFor<SpeechRecognitionCapability>(ServiceKind.XYBRID)
    val voiceboxCfg = registry.configFor(ServiceKind.VOICEBOX)
    val xybridCfg = registry.configFor(ServiceKind.XYBRID)

    return when (policy) {
      RoutingPolicy.HOST_ONLY -> {
        check(voiceboxCfg.enabled) { "Voicebox is disabled" }
        requireNotNull(voiceboxAdapter) { "Voicebox adapter not registered" }
        voiceboxAdapter.transcribe(voiceboxCfg, audioBytes, fileName = fileName, language = language)
      }
      RoutingPolicy.ON_DEVICE_ONLY -> {
        check(xybridCfg.enabled) { "Xybrid is disabled" }
        requireNotNull(xybridAdapter) { "Xybrid on-device adapter not registered" }
        xybridAdapter.transcribe(xybridCfg, audioBytes, fileName = fileName, language = language)
      }
      RoutingPolicy.PREFER_HOST_FALLBACK_ON_DEVICE -> {
        val primaryError = if (voiceboxAdapter != null && voiceboxCfg.enabled && voiceboxCfg.baseUrl.isNotBlank()) {
          runCatching {
            return voiceboxAdapter.transcribe(voiceboxCfg, audioBytes, fileName = fileName, language = language)
          }.exceptionOrNull()
        } else {
          null
        }
        if (primaryError is kotlinx.coroutines.CancellationException) throw primaryError
        val xybridHealth = registry.health.value[ServiceKind.XYBRID]
        if (xybridAdapter != null && xybridCfg.enabled && xybridHealth?.reachability == ServiceReachability.ON_DEVICE_READY) {
          xybridAdapter.transcribe(xybridCfg, audioBytes, fileName = fileName, language = language)
        } else {
          throw primaryError ?: IllegalStateException("Neither Voicebox host nor on-device Xybrid is ready")
        }
      }
    }
  }

  /** Pipeline 1: Voicebox/Xybrid STT -> Open Notebook source ingestion. */
  suspend fun dictateToNotebook(
    audioBytes: ByteArray,
    notebookId: String,
    title: String,
    language: String? = null,
  ): DictateToNotebookResult {
    val transcript = transcribeSpeech(audioBytes = audioBytes, language = language)
    require(transcript.text.isNotBlank()) { "Transcription returned empty text" }
    val knowledge = requireNotNull(registry.capabilityFor<KnowledgeCapability>(ServiceKind.OPEN_NOTEBOOK)) {
      "Open Notebook adapter not registered"
    }
    val source = knowledge.addSource(
      config = registry.configFor(ServiceKind.OPEN_NOTEBOOK),
      request = SourceIngestRequest(
        notebookId = notebookId,
        title = title,
        content = transcript.text,
        sourceType = "text",
      ),
    )
    return DictateToNotebookResult(transcript = transcript, ingestedSource = source)
  }

  /** Pipeline 2: Open Notebook search -> Voicebox/Xybrid speech synthesis. */
  suspend fun researchToSpeech(
    query: String,
    voiceId: String? = null,
    limit: Int = 3,
  ): ResearchToSpeechResult {
    val knowledge = requireNotNull(registry.capabilityFor<KnowledgeCapability>(ServiceKind.OPEN_NOTEBOOK)) {
      "Open Notebook adapter not registered"
    }
    val hits = knowledge.search(registry.configFor(ServiceKind.OPEN_NOTEBOOK), query = query, limit = limit)
    require(hits.isNotEmpty()) { "Open Notebook search returned no matching sources for \"$query\"" }
    val textToSpeak = hits.joinToString("\n\n") { hit ->
      if (hit.title.isNotBlank()) "${hit.title}. ${hit.snippet}" else hit.snippet
    }
    val audio = synthesizeSpeech(SpeechSynthesisRequest(text = textToSpeak, voiceId = voiceId))
    return ResearchToSpeechResult(synthesizedText = textToSpeak, audio = audio, hitCount = hits.size)
  }

  /** Pipeline 3: ComfyUI rendered image -> LocAvatar live portrait upload. */
  suspend fun sendComfyOutputToAvatarPortrait(output: MediaOutputRef): String {
    val comfy = requireNotNull(registry.capabilityFor<MediaGraphCapability>(ServiceKind.COMFY_UI)) {
      "ComfyUI adapter not registered"
    }
    val avatar = requireNotNull(registry.capabilityFor<VideoAvatarCapability>(ServiceKind.LOCAVATAR)) {
      "LocAvatar adapter not registered"
    }
    val bytes = comfy.fetchAssetBytes(registry.configFor(ServiceKind.COMFY_UI), output)
    return avatar.uploadPortrait(
      config = registry.configFor(ServiceKind.LOCAVATAR),
      imageBytes = bytes,
      filename = output.filename,
    )
  }
}
