package ai.symbiotic.core.host

import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.ModelPin
import ai.symbiotic.core.contracts.mesh.Receipt
import ai.symbiotic.core.spi.BundleManifest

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

/** Receives one entry per finished job or session, with no prompts, credentials or media. */
fun interface EvidenceSink {
  fun record(receipt: Receipt)
}
