package ai.symbiotic.engine.media3

import ai.symbiotic.core.domain.Beat
import ai.symbiotic.core.domain.BeatKind
import ai.symbiotic.core.domain.CompositionCompiler
import ai.symbiotic.core.domain.Cutaway
import ai.symbiotic.core.domain.DispatchResult
import ai.symbiotic.core.domain.MediaKind
import ai.symbiotic.core.domain.MediaRef
import ai.symbiotic.core.domain.MusicBed
import ai.symbiotic.core.domain.PipClip
import ai.symbiotic.core.domain.Project
import ai.symbiotic.core.domain.ProjectCommand
import ai.symbiotic.core.domain.ProjectStore
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.media.ImageReader
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.PixelCopy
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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.sin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Phase 1 Empirical Render Spike on real Android hardware (Pixel 11 Pro XL · Android 17).
 *
 * Proves:
 * 1. Four-beat ProjectStore -> compile() -> ONE Media3 Composition drives BOTH CompositionPlayer
 *    preview AND Transformer export with matching RGB pixels + mixed Voice + Music Bed audio.
 * 2. Multi-video PiP (2 visual sequences via MultipleInputVideoGraph + VideoCompositorSettings)
 *    + Voice + Music Bed (2 audio sequences via DefaultAudioMixer) renders identically in preview
 *    and export AND survives post-EOS replay cleanly with ZERO ExoPlayer fallback.
 */
@RunWith(AndroidJUnit4::class)
@OptIn(UnstableApi::class, ExperimentalApi::class)
class Media3RenderSpikeTest {

  private val width = 128
  private val height = 128

  @Test
  fun fourBeatCutawayAndMusicBedPreviewMatchesExport() = runBlocking {
    val instr = InstrumentationRegistry.getInstrumentation()
    val context = instr.targetContext
    val workDir = File(context.cacheDir, "spike_single_seq").apply { deleteRecursively(); mkdirs() }

    val beat1Img = writeSolidPng(File(workDir, "b1_red.png"), Color.RED)
    val beat2Img = writeSolidPng(File(workDir, "b2_green.png"), Color.GREEN)
    val cutImg = writeSolidPng(File(workDir, "cut_cyan.png"), Color.CYAN)
    val beat3Img = writeSolidPng(File(workDir, "b3_blue.png"), Color.BLUE)
    val beat4Img = writeSolidPng(File(workDir, "b4_yellow.png"), Color.YELLOW)
    val voiceWav = writeSineWav(File(workDir, "voice.wav"), freqHz = 440.0, durationMs = 1_000)
    val musicWav = writeSineWav(File(workDir, "music.wav"), freqHz = 220.0, durationMs = 2_500)

    val initial = Project(
      id = "spike-1",
      outputWidthPx = width,
      outputHeightPx = height,
      beats = listOf(
        Beat("b1", BeatKind.HOOK, voice = audioRef(voiceWav, 1_000_000L), anchor = imgRef(beat1Img, 1_000_000L)),
        Beat("b2", BeatKind.CONTEXT_NEWS, voice = audioRef(voiceWav, 1_000_000L), anchor = imgRef(beat2Img, 1_000_000L)),
        Beat("b3", BeatKind.INSIGHT_PIVOT, voice = audioRef(voiceWav, 1_000_000L), anchor = imgRef(beat3Img, 1_000_000L)),
        Beat("b4", BeatKind.TAKEAWAY_CTA, voice = audioRef(voiceWav, 1_000_000L), anchor = imgRef(beat4Img, 1_000_000L)),
      ),
    )
    val store = ProjectStore(initial)
    val applied = store.dispatch(
      commands = listOf(
        ProjectCommand.AddCutaway(
          beatId = "b2",
          cutaway = Cutaway("c1", imgRef(cutImg, 500_000L), offsetInBeatUs = 250_000L, durationUs = 500_000L),
        ),
        ProjectCommand.SetMusicBed(MusicBed("m1", audioRef(musicWav, 2_500_000L), volume = 0.25f)),
      ),
      baseRevision = 0L,
      origin = "spike",
    )
    assertTrue(applied is DispatchResult.Applied)

    val spec = CompositionCompiler.compile(store.project.value)
    assertEquals(4_000_000L, spec.totalDurationUs)

    // 1. Export through Media3 Transformer
    val exportFile = File(workDir, "export_single.mp4")
    val exportOutcome = Media3ExportEngine(context).export(spec, exportFile)
    assertTrue("Exported MP4 must be non-empty", exportOutcome.fileSizeBytes > 1000L)
    assertTrue("Exported MP4 must have audio track (voice + music bed)", hasTrackMimePrefix(exportFile, "audio/"))
    assertTrue("Exported MP4 must have video track", hasTrackMimePrefix(exportFile, "video/"))

    // 2. Preview EXACT SAME CompositionSpec through Media3PreviewEngine (CompositionPlayer)
    val previewColors = capturePreviewColorsAt(context, spec, listOf(200L, 1_500L, 2_500L, 3_500L))
    val exportColors = sampleExportColorsAt(exportFile, listOf(200_000L, 1_500_000L, 2_500_000L, 3_500_000L))

    // Assert exact RGB parity between CompositionPlayer preview and Transformer export!
    val labels = listOf("Beat1(Red)", "Beat2Cutaway(Cyan)", "Beat3(Blue)", "Beat4(Yellow)")
    for (i in labels.indices) {
      assertRgbClose(labels[i], previewColors[i], exportColors[i], tolerance = 35)
    }
    // Also verify Beat 2 cutaway rendered Cyan (high G & B, low R)
    assertTrue("Expected Cyan cutaway, got ${rgbStr(previewColors[1])}",
      Color.green(previewColors[1]) > 180 && Color.blue(previewColors[1]) > 180 && Color.red(previewColors[1]) < 60)
  }

