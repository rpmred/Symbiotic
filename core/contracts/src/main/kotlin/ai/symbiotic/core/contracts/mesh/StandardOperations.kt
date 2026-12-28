package ai.symbiotic.core.contracts.mesh

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

@Serializable
enum class ChatRole { SYSTEM, USER, ASSISTANT }

@Serializable
data class ChatMessage(val role: ChatRole, val text: String)

@Serializable
data class Sampling(
  val temperature: Float = 0.7f,
  val topK: Int = 40,
  val topP: Float = 0.95f,
  val seed: Int = 0,
) {
  companion object {
    val GREEDY = Sampling(temperature = 0f, topK = 1, topP = 1f)
  }
}

@Serializable
data class GenerateTextInput(
  val messages: List<ChatMessage>,
  val maxOutputTokens: Int = 512,
  /** The most context the caller accepts. The host may use less but never more. */
  val contextTokens: Int = 2048,
  val sampling: Sampling = Sampling(),
  /** A JSON Schema. When set, the output must parse and validate against it. */
  val schema: JsonObject? = null,
)

@Serializable
enum class FinishReason { STOP, LENGTH }

@Serializable
data class GenerateTextOutput(
  val text: String,
  val structured: JsonElement? = null,
  val finishReason: FinishReason = FinishReason.STOP,
  val promptTokens: Int? = null,
  val outputTokens: Int? = null,
  val artifact: ArtifactRef? = null,
)

object GenerateText : Operation<GenerateTextInput, String, GenerateTextOutput> {
  override val id = "text.generate/1"
  override val slotClass = SlotClass.HEAVY_COMPUTE
  override val inputSerializer = GenerateTextInput.serializer()
  override val deltaSerializer: KSerializer<String> = kotlinx.serialization.serializer()
  override val outputSerializer = GenerateTextOutput.serializer()

  override fun outputRefs(output: GenerateTextOutput) = listOfNotNull(output.artifact)

  override fun inputProblem(input: GenerateTextInput): String? = when {
    input.messages.none { it.role == ChatRole.USER && it.text.isNotBlank() } -> "The prompt is empty"
    input.maxOutputTokens < 1 -> "maxOutputTokens must be positive"
    input.contextTokens <= input.maxOutputTokens -> "contextTokens must exceed maxOutputTokens"
    else -> null
  }

  override fun outputProblem(input: GenerateTextInput, output: GenerateTextOutput): String? {
    val schema = input.schema ?: return if (output.text.isBlank()) "The model returned no text" else null
    val value = output.structured ?: return "The output is not JSON"
    return JsonSchemas.problem(schema, value)
  }
}

@Serializable
data class EmbedTextInput(val texts: List<String>)

@Serializable
data class EmbedTextOutput(val vectors: List<List<Float>>)

object EmbedText : Operation<EmbedTextInput, Int, EmbedTextOutput> {
  override val id = "text.embed/1"
  override val slotClass = SlotClass.HEAVY_COMPUTE
  override val inputSerializer = EmbedTextInput.serializer()
  override val deltaSerializer: KSerializer<Int> = kotlinx.serialization.serializer()
  override val outputSerializer = EmbedTextOutput.serializer()

  override fun inputProblem(input: EmbedTextInput) =
    if (input.texts.isEmpty() || input.texts.any { it.isBlank() }) "Every text must have content" else null

  override fun outputProblem(input: EmbedTextInput, output: EmbedTextOutput): String? = when {
    output.vectors.size != input.texts.size -> "Expected ${input.texts.size} vectors, got ${output.vectors.size}"
    output.vectors.any { it.isEmpty() || it.any { v -> !v.isFinite() } } -> "A vector is empty or not finite"
    output.vectors.distinctBy { it.size }.size != 1 -> "The vectors differ in length"
    else -> null
  }
}

@Serializable
data class TranscribeInput(val audio: ArtifactRef, val languageHint: String? = null)

@Serializable
data class SpeechSegment(val startMs: Long, val endMs: Long, val text: String)

@Serializable
data class TranscribeOutput(
  val text: String,
  val segments: List<SpeechSegment> = emptyList(),
  val language: String? = null,
  val transcript: ArtifactRef,
)

object Transcribe : Operation<TranscribeInput, String, TranscribeOutput> {
  override val id = "speech.transcribe/1"
  override val slotClass = SlotClass.LIGHT_STREAM
  override val inputSerializer = TranscribeInput.serializer()
  override val deltaSerializer: KSerializer<String> = kotlinx.serialization.serializer()
  override val outputSerializer = TranscribeOutput.serializer()

  override fun inputRefs(input: TranscribeInput) = listOf(input.audio)

  override fun outputRefs(output: TranscribeOutput) = listOf(output.transcript)

  override fun inputProblem(input: TranscribeInput) = when {
    !input.audio.mimeType.startsWith("audio/") -> "Expected audio, got ${input.audio.mimeType}"
    input.audio.byteSize == 0L -> "The audio is empty"
    else -> null
  }
}

@Serializable
data class SynthesizeInput(
  val text: String,
  val voiceId: String? = null,
  val speed: Float = 1f,
  val instructions: String? = null,
)

@Serializable
class PcmChunk(val sampleRateHz: Int, val pcm16: ByteArray)

@Serializable
data class SynthesizeOutput(val audio: ArtifactRef, val durationMs: Long?, val sampleRateHz: Int?)

object Synthesize : Operation<SynthesizeInput, PcmChunk, SynthesizeOutput> {
  override val id = "speech.synthesize/1"
  override val slotClass = SlotClass.LIGHT_STREAM
  override val inputSerializer = SynthesizeInput.serializer()
  override val deltaSerializer = PcmChunk.serializer()
  override val outputSerializer = SynthesizeOutput.serializer()

