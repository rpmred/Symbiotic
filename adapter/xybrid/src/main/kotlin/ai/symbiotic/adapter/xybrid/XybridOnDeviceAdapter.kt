package ai.symbiotic.adapter.xybrid

import ai.symbiotic.core.contracts.ServiceHealth
import ai.symbiotic.core.contracts.ServiceKind
import ai.symbiotic.core.contracts.ServiceNodeConfig
import ai.symbiotic.core.contracts.ServiceReachability
import ai.symbiotic.core.contracts.SymbioticServiceAdapter
import ai.xybrid.Xybrid
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Setup and health of the on-device `ai.xybrid:xybrid-kotlin` runtime (Rust + ONNX Runtime FFI).
 * Inference goes through [XybridPlugin] and the host, never through this class.
 *
 * Truthfulness invariant:
 * - Reports `ON_DEVICE_NO_MODELS` when the native runtime is initialized but no models have been
 *   extracted into local storage yet.
 * - Reports `ON_DEVICE_READY` only when one or more validated models exist in the local cache.
 */
class XybridOnDeviceAdapter(
  private val appContext: Context,
) : SymbioticServiceAdapter {

  override val kind: ServiceKind = ServiceKind.XYBRID

  @Synchronized
  fun ensureInitialized() {
    if (Xybrid.isInitialized) return
    Xybrid.init(appContext)
    // Nothing may leave the device, and only the host decides when a model is unloaded.
    Xybrid.setSpeculativeCloud(false)
    Xybrid.setAutoRelease(false)
  }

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

  suspend fun downloadModel(modelId: String): List<String> = withContext(Dispatchers.IO) {
    require(modelId.isNotBlank()) { "Model ID must not be blank" }
    ensureInitialized()
    Xybrid.model(modelId.trim()).load().use {
      // Model is downloaded, extracted, and validated in local storage.
    }
    Xybrid.extractedModelIdsAsync()
  }
}
