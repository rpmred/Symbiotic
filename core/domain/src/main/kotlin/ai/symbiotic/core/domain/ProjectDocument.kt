package ai.symbiotic.core.domain

import kotlinx.serialization.Serializable

@Serializable
enum class BeatKind {
  HOOK,
  CONTEXT_NEWS,
  INSIGHT_PIVOT,
  TAKEAWAY_CTA,
}

@Serializable
enum class MediaKind {
  VIDEO,
  IMAGE,
  AUDIO,
}

@Serializable
data class MediaRef(
  val uri: String,
  val kind: MediaKind,
  val durationUs: Long,
  val widthPx: Int? = null,
  val heightPx: Int? = null,
  val sourceService: String? = null,
) {
  init {
    require(uri.isNotBlank()) { "MediaRef uri must not be blank" }
    require(durationUs > 0L) { "MediaRef durationUs must be > 0 (was $durationUs)" }
  }
}

@Serializable
data class Cutaway(
  val id: String,
  val media: MediaRef,
  val offsetInBeatUs: Long,
  val durationUs: Long,
  val sourceStartUs: Long = 0L,
) {
  val endInBeatUs: Long get() = offsetInBeatUs + durationUs
}

@Serializable
data class PipClip(
  val id: String,
  val media: MediaRef,
  val offsetInBeatUs: Long,
  val durationUs: Long,
  val sourceStartUs: Long = 0L,
  /** Normalized Media3 overlay center X in [-1f, 1f] (0f = center, 0.55f = right). */
  val centerX: Float = 0.55f,
  /** Normalized Media3 overlay center Y in [-1f, 1f] (0f = center, 0.55f = top). */
  val centerY: Float = 0.55f,
  val scaleX: Float = 0.35f,
  val scaleY: Float = 0.35f,
  val alpha: Float = 1.0f,
) {
  val endInBeatUs: Long get() = offsetInBeatUs + durationUs
}

@Serializable
enum class OverlayRole {
  LOWER_THIRD,
  HEADLINE,
  STICKER,
}

@Serializable
data class OverlaySpec(
  val id: String,
  val role: OverlayRole,
  val text: String,
  val offsetInBeatUs: Long,
  val durationUs: Long,
  val centerX: Float = 0f,
  val centerY: Float = -0.7f,
) {
  val endInBeatUs: Long get() = offsetInBeatUs + durationUs
}

@Serializable
data class CaptionStyle(
  val enabled: Boolean = true,
  val fontSizeSp: Float = 22f,
  val highlightActiveWord: Boolean = true,
)

@Serializable
data class MusicBed(
  val id: String,
  val media: MediaRef,
  val sourceStartUs: Long = 0L,
  /** Linear gain multiplier in [0f, 1f] for AudioMixer volume control. */
  val volume: Float = 0.25f,
)

@Serializable
data class Beat(
  val id: String,
  val kind: BeatKind,
  val script: String = "",
  /** Sets the beat's authoritative duration when present; falls back to anchor duration otherwise. */
  val voice: MediaRef? = null,
  /** Lip-synced anchor clip (backdrop baked in at generation time). */
  val anchor: MediaRef? = null,
  /** Non-overlapping full-frame B-roll replacing anchor video within this beat. */
  val cutaways: List<Cutaway> = emptyList(),
  /** Optional non-overlapping Picture-in-Picture overlays rendered on a second visual sequence. */
  val pipClips: List<PipClip> = emptyList(),
  val overlays: List<OverlaySpec> = emptyList(),
  val captions: CaptionStyle? = null,
) {
  val durationUs: Long
    get() = voice?.durationUs ?: anchor?.durationUs ?: 0L
}

@Serializable
data class Project(
  val id: String,
  val revision: Long = 0L,
  val outputWidthPx: Int = 1080,
  val outputHeightPx: Int = 1920,
  val beats: List<Beat> = emptyList(),
  val musicBed: MusicBed? = null,
) {
  val totalDurationUs: Long
    get() = beats.sumOf { it.durationUs }
}