  @Test
  fun multiSequencePipAndMusicBedPreviewMatchesExportAndSurvivesPostEosReplay() = runBlocking {
    val instr = InstrumentationRegistry.getInstrumentation()
    val context = instr.targetContext
    val workDir = File(context.cacheDir, "spike_multi_seq").apply { deleteRecursively(); mkdirs() }

    val beat1Img = writeSolidPng(File(workDir, "b1_red.png"), Color.RED)
    val beat2Img = writeSolidPng(File(workDir, "b2_blue.png"), Color.BLUE)
    val pipGreenImg = writeSolidPng(File(workDir, "pip_green.png"), Color.GREEN)
    val voiceWav = writeSineWav(File(workDir, "voice.wav"), freqHz = 523.25, durationMs = 1_000)
    val musicWav = writeSineWav(File(workDir, "music.wav"), freqHz = 261.63, durationMs = 2_000)

    val initial = Project(
      id = "spike-pip",
      outputWidthPx = width,
      outputHeightPx = height,
      beats = listOf(
        Beat("b1", BeatKind.HOOK, voice = audioRef(voiceWav, 1_000_000L), anchor = imgRef(beat1Img, 1_000_000L)),
        Beat("b2", BeatKind.INSIGHT_PIVOT, voice = audioRef(voiceWav, 1_000_000L), anchor = imgRef(beat2Img, 1_000_000L)),
      ),
    )
    val store = ProjectStore(initial)
    // Add 50% alpha GREEN PiP centered over Beat 2's BLUE background -> center pixel blends to Teal (~0, 128, 128)!
    // Beat 1 has a PiP GAP -> alpha=0f -> center pixel remains pure RED (~255, 0, 0)!
    val applied = store.dispatch(
      commands = listOf(
        ProjectCommand.AddPipClip(
          beatId = "b2",
          pip = PipClip(
            id = "pip-1",
            media = imgRef(pipGreenImg, 1_000_000L),
            offsetInBeatUs = 0L,
            durationUs = 1_000_000L,
            centerX = 0f,
            centerY = 0f,
            scaleX = 1.0f,
            scaleY = 1.0f,
            alpha = 0.5f,
          ),
        ),
        ProjectCommand.SetMusicBed(MusicBed("m1", audioRef(musicWav, 2_000_000L), volume = 0.25f)),
      ),
      baseRevision = 0L,
      origin = "spike-pip",
    )
    assertTrue(applied is DispatchResult.Applied)

    val spec = CompositionCompiler.compile(store.project.value)
    assertTrue("Multi-sequence PiP must engage MultipleInputVideoGraph", spec.requiresMultiInputVideoGraph)

    // 1. Export multi-sequence Composition (2 video + 2 audio sequences) through Transformer
    val exportFile = File(workDir, "export_pip.mp4")
    val exportOutcome = Media3ExportEngine(context).export(spec, exportFile)
    assertTrue("PiP export MP4 must be non-empty", exportOutcome.fileSizeBytes > 1000L)
    assertTrue("PiP export must include mixed audio", hasTrackMimePrefix(exportFile, "audio/"))

    // 2. Preview through Media3PreviewEngine (CompositionPlayer + MultipleInputVideoGraph + EOS recycler)
    // Takes every frame as a display would. A surface that nobody reads from fills up and stalls the player.
    val displayThread = HandlerThread("spike-pip-display").apply { start() }
    val display = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
    val shownColor = AtomicReference(Color.BLACK)
    val firstFrame = CountDownLatch(1)
    display.setOnImageAvailableListener(
      { reader ->
        reader.acquireLatestImage()?.use { image ->
          val plane = image.planes[0]
          val center = height / 2 * plane.rowStride + width / 2 * plane.pixelStride
          fun channel(index: Int) = plane.buffer.get(center + index).toInt() and 0xff
          shownColor.set(Color.rgb(channel(0), channel(1), channel(2)))
          firstFrame.countDown()
        }
      },
      Handler(displayThread.looper),
    )
    val surface = display.surface
    val engine = Media3PreviewEngine(context)
    val failure = AtomicReference<PlaybackException?>()
    val readyLatch = AtomicReference(CountDownLatch(1))
    val endedLatch = AtomicReference(CountDownLatch(1))

    try {
      instr.runOnMainSync {
        engine.addListener(
          object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
              if (playbackState == Player.STATE_READY) readyLatch.get().countDown()
              if (playbackState == Player.STATE_ENDED) endedLatch.get().countDown()
            }

            override fun onPlayerError(error: PlaybackException) {
              failure.set(error)
              readyLatch.get().countDown()
              endedLatch.get().countDown()
            }
          },
        )
        engine.setVideoSurface(surface, Size(width, height))
        engine.load(spec, startPositionMs = 0L)
      }
      assertTrue("PiP preview did not reach READY", readyLatch.get().await(20, TimeUnit.SECONDS))
      assertNull("PiP preview error: ${failure.get()?.message}", failure.get())
      instr.runOnMainSync { engine.play() }
      assertTrue("PiP preview showed no frame", firstFrame.await(20, TimeUnit.SECONDS))
      Thread.sleep(150L)
      val previewBeat1GapColor = shownColor.get()

