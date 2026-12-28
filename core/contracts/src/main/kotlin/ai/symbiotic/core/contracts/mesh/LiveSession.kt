package ai.symbiotic.core.contracts.mesh

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

@Serializable
enum class DropPolicy {
  /** Ordered tokens and audio. A full port suspends its producer. */
  NEVER,

  /** Preview frames. The oldest is dropped and counted. */
  DROP_OLDEST,
}

@Serializable
data class PortSpec(
  val capacity: Int,
  val dropPolicy: DropPolicy,
  /** Packets older than the newest one by more than this are late. Null disables the check. */
  val jitterWindowUs: Long? = null,
) {
  init {
    require(capacity in 1..4096) { "Port capacity must be between 1 and 4096" }
  }
}

interface LiveSessionSpec<Cfg : Any, InPkt : Any, OutPkt : Any> {
  val id: String
  val slotClass: SlotClass
  val input: PortSpec
  val output: PortSpec

  fun configRefs(config: Cfg): List<ArtifactRef> = emptyList()
}

data class SessionOptions(
  val callerId: String,
  val allowedLocations: List<ExecutionLocation> = listOf(ExecutionLocation.ON_DEVICE),
  val inlineScope: PrivacyScope = PrivacyScope.DEVICE_ONLY,
  val modelPin: ModelPin? = null,
  /** How long to wait for a slot before reporting overload. */
  val admissionTimeoutMs: Long = 5_000,
  /** The session closes when this job completes, so a lost owner cannot leave native work running. */
  val owner: Job? = null,
)

/** A media packet with its turn [epoch]. An interrupt starts a new epoch and retires the old one. */
data class Packet<out T : Any>(val epoch: Long, val timestampUs: Long, val value: T)

@Serializable
data class SessionTelemetry(
  val epoch: Long = 0,
  val received: Long = 0,
  val emitted: Long = 0,
  val droppedInput: Long = 0,
  val droppedOutput: Long = 0,
  val lateInput: Long = 0,
  val staleOutput: Long = 0,
  /** Time from the last interrupt until the provider stopped emitting for the old epoch. */
  val lastStopLatencyMs: Long? = null,
)

@Serializable
data class SessionReceipt(
  val sessionId: String,
  val specId: String,
  val pluginId: String,
  val bundleDigest: Digest,
  val actualBackend: String,
  val location: ExecutionLocation,
  val durationMs: Long,
  val telemetry: SessionTelemetry,
  val endReason: String,
)

interface LiveSession<in InPkt : Any, out OutPkt : Any> {
  val id: String
  val output: Flow<Packet<OutPkt>>
  val telemetry: SessionTelemetry

  /** Sends under the current epoch. Returns false when the packet was late or the session has ended. */
  suspend fun send(packet: InPkt, timestampUs: Long): Boolean

  /** Barge-in. Nothing from an earlier epoch reaches [output] after this returns. */
  suspend fun interrupt(): Long

  suspend fun close(): SessionReceipt

  suspend fun awaitEnd(): SessionReceipt
}

sealed interface SessionAdmission<in InPkt : Any, out OutPkt : Any> {
  data class Opened<InPkt : Any, OutPkt : Any>(val session: LiveSession<InPkt, OutPkt>) :
    SessionAdmission<InPkt, OutPkt>

  data class Overloaded(val scope: OverloadScope, val limit: Long) : SessionAdmission<Any, Nothing>

  data class Rejected(val code: RejectionCode, val reason: String) : SessionAdmission<Any, Nothing>
}
