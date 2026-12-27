package ai.symbiotic.core.contracts.mesh

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

@Serializable
@JvmInline
value class JobId(val value: String)

@Serializable
enum class ExecutionLocation {
  ON_DEVICE,

  /** An endpoint the user configured by hand, such as Voicebox or ComfyUI. */
  CONFIGURED_SERVICE,

  /** The authenticated paired Mac, used only for a stage the phone cannot run. */
  PAIRED_MAC,
}

@Serializable
enum class JobPriority { BACKGROUND, NORMAL, INTERACTIVE }

@Serializable
enum class PersistenceClass {
  /** Resumed after process death. */
  DURABLE,

  /** Journaled, but marked interrupted after process death. */
  PROCESS_BOUND,
}

/** Fails visibly when unavailable. The host never substitutes another model for a pin. */
@Serializable
data class ModelPin(val bundleDigest: Digest, val pluginId: String? = null)

@Serializable
data class WorkflowHint(val groupId: String, val workflowDeadlineMs: Long? = null, val remainingStages: Int = 0)

@Serializable
data class RequestOptions(
  val callerId: String,
  val idempotencyKey: String,
  /** Wall-clock epoch milliseconds. */
  val deadlineMs: Long? = null,
  val priority: JobPriority = JobPriority.NORMAL,
  val persistence: PersistenceClass = PersistenceClass.DURABLE,
  /** Listed in order of preference. */
  val allowedLocations: List<ExecutionLocation> = listOf(ExecutionLocation.ON_DEVICE),
  /** Scope of data carried inline in the input, such as a prompt. */
  val inlineScope: PrivacyScope = PrivacyScope.DEVICE_ONLY,
  val modelPin: ModelPin? = null,
  val workflowHint: WorkflowHint? = null,
)

@Serializable
enum class RejectionCode {
  INVALID_INPUT,
  UNKNOWN_ARTIFACT,
  IDEMPOTENCY_CONFLICT,
  PRIVACY_VIOLATION,
  UNSUPPORTED_OPERATION,
  DEADLINE_PASSED,
  HOST_STOPPED,
}

@Serializable
enum class OverloadScope { CALLER_COUNT, GLOBAL_COUNT, CALLER_BYTES, GLOBAL_BYTES, SESSIONS }

sealed interface Admission<out D : Any, out O : Any> {
  data class Accepted<D : Any, O : Any>(
    val handle: JobHandle<D, O>,
    /** True when the request attached to a job that already existed. */
    val attached: Boolean,
  ) : Admission<D, O>

  data class Overloaded(val scope: OverloadScope, val limit: Long) : Admission<Nothing, Nothing>

  data class Rejected(val code: RejectionCode, val reason: String) : Admission<Nothing, Nothing>
}

@Serializable
enum class JobState(val terminal: Boolean) {
  ACCEPTED(false),
  WAITING_INSTALL(false),
  READY(false),
  RESERVED(false),
  RUNNING(false),
  COMPLETED(true),
  FAILED(true),
  CANCELLED(true),
  EXPIRED(true),
}

@Serializable
data class JobMilestone(
  val jobId: JobId,
  val seq: Long,
  val state: JobState,
  val atMs: Long,
  val attempt: Int = 0,
  val detail: String = "",
)

@Serializable
enum class CancelDisposition {
  STOPPED_CLEANLY,
  UNACKNOWLEDGED_NEEDS_REAP,
}

@Serializable
enum class FailureCode {
  NO_PROVIDER,
  PIN_UNAVAILABLE,
  INSTALL_FAILED,
  LOAD_FAILED,
  EXECUTION_FAILED,
  INVALID_OUTPUT,
  OUT_OF_MEMORY,
  WORKER_DIED,
  PEER_DISCONNECTED,
  INTERRUPTED,
}

/** Provenance of one committed result. It carries digests and timings, never prompts or media. */
@Serializable
data class Receipt(
  val jobId: JobId,
  val operationId: String,
  val pluginId: String,
  val bundleDigest: Digest,
  val location: ExecutionLocation,
  val requestedBackend: String,
  val actualBackend: String,
  val placementReason: String,
  val attempt: Int,
  val inputDigests: List<Digest>,
  val outputDigest: Digest,
  val outputRefs: List<ArtifactRef>,
  val privacyScope: PrivacyScope,
  val warmStart: Boolean,
  val queueWaitMs: Long,
  val coldLoadMs: Long,
  val firstDeltaMs: Long?,
  val totalMs: Long,
  val completedAtMs: Long,
  val peerId: String? = null,
)

sealed interface Outcome<out O : Any> {
  data class Success<O : Any>(val value: O, val receipt: Receipt) : Outcome<O>

  data class Failed(val code: FailureCode, val message: String, val transient: Boolean) : Outcome<Nothing>

  data class Cancelled(val disposition: CancelDisposition) : Outcome<Nothing>

  data object Expired : Outcome<Nothing>
}

class JobFailedException(val outcome: Outcome<*>) : IllegalStateException(
  when (outcome) {
    is Outcome.Failed -> "${outcome.code}: ${outcome.message}"
    is Outcome.Cancelled -> "The job was cancelled (${outcome.disposition})"
    Outcome.Expired -> "The job passed its deadline"
    is Outcome.Success -> "The job succeeded"
  },
)

class AdmissionException(val admission: Admission<*, *>) : IllegalStateException(
  when (admission) {
    is Admission.Rejected -> "${admission.code}: ${admission.reason}"
    is Admission.Overloaded -> "The host is overloaded (${admission.scope}, limit ${admission.limit})"
    is Admission.Accepted -> "The job was accepted"
  },
)

fun <O : Any> Outcome<O>.orThrow(): Outcome.Success<O> = this as? Outcome.Success<O> ?: throw JobFailedException(this)

fun <D : Any, O : Any> Admission<D, O>.orThrow(): JobHandle<D, O> =
  (this as? Admission.Accepted<D, O>)?.handle ?: throw AdmissionException(this)

/** A collector fell further behind than the bounded delta window. The final outcome is unaffected. */
class DeltaOverrunException(missed: Long) : IllegalStateException("$missed deltas left the window before they were read")

interface JobHandle<out D : Any, out O : Any> {
  val id: JobId

  /** Durable lifecycle transitions, replayed from the journal after [afterSeq] and then live. */
  fun milestones(afterSeq: Long = 0L): Flow<JobMilestone>

  /**
   * Ephemeral ordered stream, held in a bounded window and never written to disk. A slow collector
   * cannot stall the engine: it fails with [DeltaOverrunException] instead of silently losing items.
   */
  fun deltas(): Flow<D>

  suspend fun await(): Outcome<O>

  suspend fun cancel()
}

interface MeshClient {
  suspend fun <I : Any, D : Any, O : Any> submit(
    operation: Operation<I, D, O>,
    input: I,
    options: RequestOptions,
  ): Admission<D, O>

  suspend fun <Cfg : Any, InPkt : Any, OutPkt : Any> openSession(
    spec: LiveSessionSpec<Cfg, InPkt, OutPkt>,
    config: Cfg,
    options: SessionOptions,
  ): SessionAdmission<InPkt, OutPkt>
}