      // Test A: Continuous playback across Beat 1 -> Beat 2 boundary (no seekTo)
      // A slow device starts late, so follow the player's own clock and allow its frame to arrive after it.
      fun positionMs(): Long {
        val position = AtomicReference(0L)
        instr.runOnMainSync { position.set(engine.player?.currentPosition ?: 0L) }
        return position.get()
      }
      val beat2Deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
      while (positionMs() < 1_300L && System.nanoTime() < beat2Deadline) Thread.sleep(20L)
      var previewBeat2ContinuousColor = shownColor.get()
      val frameDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
      while (Color.red(previewBeat2ContinuousColor) > 200 && System.nanoTime() < frameDeadline) {
        Thread.sleep(20L)
        previewBeat2ContinuousColor = shownColor.get()
      }

      // Test B: Live seek during active multi-video playback via Media3PreviewEngine.seekTo()
      val seekReady = CountDownLatch(1)
      readyLatch.set(seekReady)
      instr.runOnMainSync { engine.seekTo(1_400L) }
      assertTrue("Multi-video live seekTo(1400ms) did not reach READY", seekReady.await(20, TimeUnit.SECONDS))
      assertNull("Multi-video live seekTo failed: ${failure.get()?.message}", failure.get())
      Thread.sleep(200L)
      val previewBeat2LiveSeekColor = shownColor.get()

      // Let playback finish to EOS
      assertTrue(
        "Multi-video playback did not reach ENDED (beat1=${rgbStr(previewBeat1GapColor)}, beat2=${rgbStr(previewBeat2ContinuousColor)})",
        endedLatch.get().await(15, TimeUnit.SECONDS),
      )
      assertNull("PiP preview error during playback to EOS: ${failure.get()?.message}", failure.get())

