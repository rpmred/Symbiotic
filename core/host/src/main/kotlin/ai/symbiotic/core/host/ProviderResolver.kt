package ai.symbiotic.core.host

import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.ExecutionLocation
import ai.symbiotic.core.contracts.mesh.ModelPin
import ai.symbiotic.core.contracts.mesh.PrivacyScope
import ai.symbiotic.core.spi.InventorySource
import ai.symbiotic.core.spi.ProbeLevel
import ai.symbiotic.core.spi.ProbeVerdict
import ai.symbiotic.core.spi.RuntimePlugin
import ai.symbiotic.core.spi.VerifiedBundle

data class Provider(val plugin: RuntimePlugin, val bundle: VerifiedBundle, val reason: String) {
  val key: ModelKey get() = ModelKey(plugin.pluginId, bundle.digest)
}

data class RouteQuery(
  val operationId: String,
  val session: Boolean,
  val scope: PrivacyScope,
  val allowedLocations: List<ExecutionLocation>,
  val pin: ModelPin?,
  val deadlineMs: Long?,
  /** Providers that already failed this job for a reason a retry cannot fix. */
  val excluded: Set<ModelKey> = emptySet(),
)

data class Route(val providers: List<Provider>, val rejected: List<String>)

/**
 * The only place that decides who may run a request. Every first route, retry, pin, live session and
 * peer handoff passes the same checks.
 */
class ProviderResolver(
  private val plugins: List<RuntimePlugin>,
  private val inventories: List<InventorySource>,
  private val profiles: DeviceProfiles,
  private val isWarm: (ModelKey) -> Boolean,
  private val clock: MeshClock,
) {
  @Volatile
  private var retired: Set<Digest> = emptySet()

  fun setRetired(digest: Digest, value: Boolean) {
    synchronized(this) { retired = if (value) retired + digest else retired - digest }
  }

  suspend fun resolve(query: RouteQuery): Route {
    val rejected = mutableListOf<String>()
    val accepted = mutableListOf<Provider>()
    val bundles = inventories.flatMap { it.bundles() }.distinctBy { it.digest }
    for (plugin in plugins) {
      val supported = if (query.session) plugin.supportedSessions else plugin.supportedOperations
      if (query.operationId !in supported) continue
      for (bundle in bundles) {
        if (plugin.pluginId !in bundle.pluginIds || query.operationId !in bundle.operations) continue
        val problem = problemWith(plugin, bundle, query)
        if (problem == null) {
          accepted += Provider(plugin, bundle, "")
        } else {
          rejected += "${plugin.pluginId}/${bundle.displayName}: $problem"
        }
      }
    }
    val localProblem = rejected.joinToString("; ").ifEmpty { "no on-device provider supports ${query.operationId}" }
    // The Mac is a fallback for what the phone cannot do, never a faster alternative.
    val local = accepted.filter { it.plugin.location != ExecutionLocation.PAIRED_MAC }
    val pool = if (local.isNotEmpty()) local else accepted
    val default = profiles.defaultFor(query.operationId)
    val ranked = pool.sortedWith(
      compareBy<Provider> { query.allowedLocations.indexOf(it.plugin.location) }
        .thenByDescending { it.bundle.digest == default }
        .thenBy { expectedMs(it.key, query.operationId) },
    ).map { provider ->
      val reason = when {
        query.pin != null -> "pinned by the caller"
        provider.plugin.location == ExecutionLocation.PAIRED_MAC -> "local constraint: $localProblem"
        provider.bundle.digest == default -> "default for ${query.operationId}"
        else -> "lowest expected time among eligible providers"
      }
      provider.copy(reason = reason)
    }
    return Route(ranked, rejected)
  }

  /** Cold load plus the median run, using a neutral guess for anything not measured yet. */
  fun expectedMs(key: ModelKey, operationId: String): Long {
    val profile = profiles.profile(key)
    val load = if (isWarm(key)) 0L else profile.coldLoadMs() ?: 2_000L
    return load + (profile.operations[operationId]?.median() ?: 2_000L)
  }

  private suspend fun problemWith(plugin: RuntimePlugin, bundle: VerifiedBundle, query: RouteQuery): String? {
    val key = ModelKey(plugin.pluginId, bundle.digest)
    val location = plugin.location
    val pin = query.pin
    val profile = profiles.profile(key)
    return when {
      pin != null && (pin.bundleDigest != bundle.digest || (pin.pluginId != null && pin.pluginId != plugin.pluginId)) ->
        "not the pinned model"
      location !in query.allowedLocations -> "$location is not allowed"
      location != ExecutionLocation.ON_DEVICE && query.scope != PrivacyScope.PAIRED_PEER_ALLOWED ->
        "the data is limited to this device"
      bundle.digest in retired -> "the bundle is being removed"
      key in query.excluded -> "already failed for this request"
      profile.usable == false -> "failed its device probe: ${profile.problem}"
      isTooSlow(key, query) -> "cannot finish before the deadline"
      else -> {
        val level = if (location == ExecutionLocation.ON_DEVICE) ProbeLevel.STATIC else ProbeLevel.REACHABILITY
        (plugin.probe(bundle, level) as? ProbeVerdict.Fail)?.reason
      }
    }
  }

  /** Uses measurements only. A model that never ran is allowed to try. */
  private fun isTooSlow(key: ModelKey, query: RouteQuery): Boolean {
    val deadline = query.deadlineMs ?: return false
    val median = profiles.profile(key).operations[query.operationId]?.median() ?: return false
    return clock.nowMs() + median > deadline
  }
}
