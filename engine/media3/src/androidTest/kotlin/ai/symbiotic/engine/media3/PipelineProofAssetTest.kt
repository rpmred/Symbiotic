package ai.symbiotic.engine.media3

import ai.symbiotic.core.domain.Beat
import ai.symbiotic.core.domain.BeatKind
import ai.symbiotic.core.domain.CompositionCompiler
import ai.symbiotic.core.domain.Cutaway
import ai.symbiotic.core.domain.DispatchResult
import ai.symbiotic.core.domain.MediaKind
import ai.symbiotic.core.domain.MediaRef
import ai.symbiotic.core.domain.MusicBed
import ai.symbiotic.core.domain.OverlayRole
import ai.symbiotic.core.domain.OverlaySpec
import ai.symbiotic.core.domain.PipClip
import ai.symbiotic.core.domain.Project
import ai.symbiotic.core.domain.ProjectCommand
import ai.symbiotic.core.domain.ProjectStore
import android.content.ContentValues
import android.graphics.SurfaceTexture
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Generates a real, playable 1080x1920 9:16 4-beat proof video (`symbiotic_pipeline_proof.mp4`)
 * through the full Symbiotic core pipeline on-device:
 *
 *   ProjectStore (One Writer) + Scarlet PendingChangeBatch (Keep)
 *     -> CompositionCompiler.compile()
 *     -> Media3CompositionBuilder (ONE Composition: Cutaway + PiP + Overlays + Voice + MusicBed)
 *     -> Media3PreviewEngine (CompositionPlayer + MultipleInputVideoGraph)
 *     -> Media3ExportEngine (Transformer -> H.264 / AAC MP4)
 *     -> Saved to /sdcard/Movies/Symbiotic/symbiotic_pipeline_proof.mp4 via MediaStore
 */
@RunWith(AndroidJUnit4::class)
@OptIn(UnstableApi::class, ExperimentalApi::class)
class PipelineProofAssetTest {

