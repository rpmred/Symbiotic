package ai.symbiotic.core.workflow

import ai.symbiotic.core.contracts.mesh.ArtifactRef
import ai.symbiotic.core.contracts.mesh.ArtifactStore
import ai.symbiotic.core.contracts.mesh.ChatMessage
import ai.symbiotic.core.contracts.mesh.ChatRole
import ai.symbiotic.core.contracts.mesh.DetectScenes
import ai.symbiotic.core.contracts.mesh.DetectScenesInput
import ai.symbiotic.core.contracts.mesh.GenerateText
import ai.symbiotic.core.contracts.mesh.GenerateTextInput
import ai.symbiotic.core.contracts.mesh.MeshClient
import ai.symbiotic.core.contracts.mesh.PrivacyScope
import ai.symbiotic.core.contracts.mesh.Sampling
import ai.symbiotic.core.contracts.mesh.SceneInterval
import ai.symbiotic.core.contracts.mesh.TimedFrame
import ai.symbiotic.core.contracts.mesh.Transcribe
import ai.symbiotic.core.contracts.mesh.TranscribeInput
import ai.symbiotic.core.contracts.mesh.TranscribeOutput
import ai.symbiotic.core.domain.EditProposal
import ai.symbiotic.core.domain.ProjectStore
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class ClipFrames(val frames: List<TimedFrame>, val durationMs: Long)

/** Media3 or platform decoding, kept behind an interface so workflows run in plain JVM tests. */
interface ClipExtractor {
  /** Returns 16 kHz mono WAV, or null when the clip has no audio track. */
  suspend fun audio(clip: ArtifactRef, artifacts: ArtifactStore, owner: String): ArtifactRef?

  suspend fun frames(clip: ArtifactRef, artifacts: ArtifactStore, owner: String): ClipFrames
}

@Serializable
private data class RewriteInput(val voiceNote: ArtifactRef, val base: BeatBase)

@Serializable
private data class ClipInput(val clip: ArtifactRef, val base: BeatBase)

@Serializable
private data class ExtractedAudio(val audio: ArtifactRef?)

