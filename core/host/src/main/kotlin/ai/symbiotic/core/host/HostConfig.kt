package ai.symbiotic.core.host

import ai.symbiotic.core.contracts.mesh.CancelDisposition
import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.FailureCode
import ai.symbiotic.core.contracts.mesh.JobId
import ai.symbiotic.core.contracts.mesh.JobState
import ai.symbiotic.core.contracts.mesh.ModelPin
import ai.symbiotic.core.contracts.mesh.Receipt
import ai.symbiotic.core.contracts.mesh.SessionReceipt
import ai.symbiotic.core.spi.BundleManifest
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

fun interface MeshClock {
  fun nowMs(): Long

  companion object {
    val SYSTEM = MeshClock { System.currentTimeMillis() }
  }
}

data class HostConfig(
  val maxPendingPerCaller: Int = 16,
  val maxPending: Int = 64,
  val maxPendingBytesPerCaller: Long = 256L shl 20,
  val maxPendingBytes: Long = 1L shl 30,
  val maxInlineInputBytes: Int = 1 shl 20,
  val maxSessions: Int = 4,
  val maxAttempts: Int = 3,
  val retryDelayMs: Long = 250,
  /** How long native code may take to stop before its worker is reaped. */
  val cancelGraceMs: Long = 3_000,
  val deltaWindow: Int = 4_096,
  /** Normal conditions must last this long before two models may share memory again. */
  val pressureRecoveryMs: Long = 30_000,
  val receiptRetentionMs: Long = 7L * 24 * 3_600_000,
)

enum class Pressure { NORMAL, ELEVATED, CRITICAL }

/** Installs a reviewed bundle on demand. Concurrent requests for one bundle share one installation. */
interface BundleProvisioner {
  suspend fun installableFor(operationId: String, pin: ModelPin?): BundleManifest?

  suspend fun ensureInstalled(digest: Digest)

  /** Deletes the files of a bundle that nothing uses any more. */
  suspend fun remove(digest: Digest)
}

/** How a job or session ended. Holds no prompts, credentials, media or free-text errors. */
@Serializable
sealed interface Evidence {
  @Serializable
  @SerialName("job")
  data class JobEnded(
    val jobId: JobId,
    val operationId: String,
    val state: JobState,
    val attempt: Int,
    val totalMs: Long,
    val failure: FailureCode? = null,
    val disposition: CancelDisposition? = null,
    /** From the request to cancel until the engine had stopped. */
    val cancelLatencyMs: Long? = null,
    /** Present when the job completed. */
    val receipt: Receipt? = null,
  ) : Evidence

  @Serializable
  @SerialName("session")
  data class SessionEnded(val receipt: SessionReceipt) : Evidence
}

/** Receives one entry per finished job or session. */
fun interface EvidenceSink {
  fun record(evidence: Evidence)
}
