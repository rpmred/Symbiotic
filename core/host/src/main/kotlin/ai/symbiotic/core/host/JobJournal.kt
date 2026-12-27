package ai.symbiotic.core.host

import ai.symbiotic.core.contracts.mesh.CancelDisposition
import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.FailureCode
import ai.symbiotic.core.contracts.mesh.JobId
import ai.symbiotic.core.contracts.mesh.JobMilestone
import ai.symbiotic.core.contracts.mesh.JobState
import ai.symbiotic.core.contracts.mesh.Receipt
import ai.symbiotic.core.contracts.mesh.RequestOptions
import kotlinx.serialization.Serializable

@Serializable
data class StoredOutcome(
  val outputJson: String? = null,
  val receipt: Receipt? = null,
  val failure: FailureCode? = null,
  val message: String? = null,
  val transient: Boolean = false,
  val disposition: CancelDisposition? = null,
)

data class JobRecord(
  val id: JobId,
  val payloadDigest: Digest,
  val operationId: String,
  /** Cleared once the job ends, so finished prompts do not stay on disk. */
  val inputJson: String?,
  val options: RequestOptions,
  val state: JobState,
  val attempt: Int,
  val outcome: StoredOutcome?,
)

/** Durable job state. It records transitions and committed results, never incremental deltas. */
interface JobJournal {
  suspend fun find(callerId: String, idempotencyKey: String): JobRecord?

  suspend fun get(id: JobId): JobRecord?

  /** Creates the job, or reopens one that ended without a committed result. */
  suspend fun accept(record: JobRecord, atMs: Long): JobMilestone

  suspend fun transition(
    id: JobId,
    state: JobState,
    atMs: Long,
    attempt: Int,
    detail: String = "",
    outcome: StoredOutcome? = null,
  ): JobMilestone

  suspend fun milestones(id: JobId, afterSeq: Long): List<JobMilestone>

  suspend fun unfinished(): List<JobRecord>

  /** Deletes finished jobs older than [beforeMs] and returns their ids. */
  suspend fun prune(beforeMs: Long): List<JobId>
}
