package ai.symbiotic.core.domain

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Closed set of serializable edit commands shared by UI screens, LLM batches
 * (Open Notebook / AIRI / Xybrid / Sophon), and finished generation jobs
 * (Voicebox / ComfyUI / LocAvatar).
 */
@Serializable
sealed interface ProjectCommand {
  @Serializable
  @SerialName("set_script")
  data class SetScript(val beatId: String, val script: String) : ProjectCommand

  @Serializable
  @SerialName("set_beat_voice")
  data class SetBeatVoice(val beatId: String, val voice: MediaRef?) : ProjectCommand

  @Serializable
  @SerialName("set_beat_anchor")
  data class SetBeatAnchor(val beatId: String, val anchor: MediaRef?) : ProjectCommand

  @Serializable
  @SerialName("add_cutaway")
  data class AddCutaway(val beatId: String, val cutaway: Cutaway) : ProjectCommand

  @Serializable
  @SerialName("trim_cutaway")
  data class TrimCutaway(
    val beatId: String,
    val cutawayId: String,
    val offsetInBeatUs: Long,
    val durationUs: Long,
    val sourceStartUs: Long,
  ) : ProjectCommand

  @Serializable
  @SerialName("remove_cutaway")
  data class RemoveCutaway(val beatId: String, val cutawayId: String) : ProjectCommand

  @Serializable
  @SerialName("add_pip")
  data class AddPipClip(val beatId: String, val pip: PipClip) : ProjectCommand

  @Serializable
  @SerialName("remove_pip")
  data class RemovePipClip(val beatId: String, val pipId: String) : ProjectCommand

  @Serializable
  @SerialName("add_overlay")
  data class AddOverlay(val beatId: String, val overlay: OverlaySpec) : ProjectCommand

  @Serializable
  @SerialName("move_overlay")
  data class MoveOverlay(
    val beatId: String,
    val overlayId: String,
    val offsetInBeatUs: Long,
    val durationUs: Long,
    val centerX: Float,
    val centerY: Float,
  ) : ProjectCommand

  @Serializable
  @SerialName("remove_overlay")
  data class RemoveOverlay(val beatId: String, val overlayId: String) : ProjectCommand

  @Serializable
  @SerialName("set_captions")
  data class SetCaptionStyle(val beatId: String, val style: CaptionStyle?) : ProjectCommand

  @Serializable
  @SerialName("set_music_bed")
  data class SetMusicBed(val musicBed: MusicBed?) : ProjectCommand
}

/** The one beat a command changes, or null for a project-wide command. */
val ProjectCommand.targetBeatId: String?
  get() = when (this) {
    is ProjectCommand.SetScript -> beatId
    is ProjectCommand.SetBeatVoice -> beatId
    is ProjectCommand.SetBeatAnchor -> beatId
    is ProjectCommand.AddCutaway -> beatId
    is ProjectCommand.TrimCutaway -> beatId
    is ProjectCommand.RemoveCutaway -> beatId
    is ProjectCommand.AddPipClip -> beatId
    is ProjectCommand.RemovePipClip -> beatId
    is ProjectCommand.AddOverlay -> beatId
    is ProjectCommand.MoveOverlay -> beatId
    is ProjectCommand.RemoveOverlay -> beatId
    is ProjectCommand.SetCaptionStyle -> beatId
    is ProjectCommand.SetMusicBed -> null
  }

@Serializable
enum class LogKind { EDIT, UNDO, REDO }

@Serializable
data class CommandLogEntry(
  val resultingRevision: Long,
  val origin: String,
  val commands: List<ProjectCommand>,
  /** Undo and redo are history too, so replaying the log also reproduces abandoned branches. */
  val kind: LogKind = LogKind.EDIT,
  /** The inference job whose result this edit applied. */
  val jobId: String? = null,
)

@Serializable
enum class PendingChangeStatus {
  PENDING,
  KEPT,
  REJECTED,
}

/**
 * Scarlet-style reviewable AI change batch: preview Before vs After, then Keep, Revise, or Reject.
 * Linked commands within a batch are decided atomically.
 */
@Serializable
data class PendingChangeBatch(
  val id: String,
  val origin: String,
  val summary: String,
  val baseRevision: Long,
  val commands: List<ProjectCommand>,
  val beforeProject: Project,
  val afterProject: Project,
  val status: PendingChangeStatus = PendingChangeStatus.PENDING,
)

sealed interface DispatchResult {
  data class Applied(val project: Project) : DispatchResult

  data class Rejected(val reason: String) : DispatchResult

  /** The beat changed since [proposal] was based on it. Nothing was applied. */
  data class Conflict(val proposal: EditProposal) : DispatchResult

  /** The same job's result was applied before. Nothing was applied again. */
  data class AlreadyApplied(val project: Project) : DispatchResult
}
