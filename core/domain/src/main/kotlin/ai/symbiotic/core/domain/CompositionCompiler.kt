package ai.symbiotic.core.domain

import kotlinx.serialization.Serializable

/**
 * Pure JVM intermediate representation compiled from a [Project].
 * `:engine:media3` translates this 1:1 into a single Media3 `Composition` used by BOTH
 * `CompositionPlayer` (preview) and `Transformer` (export) — zero preview/export divergence.
 */
@Serializable
data class CompositionSpec(
  val projectId: String,
  val revision: Long,
  val outputWidthPx: Int,
  val outputHeightPx: Int,
  val totalDurationUs: Long,
  val primaryVideo: List<VideoSegmentSpec>,
  /** Present only when one or more beats contain [PipClip]s; rendered via MultipleInputVideoGraph. */
  val pipVideo: List<PipSegmentSpec>,
  val voiceAudio: List<AudioSegmentSpec>,
  /** Present only when [Project.musicBed] is configured; mixed natively via Media3 DefaultAudioMixer. */
  val musicBedAudio: List<AudioSegmentSpec>,
) {
  val requiresMultiInputVideoGraph: Boolean
    get() = pipVideo.any { it is PipSegmentSpec.Clip }
}

@Serializable
sealed interface VideoSegmentSpec {
  val durationUs: Long

  @Serializable
  data class Clip(
    val beatId: String,
    val media: MediaRef,
    val clipStartUs: Long,
    override val durationUs: Long,
    val isCutaway: Boolean,
    val overlays: List<OverlaySpec> = emptyList(),
  ) : VideoSegmentSpec

  @Serializable
  data class Gap(
    override val durationUs: Long,
  ) : VideoSegmentSpec
}

@Serializable
sealed interface PipSegmentSpec {
  val timelineStartUs: Long
  val durationUs: Long

  @Serializable
  data class Clip(
    val beatId: String,
    val pipId: String,
    val media: MediaRef,
    val clipStartUs: Long,
    override val timelineStartUs: Long,
    override val durationUs: Long,
    val centerX: Float,
    val centerY: Float,
    val scaleX: Float,
    val scaleY: Float,
    val alpha: Float,
  ) : PipSegmentSpec

  @Serializable
  data class Gap(
    override val timelineStartUs: Long,
    override val durationUs: Long,
  ) : PipSegmentSpec
}

@Serializable
sealed interface AudioSegmentSpec {
  val durationUs: Long

  @Serializable
  data class Clip(
    val media: MediaRef,
    val clipStartUs: Long,
    override val durationUs: Long,
    val volume: Float = 1.0f,
  ) : AudioSegmentSpec

  @Serializable
  data class Gap(
    override val durationUs: Long,
  ) : AudioSegmentSpec
}

