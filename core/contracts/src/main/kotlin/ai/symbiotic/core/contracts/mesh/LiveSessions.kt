package ai.symbiotic.core.contracts.mesh

/** Spoken turns: streaming recognition, generation and synthesis under one epoch. */
data class ConversationConfig(
  val systemPrompt: String = "Answer in one or two short spoken sentences.",
  val voiceId: String? = null,
  val languageHint: String? = null,
  val maxOutputTokens: Int = 160,
)

sealed interface ConversationInput {
  /** One utterance of 16 kHz mono PCM16, sent in pieces and closed by [EndOfSpeech]. */
  class Audio(val pcm16: ByteArray) : ConversationInput

  data object EndOfSpeech : ConversationInput

  data class Text(val text: String) : ConversationInput
}

sealed interface ConversationOutput {
  data class Heard(val text: String) : ConversationOutput

  data class Token(val text: String) : ConversationOutput

  class Speech(val sampleRateHz: Int, val pcm16: ByteArray) : ConversationOutput

  data class TurnDone(val reply: String) : ConversationOutput

  data class TurnFailed(val message: String) : ConversationOutput
}

object VoiceConversation : LiveSessionSpec<ConversationConfig, ConversationInput, ConversationOutput> {
  override val id = "live.conversation/1"

  /** The pipeline holds no slot of its own. Each stage takes one from the same arbiter. */
  override val slotClass = SlotClass.METADATA_ONLY
  override val input = PortSpec(capacity = 256, dropPolicy = DropPolicy.NEVER)
  override val output = PortSpec(capacity = 512, dropPolicy = DropPolicy.NEVER)
}

data class FrameTransformConfig(val identity: ArtifactRef?, val width: Int, val height: Int)

class VideoFrame(val width: Int, val height: Int, val rgba: ByteArray)

object TransformFrames : LiveSessionSpec<FrameTransformConfig, VideoFrame, VideoFrame> {
  override val id = "live.transform-frames/1"
  override val slotClass = SlotClass.HEAVY_COMPUTE
  override val input = PortSpec(capacity = 2, dropPolicy = DropPolicy.DROP_OLDEST, jitterWindowUs = 200_000)
  override val output = PortSpec(capacity = 2, dropPolicy = DropPolicy.DROP_OLDEST)

  override fun configRefs(config: FrameTransformConfig) = listOfNotNull(config.identity)
}

data class AvatarConfig(val portrait: ArtifactRef)

class AvatarAudio(val sampleRateHz: Int, val pcm16: ByteArray)

object RenderAvatar : LiveSessionSpec<AvatarConfig, AvatarAudio, VideoFrame> {
  override val id = "live.avatar/1"
  override val slotClass = SlotClass.HEAVY_COMPUTE
  override val input = PortSpec(capacity = 64, dropPolicy = DropPolicy.NEVER)
  override val output = PortSpec(capacity = 3, dropPolicy = DropPolicy.DROP_OLDEST)

  override fun configRefs(config: AvatarConfig) = listOf(config.portrait)
}
