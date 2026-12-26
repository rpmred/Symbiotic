package ai.symbiotic.engine.media3

import ai.symbiotic.core.domain.PipSegmentSpec
import androidx.annotation.OptIn
import androidx.media3.common.OverlaySettings
import androidx.media3.common.VideoCompositorSettings
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.StaticOverlaySettings

/**
 * Media3 `DefaultVideoCompositor` composites inputs in reverse registration order, so input `0`
 * is drawn on top of input `1`.
 *
 * When PiP clips exist:
 * - `inputId == 0`: PiP top visual sequence (transparent `alpha = 0f` during gaps, positioned via
 *   `StaticOverlaySettings` during active [PipSegmentSpec.Clip] windows).
 * - `inputId == 1`: Primary full-frame video sequence (anchor + full-frame cutaways).
 */
@OptIn(UnstableApi::class)
internal class SymbioticVideoCompositorSettings(
  private val outputWidth: Int,
  private val outputHeight: Int,
  private val pipSegments: List<PipSegmentSpec>,
) : VideoCompositorSettings {

  private val fullFrameOpaque: OverlaySettings = StaticOverlaySettings.Builder()
    .setAlphaScale(1f)
    .build()

  private val hiddenGap: OverlaySettings = StaticOverlaySettings.Builder()
    .setAlphaScale(0f)
    .build()

  override fun getOutputSize(inputSizes: List<Size>): Size =
    if (outputWidth > 0 && outputHeight > 0) {
      Size(outputWidth, outputHeight)
    } else {
      inputSizes.lastOrNull() ?: inputSizes.first()
    }

  override fun getOverlaySettings(inputId: Int, presentationTimeUs: Long): OverlaySettings {
    if (inputId != 0) return fullFrameOpaque
    val active = pipSegments.firstOrNull { seg ->
      presentationTimeUs >= seg.timelineStartUs &&
        presentationTimeUs < (seg.timelineStartUs + seg.durationUs)
    } ?: return hiddenGap

    return when (active) {
      is PipSegmentSpec.Gap -> hiddenGap
      is PipSegmentSpec.Clip -> StaticOverlaySettings.Builder()
        .setBackgroundFrameAnchor(active.centerX, active.centerY)
        .setOverlayFrameAnchor(0f, 0f)
        .setScale(active.scaleX, active.scaleY)
        .setAlphaScale(active.alpha)
        .build()
    }
  }
}