object CompositionCompiler {
  /**
   * Pure deterministic compiler from [Project] -> [CompositionSpec].
   * - Cuts each beat's anchor around non-overlapping cutaways so primary picture is a single sequence.
   * - Emits an aligned gap-padded PiP visual sequence only if any beat includes [PipClip]s.
   * - Emits sequential beat voice audio (with explicit gaps where voice is unset).
   * - Emits optional background [MusicBed] audio sequence trimmed/looped to match [Project.totalDurationUs].
   */
  fun compile(project: Project): CompositionSpec {
    val primaryVideo = mutableListOf<VideoSegmentSpec>()
    val pipSegments = mutableListOf<PipSegmentSpec>()
    val voiceAudio = mutableListOf<AudioSegmentSpec>()
    val hasAnyPip = project.beats.any { it.pipClips.isNotEmpty() }

    var timelineCursorUs = 0L

    for (beat in project.beats) {
      val beatDur = beat.durationUs
      if (beatDur <= 0L) continue

      // 1. Primary video sequence: slice anchor around sorted non-overlapping cutaways.
      val sortedCutaways = beat.cutaways.sortedBy { it.offsetInBeatUs }
      var beatCursorUs = 0L
      for (cut in sortedCutaways) {
        if (cut.offsetInBeatUs > beatCursorUs) {
          val sliceDur = cut.offsetInBeatUs - beatCursorUs
          primaryVideo += anchorOrGap(beat, beatCursorUs, sliceDur)
        }
        val activeOverlays = overlaysOverlapping(beat.overlays, cut.offsetInBeatUs, cut.endInBeatUs)
        primaryVideo += VideoSegmentSpec.Clip(
          beatId = beat.id,
          media = cut.media,
          clipStartUs = cut.sourceStartUs,
          durationUs = cut.durationUs,
          isCutaway = true,
          overlays = activeOverlays,
        )
        beatCursorUs = cut.endInBeatUs
      }
      if (beatCursorUs < beatDur) {
        primaryVideo += anchorOrGap(beat, beatCursorUs, beatDur - beatCursorUs)
      }

      // 2. Optional PiP video sequence (aligned to absolute timeline with explicit gaps).
      if (hasAnyPip) {
        var pipCursorUs = 0L
        for (pip in beat.pipClips.sortedBy { it.offsetInBeatUs }) {
          if (pip.offsetInBeatUs > pipCursorUs) {
            pipSegments += PipSegmentSpec.Gap(
              timelineStartUs = timelineCursorUs + pipCursorUs,
              durationUs = pip.offsetInBeatUs - pipCursorUs,
            )
          }
          pipSegments += PipSegmentSpec.Clip(
            beatId = beat.id,
            pipId = pip.id,
            media = pip.media,
            clipStartUs = pip.sourceStartUs,
            timelineStartUs = timelineCursorUs + pip.offsetInBeatUs,
            durationUs = pip.durationUs,
            centerX = pip.centerX,
            centerY = pip.centerY,
            scaleX = pip.scaleX,
            scaleY = pip.scaleY,
            alpha = pip.alpha,
          )
          pipCursorUs = pip.endInBeatUs
        }
        if (pipCursorUs < beatDur) {
          pipSegments += PipSegmentSpec.Gap(
            timelineStartUs = timelineCursorUs + pipCursorUs,
            durationUs = beatDur - pipCursorUs,
          )
        }
      }

      // 3. Voice audio sequence.
      val voice = beat.voice
      if (voice != null) {
        voiceAudio += AudioSegmentSpec.Clip(
          media = voice,
          clipStartUs = 0L,
          durationUs = beatDur.coerceAtMost(voice.durationUs),
          volume = 1.0f,
        )
      } else {
        voiceAudio += AudioSegmentSpec.Gap(durationUs = beatDur)
      }

      timelineCursorUs += beatDur
    }

    // 4. Optional MusicBed audio sequence trimmed/looped across totalDurationUs.
    val musicSegments = mutableListOf<AudioSegmentSpec>()
    val bed = project.musicBed
    if (bed != null && timelineCursorUs > 0L) {
      var remainingUs = timelineCursorUs
      var startUs = bed.sourceStartUs
      while (remainingUs > 0L) {
        val availableUs = (bed.media.durationUs - startUs).coerceAtLeast(1L)
        val takeUs = remainingUs.coerceAtMost(availableUs)
        musicSegments += AudioSegmentSpec.Clip(
          media = bed.media,
          clipStartUs = startUs,
          durationUs = takeUs,
          volume = bed.volume,
        )
        remainingUs -= takeUs
        startUs = 0L
      }
    }

    return CompositionSpec(
      projectId = project.id,
      revision = project.revision,
      outputWidthPx = project.outputWidthPx,
      outputHeightPx = project.outputHeightPx,
      totalDurationUs = timelineCursorUs,
      primaryVideo = primaryVideo,
      pipVideo = if (hasAnyPip) pipSegments else emptyList(),
      voiceAudio = voiceAudio,
      musicBedAudio = musicSegments,
    )
  }

  private fun anchorOrGap(beat: Beat, startInBeatUs: Long, durationUs: Long): VideoSegmentSpec {
    val anchor = beat.anchor ?: return VideoSegmentSpec.Gap(durationUs)
    val clampedStart = if (anchor.kind == MediaKind.IMAGE) 0L else startInBeatUs.coerceAtMost((anchor.durationUs - 1L).coerceAtLeast(0L))
    val activeOverlays = overlaysOverlapping(beat.overlays, startInBeatUs, startInBeatUs + durationUs)
    return VideoSegmentSpec.Clip(
      beatId = beat.id,
      media = anchor,
      clipStartUs = clampedStart,
      durationUs = durationUs,
      isCutaway = false,
      overlays = activeOverlays,
    )
  }

  private fun overlaysOverlapping(
    overlays: List<OverlaySpec>,
    windowStartUs: Long,
    windowEndUs: Long,
  ): List<OverlaySpec> =
    overlays.filter { it.offsetInBeatUs < windowEndUs && it.endInBeatUs > windowStartUs }
}
