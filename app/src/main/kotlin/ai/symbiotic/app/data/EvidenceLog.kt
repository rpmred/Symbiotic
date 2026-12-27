package ai.symbiotic.app.data

import ai.symbiotic.app.BuildConfig
import ai.symbiotic.core.contracts.mesh.Receipt
import ai.symbiotic.core.host.EvidenceSink
import android.content.Context
import android.os.Build
import android.os.PowerManager
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class EvidenceEntry(
  val buildCommit: String,
  val device: String,
  val os: String,
  val thermalStatus: Int,
  val processMemoryBytes: Long?,
  val receipt: Receipt,
)

/** One JSON line per finished job. Receipts hold digests and timings only, so no content is logged. */
class EvidenceLog(context: Context, private val memoryBytes: () -> Long?) : EvidenceSink {
  val file: File = context.filesDir.resolve("evidence/receipts.jsonl").also { it.parentFile?.mkdirs() }
  private val power = context.getSystemService(PowerManager::class.java)

  @Synchronized
  override fun record(receipt: Receipt) {
    if (file.length() > MAX_BYTES) file.renameTo(File(file.path + ".1"))
    val entry = EvidenceEntry(
      BuildConfig.GIT_COMMIT, "${Build.MANUFACTURER} ${Build.MODEL}", Build.FINGERPRINT, power.currentThermalStatus,
      memoryBytes(), receipt,
    )
    file.appendText(Json.encodeToString(EvidenceEntry.serializer(), entry) + "\n")
  }

  private companion object {
    const val MAX_BYTES = 4L shl 20
  }
}