  @Test
  fun generatePlayablePipelineProofMp4(): Unit = runBlocking {
    val instr = InstrumentationRegistry.getInstrumentation()
    val context = instr.targetContext
    val inputDir = File("/data/local/tmp/symbiotic_proof_in")
    assumeTrue("Proof input assets not staged in ${inputDir.absolutePath}", inputDir.isDirectory)

    val beat1Vid = requireFile(inputDir, "beat1_hook.mp4")
    val beat2Vid = requireFile(inputDir, "beat2_context.mp4")
    val beat2CutVid = requireFile(inputDir, "beat2_cutaway.mp4")
    val beat3Vid = requireFile(inputDir, "beat3_pivot.mp4")
    val beat3PipImg = requireFile(inputDir, "beat3_pip.png")
    val beat4Vid = requireFile(inputDir, "beat4_cta.mp4")

    val beat1Voice = requireFile(inputDir, "beat1_voice.wav")
    val beat2Voice = requireFile(inputDir, "beat2_voice.wav")
    val beat3Voice = requireFile(inputDir, "beat3_voice.wav")
    val beat4Voice = requireFile(inputDir, "beat4_voice.wav")
    val musicBedWav = requireFile(inputDir, "music_bed.wav")

    val d1 = wavDurationUs(beat1Voice)
    val d2 = wavDurationUs(beat2Voice)
    val d3 = wavDurationUs(beat3Voice)
    val d4 = wavDurationUs(beat4Voice)
    val musicDur = wavDurationUs(musicBedWav)

    val initial = Project(
      id = "symbiotic-pipeline-proof-v1",
      revision = 0L,
      outputWidthPx = 1080,
      outputHeightPx = 1920,
      beats = listOf(
        Beat("b1", BeatKind.HOOK, script = "Symbiotic unifies eight local AI engines behind one Android core."),
        Beat("b2", BeatKind.CONTEXT_NEWS, script = "Every screen edit, agent batch, and render job flows through one store."),
        Beat("b3", BeatKind.INSIGHT_PIVOT, script = "One Media3 composition renders cutaways, picture in picture, and mixed audio."),
        Beat("b4", BeatKind.TAKEAWAY_CTA, script = "Verified end to end on Pixel 11 Pro XL with zero fallback renderers."),
      ),
    )

    val store = ProjectStore(initial)

    // 1. Dispatch finished media jobs (anchors, voices, Beat 2 cutaway, Beat 3 PiP, and Music Bed)
    val mediaBatch = store.dispatch(
      commands = listOf(
        ProjectCommand.SetBeatAnchor("b1", videoRef(beat1Vid, d1, 1080, 1920)),
        ProjectCommand.SetBeatVoice("b1", audioRef(beat1Voice, d1)),
        ProjectCommand.SetBeatAnchor("b2", videoRef(beat2Vid, d2, 1080, 1920)),
        ProjectCommand.SetBeatVoice("b2", audioRef(beat2Voice, d2)),
        ProjectCommand.AddCutaway(
          beatId = "b2",
          cutaway = Cutaway(
            id = "cut-prism",
            media = videoRef(beat2CutVid, 2_000_000L, 1080, 1920),
            offsetInBeatUs = 1_100_000L,
            durationUs = 2_000_000L,
          ),
        ),
        ProjectCommand.SetBeatAnchor("b3", videoRef(beat3Vid, d3, 1080, 1920)),
        ProjectCommand.SetBeatVoice("b3", audioRef(beat3Voice, d3)),
        ProjectCommand.AddPipClip(
          beatId = "b3",
          pip = PipClip(
            id = "pip-graph",
            media = imgRef(beat3PipImg, 3_600_000L, 1024, 1024),
            offsetInBeatUs = 600_000L,
            durationUs = 3_600_000L,
            centerX = 0.48f,
            centerY = 0.56f,
            scaleX = 0.36f,
            scaleY = 0.36f,
            alpha = 0.96f,
          ),
        ),
        ProjectCommand.SetBeatAnchor("b4", videoRef(beat4Vid, d4, 1080, 1920)),
        ProjectCommand.SetBeatVoice("b4", audioRef(beat4Voice, d4)),
        ProjectCommand.SetMusicBed(MusicBed("ambient-cmaj9", audioRef(musicBedWav, musicDur), volume = 0.22f)),
      ),
      baseRevision = 0L,
      origin = "pipeline-jobs",
    )
    assertTrue("Media dispatch failed: $mediaBatch", mediaBatch is DispatchResult.Applied)

    // 2. Propose and Keep a Scarlet AI overlay batch (atomically adding lower-thirds across beats)
    val proposed = store.proposeAiBatch(
      id = "scarlet-overlays-1",
      origin = "open-notebook-agent",
      summary = "Add beat lower-third titles across all 4 beats",
      commands = listOf(
        ProjectCommand.AddOverlay("b1", OverlaySpec("ov1", OverlayRole.HEADLINE, "SYMBIOTIC · 8 LOCAL AI ENGINES", 0L, d1, 0f, -0.72f)),
        ProjectCommand.AddOverlay("b2", OverlaySpec("ov2", OverlayRole.LOWER_THIRD, "ONE-WRITER PROJECT STORE + CUTAWAY", 0L, d2, 0f, -0.72f)),
        ProjectCommand.AddOverlay("b3", OverlaySpec("ov3", OverlayRole.LOWER_THIRD, "MEDIA3 1.12 · PIP + AUDIO MIXER", 0L, d3, 0f, -0.72f)),
        ProjectCommand.AddOverlay("b4", OverlaySpec("ov4", OverlayRole.HEADLINE, "PIXEL 11 PRO XL · ZERO FALLBACK", 0L, d4, 0f, -0.72f)),
      ),
      baseRevision = store.project.value.revision,
    ).getOrThrow()
    assertEquals(0, proposed.beforeProject.beats[0].overlays.size)
    assertEquals(1, proposed.afterProject.beats[0].overlays.size)

    val kept = store.keepPendingBatch(proposed.id)
    assertTrue("Scarlet Keep failed: $kept", kept is DispatchResult.Applied)

    // 3. Verify command log deterministically rebuilds the exact project
    assertEquals(store.project.value, ProjectStore.replay(initial, store.commandLog))

    // 4. Compile ONCE -> ONE Media3 Composition for BOTH preview and export
    val spec = CompositionCompiler.compile(store.project.value)
    assertTrue("Proof composition must exercise MultipleInputVideoGraph", spec.requiresMultiInputVideoGraph)
    assertTrue("Proof composition must include mixed music bed", spec.musicBedAudio.isNotEmpty())

    // 5. Verify live preview on Pixel 11 Pro XL using CompositionPlayer (same Composition)
    val surfaceTexture = SurfaceTexture(false).apply { setDefaultBufferSize(540, 960) }
    val surface = Surface(surfaceTexture)
    val previewEngine = Media3PreviewEngine(context)
    val previewFailure = AtomicReference<PlaybackException?>()
    val previewReady = CountDownLatch(1)
    try {
      instr.runOnMainSync {
        previewEngine.addListener(
          object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
              if (playbackState == Player.STATE_READY) previewReady.countDown()
            }

            override fun onPlayerError(error: PlaybackException) {
              previewFailure.set(error)
              previewReady.countDown()
            }
          },
        )
        previewEngine.setVideoSurface(surface, Size(540, 960))
        previewEngine.load(spec, startPositionMs = 0L)
      }
      assertTrue("CompositionPlayer preview failed to prepare", previewReady.await(25, TimeUnit.SECONDS))
      assertNull("CompositionPlayer error: ${previewFailure.get()?.message}", previewFailure.get())
    } finally {
      instr.runOnMainSync { previewEngine.release() }
      surface.release()
      surfaceTexture.release()
    }

    // 6. Export EXACT SAME Composition via Media3 Transformer to 1080x1920 MP4
    val stagingMp4 = File(context.cacheDir, "symbiotic_pipeline_proof.mp4")
    val outcome = Media3ExportEngine(context).export(spec, stagingMp4)
    assertTrue("Exported MP4 too small (${outcome.fileSizeBytes})", outcome.fileSizeBytes > 100_000L)
    // Hardware H.264 encoders may store portrait 1080x1920 as 1920x1080 + 90 deg rotation metadata.
    assertEquals(setOf(1080, 1920), setOf(outcome.widthPx, outcome.heightPx))

    // Verify both video and audio tracks exist and duration matches (~17.8s)
    val extractor = MediaExtractor().apply { setDataSource(stagingMp4.absolutePath) }
    val mimes = try {
      (0 until extractor.trackCount).mapNotNull { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) }
    } finally {
      extractor.release()
    }
    assertTrue("Missing video track in proof MP4: $mimes", mimes.any { it.startsWith("video/") })
    assertTrue("Missing audio track in proof MP4: $mimes", mimes.any { it.startsWith("audio/") })

    val retriever = MediaMetadataRetriever().apply { setDataSource(stagingMp4.absolutePath) }
    val actualDurationMs = try {
      retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
    } finally {
      retriever.release()
    }
    assertTrue("Unexpected proof duration: ${actualDurationMs}ms", actualDurationMs > 15_000L)

    // 7. Persist into shared Android Movies/Symbiotic via MediaStore so it survives test uninstall & is pullable!
    val resolver = context.contentResolver
    resolver.delete(
      MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
      "${MediaStore.Video.Media.DISPLAY_NAME}=?",
      arrayOf("symbiotic_pipeline_proof.mp4"),
    )
    val values = ContentValues().apply {
      put(MediaStore.Video.Media.DISPLAY_NAME, "symbiotic_pipeline_proof.mp4")
      put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
      put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/Symbiotic")
      put(MediaStore.Video.Media.IS_PENDING, 1)
    }
    val uri = requireNotNull(resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)) {
      "Failed to insert proof MP4 into MediaStore"
    }
    resolver.openOutputStream(uri)?.use { out ->
      stagingMp4.inputStream().use { it.copyTo(out) }
    } ?: error("Failed to open MediaStore output stream")
    values.clear()
    values.put(MediaStore.Video.Media.IS_PENDING, 0)
    val updated = resolver.update(uri, values, null, null)
    assertTrue("Failed to publish proof MP4 via MediaStore", updated > 0)
  }

  private fun requireFile(dir: File, name: String): File {
    val f = File(dir, name)
    require(f.isFile && f.length() > 0L) { "Missing staged proof asset: ${f.absolutePath}" }
    return f
  }

  private fun videoRef(file: File, durationUs: Long, w: Int, h: Int) =
    MediaRef(Uri.fromFile(file).toString(), MediaKind.VIDEO, durationUs, w, h)

  private fun imgRef(file: File, durationUs: Long, w: Int, h: Int) =
    MediaRef(Uri.fromFile(file).toString(), MediaKind.IMAGE, durationUs, w, h)

  private fun audioRef(file: File, durationUs: Long) =
    MediaRef(Uri.fromFile(file).toString(), MediaKind.AUDIO, durationUs)

  private fun wavDurationUs(wavFile: File): Long {
    // 48 kHz, mono, 16-bit PCM -> 96,000 bytes/sec after 44-byte RIFF header
    val dataBytes = (wavFile.length() - 44L).coerceAtLeast(960L)
    return (dataBytes * 1_000_000L) / 96_000L
  }
}