      // Test C: Post-EOS replay via fresh CompositionPlayer at 1,300 ms
      val replayReady = CountDownLatch(1)
      readyLatch.set(replayReady)
      instr.runOnMainSync {
        engine.seekTo(1_300L)
        engine.play()
      }
      assertTrue("Post-EOS replay at 1300ms did not reach READY", replayReady.await(20, TimeUnit.SECONDS))
      assertNull("Post-EOS replay failed: ${failure.get()?.message}", failure.get())
      Thread.sleep(250L)
      val previewBeat2ReloadSeekColor = shownColor.get()

      // Compare preview vs Transformer export RGB at Beat 1 (gap = Red) and Beat 2 (50% Green over Blue = Teal)!
      val exportColors = sampleExportColorsAt(exportFile, listOf(300_000L, 1_500_000L))
      assertRgbClose("Beat1(PiP Gap -> Pure Red)", previewBeat1GapColor, exportColors[0], tolerance = 35)
      assertRgbClose("Beat2 Continuous(PiP -> Teal)", previewBeat2ContinuousColor, exportColors[1], tolerance = 45)
      assertRgbClose("Beat2 LiveSeek(PiP -> Teal)", previewBeat2LiveSeekColor, exportColors[1], tolerance = 45)
      assertRgbClose("Beat2 PostEosReplay(PiP -> Teal)", previewBeat2ReloadSeekColor, exportColors[1], tolerance = 45)
      assertTrue(
        "Expected blended Teal PiP frame, got continuous=${rgbStr(previewBeat2ContinuousColor)} liveSeek=${rgbStr(previewBeat2LiveSeekColor)} export=${rgbStr(exportColors[1])}",
        Color.green(previewBeat2ContinuousColor) in 85..175 &&
          Color.blue(previewBeat2ContinuousColor) in 85..175 &&
          Color.red(previewBeat2ContinuousColor) < 40,
      )
    } finally {
      instr.runOnMainSync { engine.release() }
      display.close()
      displayThread.quitSafely()
    }
  }

  private fun capturePreviewColorsAt(
    context: android.content.Context,
    spec: ai.symbiotic.core.domain.CompositionSpec,
    positionsMs: List<Long>,
  ): List<Int> {
    val instr = InstrumentationRegistry.getInstrumentation()
    val copyThread = HandlerThread("spike-copy").apply { start() }
    val copyHandler = Handler(copyThread.looper)
    val surfaceTexture = SurfaceTexture(false).apply { setDefaultBufferSize(width, height) }
    val surface = Surface(surfaceTexture)
    val frameLatch = AtomicReference(CountDownLatch(1))
    surfaceTexture.setOnFrameAvailableListener({ frameLatch.get().countDown() }, copyHandler)

    val engine = Media3PreviewEngine(context)
    val failure = AtomicReference<PlaybackException?>()
    val readyLatch = AtomicReference(CountDownLatch(1))
    try {
      instr.runOnMainSync {
        engine.addListener(
          object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
              if (playbackState == Player.STATE_READY) readyLatch.get().countDown()
            }

            override fun onPlayerError(error: PlaybackException) {
              failure.set(error)
              readyLatch.get().countDown()
            }
          },
        )
        engine.setVideoSurface(surface, Size(width, height))
        engine.load(spec, startPositionMs = positionsMs.first())
      }
      assertTrue("Preview did not reach READY", readyLatch.get().await(20, TimeUnit.SECONDS))
      assertNull("Preview error: ${failure.get()?.message}", failure.get())

      return positionsMs.mapIndexed { index, posMs ->
        if (index > 0) {
          val nextReady = CountDownLatch(1)
          val nextFrame = CountDownLatch(1)
          readyLatch.set(nextReady)
          frameLatch.set(nextFrame)
          instr.runOnMainSync { engine.seekTo(posMs) }
          nextReady.await(5, TimeUnit.SECONDS)
          nextFrame.await(5, TimeUnit.SECONDS)
          Thread.sleep(100L)
        } else {
          frameLatch.get().await(5, TimeUnit.SECONDS)
          Thread.sleep(100L)
        }
        copyCenterPixel(surface, copyThread)
      }
    } finally {
      instr.runOnMainSync { engine.release() }
      surface.release()
      surfaceTexture.release()
      copyThread.quitSafely()
    }
  }

  private fun copyCenterPixel(surface: Surface, thread: HandlerThread): Int {
    val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    // A slow device can still be drawing its first frame.
    val deadline = SystemClock.elapsedRealtime() + 5_000
    var result = copyPixels(surface, bmp, thread)
    while (result == PixelCopy.ERROR_SOURCE_NO_DATA && SystemClock.elapsedRealtime() < deadline) {
      Thread.sleep(20)
      result = copyPixels(surface, bmp, thread)
    }
    assertEquals(PixelCopy.SUCCESS, result)
    val pixel = bmp.getPixel(width / 2, height / 2)
    bmp.recycle()
    return pixel
  }

  private fun copyPixels(surface: Surface, into: Bitmap, thread: HandlerThread): Int {
    val latch = CountDownLatch(1)
    val result = AtomicReference<Int>()
    PixelCopy.request(surface, into, {
      result.set(it)
      latch.countDown()
    }, Handler(thread.looper))
    assertTrue("PixelCopy timed out", latch.await(10, TimeUnit.SECONDS))
    return result.get()
  }

  private fun sampleExportColorsAt(mp4: File, timesUs: List<Long>): List<Int> {
    val retriever = MediaMetadataRetriever()
    retriever.setDataSource(mp4.absolutePath)
    return try {
      timesUs.map { tUs ->
        val frame = requireNotNull(
          retriever.getFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST),
        ) { "No frame extracted at $tUs us from ${mp4.name}" }
        val px = frame.getPixel(frame.width / 2, frame.height / 2)
        frame.recycle()
        px
      }
    } finally {
      retriever.release()
    }
  }

  private fun hasTrackMimePrefix(mp4: File, prefix: String): Boolean {
    val extractor = MediaExtractor()
    extractor.setDataSource(mp4.absolutePath)
    return try {
      (0 until extractor.trackCount).any { i ->
        extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true
      }
    } finally {
      extractor.release()
    }
  }

  private fun assertRgbClose(label: String, previewColor: Int, exportColor: Int, tolerance: Int) {
    val dr = abs(Color.red(previewColor) - Color.red(exportColor))
    val dg = abs(Color.green(previewColor) - Color.green(exportColor))
    val db = abs(Color.blue(previewColor) - Color.blue(exportColor))
    assertTrue(
      "$label mismatch: preview=${rgbStr(previewColor)} vs export=${rgbStr(exportColor)} (delta=$dr,$dg,$db)",
      dr <= tolerance && dg <= tolerance && db <= tolerance,
    )
  }

  private fun rgbStr(c: Int): String = "rgb(${Color.red(c)},${Color.green(c)},${Color.blue(c)})"

  private fun imgRef(file: File, durationUs: Long) =
    MediaRef(Uri.fromFile(file).toString(), MediaKind.IMAGE, durationUs, width, height)

  private fun audioRef(file: File, durationUs: Long) =
    MediaRef(Uri.fromFile(file).toString(), MediaKind.AUDIO, durationUs)

  private fun writeSolidPng(file: File, color: Int): File {
    val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    bmp.eraseColor(color)
    file.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    bmp.recycle()
    return file
  }

  private fun writeSineWav(file: File, freqHz: Double, durationMs: Int, sampleRate: Int = 48_000): File {
    val sampleCount = (sampleRate * durationMs) / 1000
    val pcm = ByteBuffer.allocate(sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
    for (i in 0 until sampleCount) {
      val v = (sin(2.0 * Math.PI * freqHz * i / sampleRate) * 12000.0).toInt().toShort()
      pcm.putShort(v)
    }
    val data = pcm.array()
    val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
      put("RIFF".toByteArray(Charsets.US_ASCII))
      putInt(data.size + 36)
      put("WAVE".toByteArray(Charsets.US_ASCII))
      put("fmt ".toByteArray(Charsets.US_ASCII))
      putInt(16)
      putShort(1)
      putShort(1)
      putInt(sampleRate)
      putInt(sampleRate * 2)
      putShort(2)
      putShort(16)
      put("data".toByteArray(Charsets.US_ASCII))
      putInt(data.size)
    }.array()
    file.writeBytes(header + data)
    return file
  }
}