  override fun outputRefs(output: SynthesizeOutput) = listOf(output.audio)

  override fun inputProblem(input: SynthesizeInput) = if (input.text.isBlank()) "The text is empty" else null

  override fun outputProblem(input: SynthesizeInput, output: SynthesizeOutput) =
    if (output.audio.byteSize == 0L) "The provider returned no audio" else null
}

@Serializable
data class TimedFrame(val timestampMs: Long, val frame: ArtifactRef)

@Serializable
data class DetectScenesInput(
  val frames: List<TimedFrame>,
  val durationMs: Long,
  /** Normalised change between neighbouring frames, from 0 to 1, that starts a new scene. */
  val threshold: Float = 0.3f,
)

@Serializable
data class FrameObservation(val timestampMs: Long, val change: Float)

@Serializable
data class SceneInterval(val startMs: Long, val endMs: Long)

@Serializable
data class DetectScenesOutput(val scenes: List<SceneInterval>, val metadata: ArtifactRef)

object DetectScenes : Operation<DetectScenesInput, FrameObservation, DetectScenesOutput> {
  override val id = "vision.scenes/1"
  override val slotClass = SlotClass.LIGHT_STREAM
  override val inputSerializer = DetectScenesInput.serializer()
  override val deltaSerializer = FrameObservation.serializer()
  override val outputSerializer = DetectScenesOutput.serializer()

  override fun inputRefs(input: DetectScenesInput) = input.frames.map { it.frame }

  override fun outputRefs(output: DetectScenesOutput) = listOf(output.metadata)

  override fun inputProblem(input: DetectScenesInput) = when {
    input.frames.isEmpty() -> "There are no frames"
    input.frames.zipWithNext().any { (a, b) -> a.timestampMs >= b.timestampMs } -> "Frame timestamps must increase"
    input.durationMs <= input.frames.last().timestampMs -> "The duration ends before the last frame"
    else -> null
  }

  override fun outputProblem(input: DetectScenesInput, output: DetectScenesOutput): String? {
    val scenes = output.scenes
    return when {
      scenes.isEmpty() -> "There are no scenes"
      scenes.first().startMs != 0L || scenes.last().endMs != input.durationMs -> "The scenes do not cover the clip"
      scenes.zipWithNext().any { (a, b) -> a.endMs != b.startMs } -> "The scenes have gaps or overlaps"
      else -> null
    }
  }
}

@Serializable
data class AnimatePortraitInput(val portrait: ArtifactRef, val audio: ArtifactRef, val durationMs: Long)

@Serializable
data class AnimatePortraitProgress(val fraction: Float, val previewFrame: ArtifactRef? = null)

@Serializable
data class AnimatePortraitOutput(val video: ArtifactRef, val durationMs: Long, val audioOffsetMs: Long)

object AnimatePortrait : Operation<AnimatePortraitInput, AnimatePortraitProgress, AnimatePortraitOutput> {
  override val id = "video.animate-portrait/1"
  override val slotClass = SlotClass.HEAVY_COMPUTE
  override val inputSerializer = AnimatePortraitInput.serializer()
  override val deltaSerializer = AnimatePortraitProgress.serializer()
  override val outputSerializer = AnimatePortraitOutput.serializer()

  override fun inputRefs(input: AnimatePortraitInput) = listOf(input.portrait, input.audio)

  override fun outputRefs(output: AnimatePortraitOutput) = listOf(output.video)
}

@Serializable
data class GenerateImageInput(
  /** One of the reviewed templates, such as `txt2img-sd15`. */
  val templateId: String,
  val prompt: String,
  val seed: Long,
  val parameters: Map<String, String> = emptyMap(),
)

@Serializable
data class GenerateImageOutput(val image: ArtifactRef, val templateDigest: Digest)

object GenerateImage : Operation<GenerateImageInput, Float, GenerateImageOutput> {
  override val id = "image.generate/1"
  override val slotClass = SlotClass.HEAVY_COMPUTE
  override val inputSerializer = GenerateImageInput.serializer()
  override val deltaSerializer: KSerializer<Float> = kotlinx.serialization.serializer()
  override val outputSerializer = GenerateImageOutput.serializer()

  override fun outputRefs(output: GenerateImageOutput) = listOf(output.image)

  override fun inputProblem(input: GenerateImageInput) = if (input.prompt.isBlank()) "The prompt is empty" else null
}

@Serializable
data class GenerateVideoInput(
  /** One of the reviewed templates, such as `text-to-video`. */
  val templateId: String,
  val prompt: String,
  val seed: Long,
  val parameters: Map<String, String> = emptyMap(),
)

@Serializable
data class GenerateVideoOutput(val video: ArtifactRef, val templateDigest: Digest)

object GenerateVideo : Operation<GenerateVideoInput, Float, GenerateVideoOutput> {
  override val id = "video.generate/1"
  override val slotClass = SlotClass.HEAVY_COMPUTE
  override val inputSerializer = GenerateVideoInput.serializer()
  override val deltaSerializer: KSerializer<Float> = kotlinx.serialization.serializer()
  override val outputSerializer = GenerateVideoOutput.serializer()

  override fun outputRefs(output: GenerateVideoOutput) = listOf(output.video)

  override fun inputProblem(input: GenerateVideoInput) = if (input.prompt.isBlank()) "The prompt is empty" else null
}

object StandardOperations {
  val all: List<Operation<*, *, *>> =
    listOf(GenerateText, EmbedText, Transcribe, Synthesize, DetectScenes, AnimatePortrait, GenerateImage, GenerateVideo)

  fun byId(id: String): Operation<*, *, *>? = all.firstOrNull { it.id == id }
}
