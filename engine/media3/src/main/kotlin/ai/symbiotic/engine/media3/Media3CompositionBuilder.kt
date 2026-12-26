package ai.symbiotic.engine.media3

import ai.symbiotic.core.domain.AudioSegmentSpec
import ai.symbiotic.core.domain.CompositionSpec
import ai.symbiotic.core.domain.MediaKind
import ai.symbiotic.core.domain.MediaRef
import ai.symbiotic.core.domain.OverlaySpec
import ai.symbiotic.core.domain.PipSegmentSpec
import ai.symbiotic.core.domain.VideoSegmentSpec
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.Presentation
import androidx.media3.effect.StaticOverlaySettings
import androidx.media3.effect.TextOverlay
import androidx.media3.effect.TextureOverlay
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import java.io.File

/**
 * Pure 1:1 translator from pure-JVM [CompositionSpec] to ONE Media3 [Composition]
 * consumed identically by [Media3PreviewEngine] (`CompositionPlayer`) and
 * [Media3ExportEngine] (`Transformer`).
 */
@OptIn(UnstableApi::class)
class Media3CompositionBuilder(
  private val appContext: Context,
) {
  private val blankGapFile: File by lazy { ensureGapPng("symbiotic_black_gap.png", Color.BLACK) }
  private val transparentGapFile: File by lazy { ensureGapPng("symbiotic_transparent_gap.png", Color.TRANSPARENT) }

  fun build(spec: CompositionSpec): Composition {
    require(spec.totalDurationUs > 0L) { "CompositionSpec totalDurationUs must be > 0" }

    val sequences = mutableListOf<EditedMediaItemSequence>()

    // 1. If PiP clips exist, input 0 MUST be the top visual sequence (DefaultVideoCompositor draws input 0 on top).
    if (spec.requiresMultiInputVideoGraph) {
      val pipBuilder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
      for (seg in spec.pipVideo) {
        when (seg) {
          is PipSegmentSpec.Gap -> {
            pipBuilder.addItem(imagePlaceholderItem(transparentGapFile, seg.durationUs))
          }
          is PipSegmentSpec.Clip -> {
            pipBuilder.addItem(
              buildVisualItem(
                media = seg.media,
                clipStartUs = seg.clipStartUs,
                durationUs = seg.durationUs,
                overlays = emptyList(),
              ),
            )
          }
        }
      }
      sequences += pipBuilder.build()
    }

    // 2. Primary full-frame video sequence (anchor slices + full-frame cutaways + text overlays).
    val primaryVideoBuilder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
    for (seg in spec.primaryVideo) {
      when (seg) {
        is VideoSegmentSpec.Gap -> {
          primaryVideoBuilder.addItem(imagePlaceholderItem(blankGapFile, seg.durationUs))
        }
        is VideoSegmentSpec.Clip -> {
          primaryVideoBuilder.addItem(
            buildVisualItem(
              media = seg.media,
              clipStartUs = seg.clipStartUs,
              durationUs = seg.durationUs,
              overlays = seg.overlays,
            ),
          )
        }
      }
    }
    sequences += primaryVideoBuilder.build()

    // 3. Voice audio sequence (mixed via DefaultAudioMixer).
    if (spec.voiceAudio.any { it is AudioSegmentSpec.Clip }) {
      val voiceBuilder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
      for (seg in spec.voiceAudio) {
        when (seg) {
          is AudioSegmentSpec.Gap -> voiceBuilder.addGap(seg.durationUs)
          is AudioSegmentSpec.Clip -> voiceBuilder.addItem(buildAudioItem(seg))
        }
      }
      sequences += voiceBuilder.build()
    }

    // 4. Optional MusicBed audio sequence (mixed natively alongside voice via DefaultAudioMixer).
    if (spec.musicBedAudio.any { it is AudioSegmentSpec.Clip }) {
      val musicBuilder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
      for (seg in spec.musicBedAudio) {
        when (seg) {
          is AudioSegmentSpec.Gap -> musicBuilder.addGap(seg.durationUs)
          is AudioSegmentSpec.Clip -> musicBuilder.addItem(buildAudioItem(seg))
        }
      }
      sequences += musicBuilder.build()
    }

    val compBuilder = Composition.Builder(sequences)
    if (spec.requiresMultiInputVideoGraph) {
      compBuilder.setVideoCompositorSettings(
        SymbioticVideoCompositorSettings(
          outputWidth = spec.outputWidthPx,
          outputHeight = spec.outputHeightPx,
          pipSegments = spec.pipVideo,
        ),
      )
    } else if (spec.outputWidthPx > 0 && spec.outputHeightPx > 0) {
      compBuilder.setEffects(
        Effects(
          emptyList(),
          listOf(
            Presentation.createForWidthAndHeight(
              spec.outputWidthPx,
              spec.outputHeightPx,
              Presentation.LAYOUT_SCALE_TO_FIT,
            ),
          ),
        ),
      )
    }
    return compBuilder.build()
  }

  private fun buildVisualItem(
    media: MediaRef,
    clipStartUs: Long,
    durationUs: Long,
    overlays: List<OverlaySpec>,
  ): EditedMediaItem {
    val mediaItemBuilder = MediaItem.Builder().setUri(Uri.parse(media.uri))
    val sourceDurationUs = if (media.kind == MediaKind.IMAGE) {
      val durationMs = (durationUs / 1_000L).coerceAtLeast(1L)
      mediaItemBuilder.setImageDurationMs(durationMs)
      durationMs * 1_000L
    } else {
      val clampedStartUs = clipStartUs.coerceAtLeast(0L)
      val clampedEndUs = (clampedStartUs + durationUs).coerceAtMost(media.durationUs)
      mediaItemBuilder.setClippingConfiguration(
        MediaItem.ClippingConfiguration.Builder()
          .setStartPositionUs(clampedStartUs)
          .setEndPositionUs(clampedEndUs)
          .build(),
      )
      media.durationUs.coerceAtLeast(clampedEndUs)
    }

    val videoEffects = mutableListOf<Effect>()
    if (overlays.isNotEmpty()) {
      val textureOverlays: List<TextureOverlay> = overlays.map { ov ->
        val padded = "  ${ov.text}  "
        val text = SpannableString(padded).apply {
          setSpan(ForegroundColorSpan(Color.WHITE), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
          setSpan(BackgroundColorSpan(0xB308101E.toInt()), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
          setSpan(RelativeSizeSpan(0.58f), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val settings = StaticOverlaySettings.Builder()
          .setBackgroundFrameAnchor(ov.centerX, ov.centerY)
          .setOverlayFrameAnchor(0f, 0f)
          .build()
        TextOverlay.createStaticTextOverlay(text, settings)
      }
      videoEffects += OverlayEffect(textureOverlays)
    }

    return EditedMediaItem.Builder(mediaItemBuilder.build())
      .setRemoveAudio(true)
      .setDurationUs(sourceDurationUs)
      .setFrameRate(30)
      .setEffects(Effects(emptyList(), videoEffects))
      .build()
  }

  private fun buildAudioItem(seg: AudioSegmentSpec.Clip): EditedMediaItem {
    val clampedStartUs = seg.clipStartUs.coerceAtLeast(0L)
    val clampedEndUs = (clampedStartUs + seg.durationUs).coerceAtMost(seg.media.durationUs)
    val mediaItem = MediaItem.Builder()
      .setUri(Uri.parse(seg.media.uri))
      .setClippingConfiguration(
        MediaItem.ClippingConfiguration.Builder()
          .setStartPositionUs(clampedStartUs)
          .setEndPositionUs(clampedEndUs)
          .build(),
      )
      .build()

    val processors: List<AudioProcessor> = if (seg.volume != 1.0f) {
      listOf(GainAudioProcessor(seg.volume))
    } else {
      emptyList()
    }

    return EditedMediaItem.Builder(mediaItem)
      .setRemoveVideo(true)
      .setDurationUs(seg.media.durationUs.coerceAtLeast(clampedEndUs))
      .setEffects(Effects(processors, emptyList()))
      .build()
  }

  private fun imagePlaceholderItem(file: File, durationUs: Long): EditedMediaItem {
    val durationMs = (durationUs / 1_000L).coerceAtLeast(1L)
    val mediaItem = MediaItem.Builder()
      .setUri(Uri.fromFile(file))
      .setImageDurationMs(durationMs)
      .build()
    return EditedMediaItem.Builder(mediaItem)
      .setRemoveAudio(true)
      .setDurationUs(durationUs)
      .setFrameRate(30)
      .build()
  }

  private fun ensureGapPng(name: String, argbColor: Int): File {
    val dir = File(appContext.cacheDir, "symbiotic_gaps").apply { mkdirs() }
    val file = File(dir, name)
    if (!file.exists()) {
      val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
      bmp.eraseColor(argbColor)
      file.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
      bmp.recycle()
    }
    return file
  }
}
