package ai.symbiotic.core.host

import ai.symbiotic.core.contracts.mesh.Digest
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class ModelKey(val pluginId: String, val bundleDigest: Digest)

@Serializable
data class OperationProfile(
  val samples: Int = 0,
  val recentTotalMs: List<Long> = emptyList(),
  val recentFirstDeltaMs: List<Long> = emptyList(),
) {
  fun median(): Long? = recentTotalMs.sorted().getOrNull(recentTotalMs.size / 2)
}

@Serializable
data class ModelProfile(
  val key: ModelKey,
  /** Null until a load and an inference were attempted on this device build. */
  val usable: Boolean? = null,
  val problem: String? = null,
  val actualBackend: String? = null,
  val recentColdLoadMs: List<Long> = emptyList(),
  val operations: Map<String, OperationProfile> = emptyMap(),
  val peakMemoryBytes: Long? = null,
) {
  fun coldLoadMs(): Long? = recentColdLoadMs.sorted().getOrNull(recentColdLoadMs.size / 2)
}

/** A pair measured on this device. Its order does not matter. */
@Serializable
data class CoResidentPair(val a: ModelKey, val b: ModelKey, val measuredPeakBytes: Long)

/**
 * What this device build has shown about each model. A new build fingerprint starts from nothing,
 * because a driver update can break a model that used to work.
 */
class DeviceProfiles(private val file: File?, private val fingerprint: String) {
  @Serializable
  private data class Stored(
    val fingerprint: String,
    val models: List<ModelProfile> = emptyList(),
    val pairs: List<CoResidentPair> = emptyList(),
    val defaults: Map<String, Digest> = emptyMap(),
  )

  private var stored: Stored = file?.takeIf { it.exists() }
    ?.let { runCatching { Json.decodeFromString(Stored.serializer(), it.readText()) }.getOrNull() }
    ?.let { if (it.fingerprint == fingerprint) it else Stored(fingerprint, defaults = it.defaults) }
    ?: Stored(fingerprint)

  @Synchronized
  fun profile(key: ModelKey): ModelProfile = stored.models.firstOrNull { it.key == key } ?: ModelProfile(key)

  @Synchronized
  fun all(): List<ModelProfile> = stored.models

  fun recordUsable(key: ModelKey, backend: String) =
    update(key) { it.copy(usable = true, problem = null, actualBackend = backend) }

  fun recordUnusable(key: ModelKey, problem: String) = update(key) { it.copy(usable = false, problem = problem) }

  /** Lets a model that failed be tried again, for example after a reinstall. */
  fun forgetVerdict(key: ModelKey) = update(key) { it.copy(usable = null, problem = null) }

  /** Begin a new set of measured trials without carrying over old timings or usability. */
  fun beginCalibration(key: ModelKey) = update(key) { ModelProfile(key) }

  fun recordLoad(key: ModelKey, coldLoadMs: Long) =
    update(key) { it.copy(recentColdLoadMs = (it.recentColdLoadMs + coldLoadMs).takeLast(WINDOW)) }

  fun recordRun(key: ModelKey, operationId: String, totalMs: Long, firstDeltaMs: Long?, memoryBytes: Long?) =
    update(key) { profile ->
      val old = profile.operations[operationId] ?: OperationProfile()
      val next = OperationProfile(
        samples = old.samples + 1,
        recentTotalMs = (old.recentTotalMs + totalMs).takeLast(WINDOW),
        recentFirstDeltaMs = (old.recentFirstDeltaMs + listOfNotNull(firstDeltaMs)).takeLast(WINDOW),
      )
      profile.copy(
        operations = profile.operations + (operationId to next),
        peakMemoryBytes = listOfNotNull(profile.peakMemoryBytes, memoryBytes).maxOrNull(),
      )
    }

  @Synchronized
  fun coResident(a: ModelKey, b: ModelKey): Boolean = stored.pairs.any { (it.a == a && it.b == b) || (it.a == b && it.b == a) }

  /** Records that both models were loaded and ran together on this device within its memory. */
  @Synchronized
  fun allowCoResidency(pair: CoResidentPair) = save(
    stored.copy(pairs = stored.pairs.filterNot { setOf(it.a, it.b) == setOf(pair.a, pair.b) } + pair),
  )

  @Synchronized
  fun defaultFor(operationId: String): Digest? = stored.defaults[operationId]

  @Synchronized
  fun setDefault(operationId: String, digest: Digest?) =
    save(stored.copy(defaults = if (digest == null) stored.defaults - operationId else stored.defaults + (operationId to digest)))

  @Synchronized
  private fun update(key: ModelKey, change: (ModelProfile) -> ModelProfile) {
    val next = change(profile(key))
    save(stored.copy(models = stored.models.filterNot { it.key == key } + next))
  }

  private fun save(next: Stored) {
    stored = next
    file?.let { writeAtomically(it, Json.encodeToString(Stored.serializer(), next)) }
  }

  private companion object {
    const val WINDOW = 32
  }
}
