package ai.symbiotic.core.workflow

import ai.symbiotic.core.contracts.mesh.Receipt
import ai.symbiotic.core.domain.Beat
import ai.symbiotic.core.domain.EditProposal
import ai.symbiotic.core.domain.OverlayRole
import ai.symbiotic.core.domain.OverlaySpec
import ai.symbiotic.core.domain.Project
import ai.symbiotic.core.domain.ProjectCommand
import ai.symbiotic.core.domain.ProposalProvenance
import ai.symbiotic.core.domain.digest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** The beat as it was when inference started. The model sees this version and is judged against it. */
@Serializable
data class BeatBase(
  val projectId: String,
  val beatId: String,
  val revision: Long,
  val beatDigest: String,
  val script: String,
  val durationMs: Long,
) {
  companion object {
    fun capture(project: Project, beatId: String): BeatBase {
      val beat: Beat = requireNotNull(project.beats.firstOrNull { it.id == beatId }) { "Beat '$beatId' not found" }
      return BeatBase(project.id, beatId, project.revision, beat.digest(), beat.script, beat.durationUs / 1_000)
    }
  }
}

/** The only place where model output turns into project commands. The host never sees either type. */
object ProposalBridge {
  @Serializable
  private data class BeatEdit(val summary: String, val script: String, val headline: String? = null)

  /** What the model must return. Small on purpose, because small models follow small schemas. */
  val schema: JsonObject = Json.parseToJsonElement(
    """{
      "type": "object",
      "properties": {
        "summary": {"type": "string", "minLength": 1, "maxLength": 160},
        "script": {"type": "string", "minLength": 1, "maxLength": 1200},
        "headline": {"type": "string", "minLength": 1, "maxLength": 60}
      },
      "required": ["summary", "script"],
      "additionalProperties": false
    }""",
  ).jsonObject

  /** The proposal has no commands when the model returned the beat as it was. */
  fun propose(base: BeatBase, output: JsonElement, receipt: Receipt): EditProposal {
    val edit = Json.decodeFromJsonElement(BeatEdit.serializer(), output)
    val jobId = receipt.jobId.value
    val commands = buildList {
      val script = edit.script.trim()
      if (script != base.script.trim()) add(ProjectCommand.SetScript(base.beatId, script))
      val headline = edit.headline
      if (headline != null && base.durationMs > 0) {
        val overlay = OverlaySpec(
          id = "headline-$jobId",
          role = OverlayRole.HEADLINE,
          text = headline.trim(),
          offsetInBeatUs = 0,
          durationUs = minOf(base.durationMs, HEADLINE_MS) * 1_000,
          centerY = 0.7f,
        )
        add(ProjectCommand.AddOverlay(base.beatId, overlay))
      }
    }
    return EditProposal(
      id = "proposal-$jobId",
      projectId = base.projectId,
      beatId = base.beatId,
      baseRevision = base.revision,
      baseBeatDigest = base.beatDigest,
      summary = edit.summary.trim(),
      commands = commands,
      provenance = ProposalProvenance(jobId, receipt.pluginId, receipt.bundleDigest.sha256Hex, receipt.actualBackend),
    )
  }

  private const val HEADLINE_MS = 3_000L
}
