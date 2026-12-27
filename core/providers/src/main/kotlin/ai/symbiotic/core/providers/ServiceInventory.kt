package ai.symbiotic.core.providers

import ai.symbiotic.core.contracts.ServiceKind
import ai.symbiotic.core.contracts.ServiceNodeConfig
import ai.symbiotic.core.contracts.SymbioticServiceAdapter
import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.spi.BundleOrigin
import ai.symbiotic.core.spi.InventorySource
import ai.symbiotic.core.spi.ProbeVerdict
import ai.symbiotic.core.spi.VerifiedBundle

/** Lists the endpoints the user enabled. Whether one answers is a separate question for its probe. */
class ServiceInventory(private val configs: () -> Map<ServiceKind, ServiceNodeConfig>) : InventorySource {
  override val sourceId = "services"

  override suspend fun bundles(): List<VerifiedBundle> = ServicePlugins.operations.mapNotNull { (kind, operations) ->
    val config = configs()[kind]?.takeIf { it.enabled && it.baseUrl.isNotBlank() } ?: return@mapNotNull null
    VerifiedBundle(
      digest = Digest.ofParts("service", kind.id, config.baseUrl, config.preferredModelId),
      displayName = kind.displayName,
      origin = BundleOrigin.REMOTE,
      pluginIds = setOf(kind.id),
      operations = operations,
      footprintBytes = 0,
      diskBytes = 0,
      assetId = config.baseUrl,
    )
  }
}

internal suspend fun SymbioticServiceAdapter.verdict(config: ServiceNodeConfig): ProbeVerdict {
  val health = probe(config)
  return if (health.isOperational) {
    ProbeVerdict.Pass
  } else {
    ProbeVerdict.Fail("${kind.displayName} is ${health.reachability.label.lowercase()}: ${health.errorDetail ?: health.summary}")
  }
}