/** Turns media into edit proposals. Nothing here changes the project: a person accepts each proposal. */
class BeatWorkflows(
  client: MeshClient,
  artifacts: ArtifactStore,
  ledger: WorkflowLedger,
  private val extractor: ClipExtractor,
  private val project: () -> ProjectStore,
) {
  private val runner = WorkflowRunner(client, artifacts, ledger)

  /** A spoken instruction becomes a proposed rewrite of one beat. */
  suspend fun rewriteFromVoice(
    workflowId: String,
    voiceNote: ArtifactRef,
    beatId: String,
    onToken: suspend (String) -> Unit = {},
  ): EditProposal = rewrite(workflowId, RewriteInput(voiceNote, BeatBase.capture(project().project.value, beatId)), onToken)

  /** A clip's speech and scene changes become a proposed script for one beat. */
  suspend fun proposeFromClip(
    workflowId: String,
    clip: ArtifactRef,
    beatId: String,
    onToken: suspend (String) -> Unit = {},
  ): EditProposal = fromClip(workflowId, ClipInput(clip, BeatBase.capture(project().project.value, beatId)), onToken)

  /** Continues every workflow the last process left unfinished. One failure does not stop the others. */
  suspend fun resumeAll(): List<Result<EditProposal>> = runner.unfinished().map { record ->
    runCatching {
      when (record.kind) {
        REWRITE -> rewrite(record.id, Json.decodeFromString(RewriteInput.serializer(), record.inputJson)) {}
        FROM_CLIP -> fromClip(record.id, Json.decodeFromString(ClipInput.serializer(), record.inputJson)) {}
        else -> error("Unknown workflow kind ${record.kind}")
      }
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
  }

  fun unfinishedIds(): List<String> = runner.unfinished().map { it.id }

  suspend fun abandon(workflowId: String) = runner.finish(workflowId)

  private suspend fun rewrite(id: String, start: RewriteInput, onToken: suspend (String) -> Unit): EditProposal =
    runner.run(id, REWRITE, RewriteInput.serializer(), start, { listOf(it.voiceNote) }) { input ->
      val heard = stage("transcribe", Transcribe, TranscribeInput(input.voiceNote), remainingStages = 1).value
      check(heard.text.isNotBlank()) { "The voice note has no speech in it" }
      val prompt = "Current script:\n${input.base.script}\n\nInstruction:\n${heard.text}"
      propose("rewrite", input.base, REWRITE_PROMPT, prompt, heard.transcript.privacyScope, onToken)
    }

  private suspend fun fromClip(id: String, start: ClipInput, onToken: suspend (String) -> Unit): EditProposal =
    runner.run(id, FROM_CLIP, ClipInput.serializer(), start, { listOf(it.clip) }) { input ->
      val (heard, scenes) = coroutineScope {
        val speech = async { transcribeClip(input.clip) }
        val cuts = async { detectScenes(input.clip) }
        speech.await() to cuts.await()
      }
      check(heard != null || scenes.isNotEmpty()) { "The clip has neither speech nor pictures" }
      val prompt = buildString {
        append("Current script:\n").append(input.base.script)
        append("\n\nSpeech in the clip:\n").append(heard?.text?.ifBlank { null } ?: "(none)")
        append("\n\nScenes:\n")
        scenes.take(MAX_SCENES).forEach { append("${it.startMs / 1000.0}s to ${it.endMs / 1000.0}s\n") }
      }
      propose("propose", input.base, CLIP_PROMPT, prompt, input.clip.privacyScope, onToken)
    }

  private suspend fun WorkflowScope.transcribeClip(clip: ArtifactRef): TranscribeOutput? {
    val extracted = checkpoint("audio", ExtractedAudio.serializer(), { listOfNotNull(it.audio) }) {
      ExtractedAudio(extractor.audio(clip, artifacts, owner))
    }
    val audio = extracted.audio ?: return null
    return stage("transcribe", Transcribe, TranscribeInput(audio), remainingStages = 1).value
  }

  private suspend fun WorkflowScope.detectScenes(clip: ArtifactRef): List<SceneInterval> {
    val frames = checkpoint("frames", ClipFrames.serializer(), { c -> c.frames.map { it.frame } }) {
      extractor.frames(clip, artifacts, owner)
    }
    if (frames.frames.isEmpty()) return emptyList()
    val input = DetectScenesInput(frames.frames, frames.durationMs)
    return stage("scenes", DetectScenes, input, remainingStages = 1).value.scenes
  }

  private suspend fun WorkflowScope.propose(
    stageName: String,
    base: BeatBase,
    system: String,
    prompt: String,
    scope: PrivacyScope,
    onToken: suspend (String) -> Unit,
  ): EditProposal {
    val input = GenerateTextInput(
      messages = listOf(ChatMessage(ChatRole.SYSTEM, system), ChatMessage(ChatRole.USER, prompt)),
      maxOutputTokens = 400,
      sampling = Sampling(temperature = 0.4f),
      schema = ProposalBridge.schema,
    )
    // The prompt quotes the media, so it is as private as the media.
    val done = stage(stageName, GenerateText, input, inlineScope = scope, onDelta = onToken)
    val proposal = ProposalBridge.propose(base, done.value.structured!!, done.receipt)
    if (proposal.commands.isEmpty()) {
      // The stored answer would only say the same again.
      abandon(workflowId)
      error("The model suggested no change. Try a more exact instruction.")
    }
    return project().submitProposal(proposal).getOrThrow()
  }

  private companion object {
    const val REWRITE = "rewrite-from-voice"
    const val FROM_CLIP = "propose-from-clip"
    const val MAX_SCENES = 20
    const val FORMAT = "Reply with one JSON object with the keys \"summary\" (what you changed), " +
      "\"script\" (the full new script) and, if useful, \"headline\" (a few words to show on screen)."
    const val REWRITE_PROMPT = "You edit the script of one part of a short vertical video. Follow the instruction. $FORMAT"
    const val CLIP_PROMPT = "You write the script of one part of a short vertical video, based on a clip. $FORMAT"
  }
}
