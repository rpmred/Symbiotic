package ai.symbiotic.core.host

import ai.symbiotic.core.spi.LoadConfig
import ai.symbiotic.core.spi.LoadedModel
import ai.symbiotic.core.spi.RuntimePlugin
import ai.symbiotic.core.spi.VerifiedBundle
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Keeps loaded weights warm in least-recently-used order. Only the holder of a slot may load. */
class ResidencyManager(
  private val clock: MeshClock,
  private val coResident: (ModelKey, ModelKey) -> Boolean,
) {
  private class Entry(
    val key: ModelKey,
    val model: LoadedModel,
    val config: LoadConfig,
    val hasWeights: Boolean,
    var leases: Int,
    var lastUsedMs: Long,
  ) {
    var doomed = false
  }

  inner class Lease internal constructor(
    val key: ModelKey,
    val model: LoadedModel,
    val coldLoadMs: Long,
    val warm: Boolean,
  ) {
    private var released = false

    suspend fun release() = withContext(NonCancellable) {
      mutex.withLock {
        if (released) return@withLock
        released = true
        val entry = entries[key]?.takeIf { it.model === model } ?: return@withLock
        entry.leases--
        entry.lastUsedMs = clock.nowMs()
        if (entry.doomed && entry.leases == 0) unload(entry)
      }
    }
  }

  private val mutex = Mutex()
  private val entries = LinkedHashMap<ModelKey, Entry>()

  @Volatile
  private var warmKeys: Set<ModelKey> = emptySet()

  fun isWarm(key: ModelKey): Boolean = key in warmKeys

  fun residentKeys(): Set<ModelKey> = warmKeys

  suspend fun acquire(plugin: RuntimePlugin, bundle: VerifiedBundle, config: LoadConfig): Lease {
    val key = ModelKey(plugin.pluginId, bundle.digest)
    val hasWeights = bundle.footprintBytes > 0
    mutex.withLock {
      val warm = entries[key]
      if (warm != null && !warm.doomed && warm.config.covers(config)) {
        warm.leases++
        return Lease(key, warm.model, coldLoadMs = 0, warm = true)
      }
      if (warm != null && warm.leases == 0) unload(warm)
      if (hasWeights) {
        // Free memory before loading, never after.
        entries.values.filter { it.hasWeights && it.leases == 0 && !coResident(it.key, key) }
          .sortedBy { it.lastUsedMs }
          .forEach { unload(it) }
        val held = entries.values.firstOrNull { it.hasWeights && it.key != key && !coResident(it.key, key) }
        check(held == null) { "${held?.key?.pluginId} still holds weights that cannot share memory" }
      }
    }
    val started = clock.nowMs()
    val model = plugin.load(bundle, config)
    val elapsed = clock.nowMs() - started
    return withContext(NonCancellable) {
      mutex.withLock {
        entries[key] = Entry(key, model, config, hasWeights, leases = 1, lastUsedMs = clock.nowMs())
        publish()
        Lease(key, model, elapsed, warm = false)
      }
    }
  }

  /** Unloads every model nobody is using. Returns how many were unloaded. */
  suspend fun evictIdle(): Int = mutex.withLock {
    val idle = entries.values.filter { it.leases == 0 }
    idle.forEach { unload(it) }
    idle.size
  }

  /** Unloads [key] now if idle, or as soon as its last lease ends. */
  suspend fun retire(key: ModelKey) = mutex.withLock {
    val entry = entries[key] ?: return@withLock
    if (entry.leases == 0) {
      unload(entry)
    } else {
      entry.doomed = true
      publish()
    }
  }

  /** Forgets models whose process died. They must not be unloaded, because nothing is left to call. */
  suspend fun forgetPlugin(pluginId: String) = mutex.withLock {
    entries.keys.removeAll { it.pluginId == pluginId }
    publish()
  }

  private suspend fun unload(entry: Entry) = withContext(NonCancellable) {
    entries.remove(entry.key)
    publish()
    entry.model.unload()
  }

  private fun publish() {
    warmKeys = entries.values.filterNot { it.doomed }.mapTo(HashSet()) { it.key }
  }

  private fun LoadConfig.covers(other: LoadConfig) =
    contextTokens >= other.contextTokens && requestedBackend == other.requestedBackend
}
