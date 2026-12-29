package ai.symbiotic.core.spi

import ai.symbiotic.core.contracts.mesh.ArtifactRef
import ai.symbiotic.core.contracts.mesh.CancelDisposition
import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.ExecutionLocation
import ai.symbiotic.core.contracts.mesh.FailureCode
import ai.symbiotic.core.contracts.mesh.LiveSessionSpec
import ai.symbiotic.core.contracts.mesh.Operation
import ai.symbiotic.core.contracts.mesh.Packet
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.Flow

enum class ProbeLevel {
  /** Files, ABI and device constraints, without loading weights. */
  STATIC,

  /** Reachability of a remote endpoint. */
  REACHABILITY,
}

sealed interface ProbeVerdict {
  data object Pass : ProbeVerdict

  /** [reason] names the exact problem, such as an unsupported operator or a mismatched tokenizer. */
  data class Fail(val reason: String) : ProbeVerdict
}

data class LoadConfig(val contextTokens: Int = 2048, val requestedBackend: String = "auto")

/** Set once. Listeners run immediately if the signal is already set. */
class CancelSignal {
  private val cancelled = AtomicBoolean(false)
  private val listeners = CopyOnWriteArrayList<() -> Unit>()

  val isCancelled: Boolean get() = cancelled.get()

  fun cancel() {
    if (cancelled.compareAndSet(false, true)) listeners.forEach { runCatching(it) }
  }

  /** [listener] may be called twice if it is added while the signal fires, so it must be idempotent. */
  fun onCancel(listener: () -> Unit): AutoCloseable {
    listeners += listener
    if (isCancelled) listener()
    return AutoCloseable { listeners -= listener }
  }
}

sealed interface PluginResult<out O : Any> {
  data class Completed<O : Any>(
    val output: O,
    /** Set by a peer or a service that knows more than the plugin about what ran. */
    val remote: RemoteProvenance? = null,
  ) : PluginResult<O>

  data class Failed(val code: FailureCode, val message: String, val transient: Boolean) : PluginResult<Nothing>

  data class Cancelled(val disposition: CancelDisposition) : PluginResult<Nothing>
}

data class RemoteProvenance(val peerId: String, val modelDigest: Digest, val backend: String)

/**
 * The only way a plugin reads and writes payloads. Outputs inherit the strictest scope of the job's
 * inputs, so a plugin cannot loosen it.
 */
interface ArtifactAccess {
  suspend fun open(ref: ArtifactRef): InputStream

  suspend fun write(mimeType: String, source: InputStream): ArtifactRef
}

suspend fun ArtifactAccess.write(mimeType: String, bytes: ByteArray): ArtifactRef =
  write(mimeType, bytes.inputStream())

suspend fun ArtifactAccess.read(ref: ArtifactRef): ByteArray = open(ref).use { it.readBytes() }

/**
 * An engine adapter. It must not admit work, keep state between calls, send inputs anywhere its
 * [location] does not declare, or load a bundle other than the one it was given.
 */
interface RuntimePlugin {
  val pluginId: String

  /** Only explicitly pinned trials can run this backend until it has passed on this device. */
  val requiresCalibration: Boolean get() = false
  val supportedOperations: Set<String>
  val supportedSessions: Set<String> get() = emptySet()
  val location: ExecutionLocation get() = ExecutionLocation.ON_DEVICE

  suspend fun probe(bundle: VerifiedBundle, level: ProbeLevel): ProbeVerdict

  suspend fun load(bundle: VerifiedBundle, config: LoadConfig): LoadedModel
}

/** A plugin whose native work runs in a process that can be killed without harming the application. */
interface ReapablePlugin : RuntimePlugin {
  /** Returns once the worker is confirmed dead. Every model it had loaded is gone. */
  suspend fun reap()
}

interface LoadedModel {
  val bundleDigest: Digest
  val actualBackend: String
  val estimatedFootprintBytes: Long

  suspend fun <I : Any, D : Any, O : Any> execute(
    operation: Operation<I, D, O>,
    input: I,
    artifacts: ArtifactAccess,
    emitDelta: suspend (D) -> Unit,
    cancelSignal: CancelSignal,
  ): PluginResult<O>

  suspend fun unload()
}

interface LiveModel : LoadedModel {
  /**
   * Runs until [input] completes or [cancelSignal] fires. Each output packet carries the epoch of the
   * input that caused it. [currentEpoch] moves when the caller interrupts, and work for an older
   * epoch must stop.
   */
  suspend fun <Cfg : Any, InPkt : Any, OutPkt : Any> stream(
    spec: LiveSessionSpec<Cfg, InPkt, OutPkt>,
    config: Cfg,
    input: Flow<Packet<InPkt>>,
    currentEpoch: () -> Long,
    artifacts: ArtifactAccess,
    emit: suspend (Packet<OutPkt>) -> Unit,
    cancelSignal: CancelSignal,
  )
}

/** Supplies what the device is, for constraint checks and profile keys. */
data class DeviceInfo(
  val fingerprint: String,
  val model: String,
  val socModel: String,
  val abis: List<String>,
  val apiLevel: Int,
  val totalRamBytes: Long,
) {
  /** Explains why [constraints] rule this device out, or returns null. */
  fun problemWith(constraints: BundleConstraints): String? = when {
    constraints.abis.none { it in abis } -> "Needs ${constraints.abis.joinToString()}, device has ${abis.joinToString()}"
    apiLevel < constraints.minApi -> "Needs Android API ${constraints.minApi}, device has $apiLevel"
    totalRamBytes < constraints.minTotalRamBytes ->
      "Needs ${constraints.minTotalRamBytes shr 20} MB of RAM, device has ${totalRamBytes shr 20} MB"
    constraints.socModels.isNotEmpty() && socModel !in constraints.socModels ->
      "Compiled for ${constraints.socModels.joinToString()}, device has $socModel"
    else -> null
  }
}
