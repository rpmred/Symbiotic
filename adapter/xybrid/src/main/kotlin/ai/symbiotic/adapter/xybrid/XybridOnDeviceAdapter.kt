package ai.symbiotic.adapter.xybrid

import ai.symbiotic.core.contracts.AudioPayload
import ai.symbiotic.core.contracts.ServiceHealth
import ai.symbiotic.core.contracts.ServiceKind
import ai.symbiotic.core.contracts.ServiceNodeConfig
import ai.symbiotic.core.contracts.ServiceReachability
import ai.symbiotic.core.contracts.SpeechRecognitionCapability
import ai.symbiotic.core.contracts.SpeechSynthesisCapability
import ai.symbiotic.core.contracts.SpeechSynthesisRequest
import ai.symbiotic.core.contracts.TranscriptResult
import ai.symbiotic.core.contracts.VoiceDescriptor
import ai.xybrid.Envelope
import ai.xybrid.Xybrid
import ai.xybrid.XybridEnvelopeKind
import ai.xybrid.run
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Real on-device inference adapter wrapping `ai.xybrid:xybrid-kotlin` (Rust + ONNX Runtime FFI).
 *
 * Truthfulness invariant:
 * - Reports `ON_DEVICE_NO_MODELS` when the native runtime is initialized but no models have been
 *   extracted into local storage yet.
 * - Reports `ON_DEVICE_READY` only when one or more validated models exist in the local cache.
 */
class XybridOnDeviceAdapter(
  private val appContext: Context,
) : SpeechSynthesisCapability, SpeechRecognitionCapability {

  override val kind: ServiceKind = ServiceKind.XYBRID

  fun ensureInitialized() {
    if (!Xybrid.isInitialized) {
      Xybrid.init(appContext)
    }
  }

  fun releaseIdleModels(): Int =
    if (Xybrid.isInitialized) Xybrid.releaseMemory() else 0

  override suspend fun probe(config: ServiceNodeConfig): ServiceHealth = withContext(Dispatchers.IO) {
    runCatching {
      ensureInitialized()
      val extractedIds = Xybrid.extractedModelIdsAsync()
      val cache = Xybrid.modelCacheStatusAsync()
      val sizeMb = cache.totalSizeBytes.toDouble() / (1024.0 * 1024.0)

      if (extractedIds.isEmpty()) {
        ServiceHealth(
          kind = kind,
          reachability = ServiceReachability.ON_DEVICE_NO_MODELS,
          checkedAtEpochMs = System.currentTimeMillis(),
          accelerator = "On-device ARM64 (Rust + ONNX)",
          summary = "Runtime ready · 0 cached models (${String.format("%.1f", sizeMb)} MB cache)",
          discoveredCapabilities = listOf("Runtime initialized"),
        )
      } else {
        ServiceHealth(
          kind = kind,
          reachability = ServiceReachability.ON_DEVICE_READY,
          checkedAtEpochMs = System.currentTimeMillis(),
          accelerator = "On-device ARM64 (Rust + ONNX)",
          summary = "${extractedIds.size} offline model(s) ready · ${String.format("%.1f", sizeMb)} MB",
          discoveredCapabilities = extractedIds,
        )
      }
    }.getOrElse { err ->
      ServiceHealth(
        kind = kind,
        reachability = ServiceReachability.UNREACHABLE,
        checkedAtEpochMs = System.currentTimeMillis(),
        errorDetail = err.message ?: err::class.simpleName,
      )
    }
  }

  suspend fun downloadAndLoadModel(modelId: String): List<String> = withContext(Dispatchers.IO) {
    require(modelId.isNotBlank()) { "Model ID must not be blank" }
    ensureInitialized()
    Xybrid.model(modelId.trim()).load().use {
      // Model is downloaded, extracted, and validated in local storage.
    }
    Xybrid.extractedModelIdsAsync()
  }

  override suspend fun listVoices(config: ServiceNodeConfig): List<VoiceDescriptor> = withContext(Dispatchers.IO) {
    ensureInitialized()
    val modelId = resolveModelId(config.preferredModelId)
      ?: return@withContext emptyList()
    Xybrid.model(modelId).load().use { model ->
      model.voices().map { voice ->
        VoiceDescriptor(
          id = voice.id,
          name = voice.name,
          provider = kind,
          engine = modelId,
          language = voice.language,
        )
      }
    }
  }

  override suspend fun synthesize(
    config: ServiceNodeConfig,
    request: SpeechSynthesisRequest,
  ): AudioPayload = withContext(Dispatchers.IO) {
    ensureInitialized()
    val modelId = resolveModelId(request.model?.takeIf { it.isNotBlank() } ?: config.preferredModelId)
      ?: error("No on-device Xybrid TTS model cached. Download a model ID first.")
    val envelope = if (!request.voiceId.isNullOrBlank()) {
      Envelope.text(request.text, voiceId = request.voiceId!!, speed = request.speed.toDouble())
    } else {
      Envelope.text(request.text)
    }
    val result = Xybrid.model(modelId).load().use { model ->
      model.run(envelope)
    }
    val audioKind = result.envelope.kind as? XybridEnvelopeKind.Audio
      ?: error("Xybrid model '$modelId' did not return audio output (${result.outputType})")
    AudioPayload(
      bytes = audioKind.bytes,
      mimeType = "audio/pcm",
      sampleRateHz = 24_000,
      provider = kind,
      voiceId = request.voiceId,
    )
  }

  override suspend fun transcribe(
    config: ServiceNodeConfig,
    audioBytes: ByteArray,
    fileName: String,
    mimeType: String,
    language: String?,
    model: String?,
  ): TranscriptResult = withContext(Dispatchers.IO) {
    ensureInitialized()
    val modelId = resolveModelId(model?.takeIf { it.isNotBlank() } ?: config.preferredModelId)
      ?: error("No on-device Xybrid ASR model cached. Download a model ID first.")
    val envelope = Envelope.audio(bytes = audioBytes, sampleRate = 16000u, channels = 1u)
    val result = Xybrid.model(modelId).load().use { loaded ->
      loaded.run(envelope)
    }
    val textKind = result.envelope.kind as? XybridEnvelopeKind.Text
      ?: error("Xybrid model '$modelId' did not return text output (${result.outputType})")
    TranscriptResult(
      text = textKind.text,
      language = language,
      provider = kind,
    )
  }

  private suspend fun resolveModelId(preferred: String): String? {
    val trimmed = preferred.trim()
    if (trimmed.isNotEmpty() && Xybrid.hasCachedModelDataAsync(trimmed)) {
      return trimmed
    }
    return Xybrid.extractedModelIdsAsync().firstOrNull()
  }
}
