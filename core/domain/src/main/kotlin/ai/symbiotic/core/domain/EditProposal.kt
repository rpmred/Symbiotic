package ai.symbiotic.core.domain

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Which inference run produced a proposal. [jobId] makes applying it idempotent. */
@Serializable
data class ProposalProvenance(
  val jobId: String,
  val pluginId: String,
  val bundleDigest: String,
  val actualBackend: String,
)

@Serializable
enum class ProposalStatus {
  /** Based on the beat as it stands. Waiting for review. */
  PENDING,

  /** The beat changed after inference started. Kept for review and never applied on its own. */
  CONFLICTED,
  ACCEPTED,
  REJECTED,
}

/** Model output for one beat. It changes nothing until [ProjectStore.acceptProposal]. */
@Serializable
data class EditProposal(
  val id: String,
  val projectId: String,
  val beatId: String,
  val baseRevision: Long,
  val baseBeatDigest: String,
  val summary: String,
  val commands: List<ProjectCommand>,
  val provenance: ProposalProvenance,
  val status: ProposalStatus = ProposalStatus.PENDING,
)

/** Identity of a beat's content, so an edit to another beat does not count as a conflict. */
fun Beat.digest(): String =
  MessageDigest.getInstance("SHA-256")
    .digest(Json.encodeToString(Beat.serializer(), this).encodeToByteArray())
    .joinToString("") { b -> (b.toInt() and 0xff).toString(16).padStart(2, '0') }

/** Everything [ProjectStore] needs to continue after a restart, including undo history. */
@Serializable
data class ProjectSnapshot(
  val project: Project,
  val undo: List<Project> = emptyList(),
  val redo: List<Project> = emptyList(),
  val log: List<CommandLogEntry> = emptyList(),
  val pending: List<PendingChangeBatch> = emptyList(),
  val proposals: List<EditProposal> = emptyList(),
)

fun interface ProjectPersistence {
  /** Must not return before [snapshot] is durable. A failure cancels the change. */
  fun save(snapshot: ProjectSnapshot)
}

class FileProjectPersistence(private val file: File) : ProjectPersistence {
  override fun save(snapshot: ProjectSnapshot) {
    file.parentFile?.mkdirs()
    val temp = File(file.parentFile, "${file.name}.tmp")
    temp.outputStream().use {
      it.write(Json.encodeToString(ProjectSnapshot.serializer(), snapshot).encodeToByteArray())
      it.fd.sync()
    }
    Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
  }

  fun load(): ProjectSnapshot? =
    file.takeIf { it.exists() }?.let { Json.decodeFromString(ProjectSnapshot.serializer(), it.readText()) }
}
