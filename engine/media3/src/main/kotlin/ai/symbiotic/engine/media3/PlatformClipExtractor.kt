package ai.symbiotic.engine.media3

import ai.symbiotic.core.contracts.mesh.ArtifactRef
import ai.symbiotic.core.contracts.mesh.ArtifactStore
import ai.symbiotic.core.contracts.mesh.LumaFrame
import ai.symbiotic.core.contracts.mesh.MonoResampler
import ai.symbiotic.core.contracts.mesh.TimedFrame
import ai.symbiotic.core.contracts.mesh.WavAudio
import ai.symbiotic.core.workflow.ClipExtractor
import ai.symbiotic.core.workflow.ClipFrames
import android.graphics.Bitmap
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Decodes clips with Android's own codecs. */
class PlatformClipExtractor(private val fileOf: suspend (ArtifactRef) -> File) : ClipExtractor {
  override suspend fun audio(clip: ArtifactRef, artifacts: ArtifactStore, owner: String): ArtifactRef? =
    withContext(Dispatchers.IO) {
      val pcm = decodeAudio(fileOf(clip)) ?: return@withContext null
      artifacts.putDerived(WavAudio.MIME_TYPE, listOf(clip), owner, WavAudio(SPEECH_RATE, pcm).encode().inputStream())
    }

  override suspend fun frames(clip: ArtifactRef, artifacts: ArtifactStore, owner: String): ClipFrames =
    withContext(Dispatchers.IO) {
      val retriever = MediaMetadataRetriever()
      try {
        retriever.setDataSource(fileOf(clip).path)
        val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        require(durationMs != null && durationMs > 0) { "The clip has no readable duration" }
        val stepMs = maxOf(FRAME_INTERVAL_MS, durationMs / MAX_FRAMES + 1)
        val frames = (0 until durationMs step stepMs).mapNotNull { atMs ->
          currentCoroutineContext().ensureActive()
          val bitmap = retriever.getScaledFrameAtTime(
            atMs * 1_000, MediaMetadataRetriever.OPTION_CLOSEST, FRAME_EDGE, FRAME_EDGE,
          ) ?: return@mapNotNull null
          val luma = try {
            luma(bitmap)
          } finally {
            bitmap.recycle()
          }
          TimedFrame(atMs, artifacts.putDerived(LumaFrame.MIME_TYPE, listOf(clip), owner, luma.encode().inputStream()))
        }
        check(frames.isNotEmpty()) { "The clip has no readable frames" }
        ClipFrames(frames, durationMs)
      } finally {
        retriever.release()
      }
    }

  private fun luma(bitmap: Bitmap): LumaFrame {
    val pixels = IntArray(bitmap.width * bitmap.height)
    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    val luma = ByteArray(pixels.size) { i ->
      val p = pixels[i]
      // BT.601 weights in 1/256ths.
      (((p shr 16 and 0xff) * 77 + (p shr 8 and 0xff) * 150 + (p and 0xff) * 29) shr 8).toByte()
    }
    return LumaFrame(bitmap.width, bitmap.height, luma)
  }

  /** Returns 16 kHz mono PCM16, or null when there is no audio track. */
  private suspend fun decodeAudio(file: File): ByteArray? {
    val extractor = MediaExtractor()
    var codec: MediaCodec? = null
    try {
      extractor.setDataSource(file.path)
      val track = (0 until extractor.trackCount).firstOrNull {
        extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")
      } ?: return null
      extractor.selectTrack(track)
      val format = extractor.getTrackFormat(track)
      val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0
      require(durationUs <= MAX_AUDIO_US) { "The clip is longer than ${MAX_AUDIO_US / 60_000_000} minutes" }
      format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
      val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
      codec = decoder
      decoder.configure(format, null, null, 0)
      decoder.start()
      return drain(extractor, decoder)
    } finally {
      codec?.release()
      extractor.release()
    }
  }

  private suspend fun drain(extractor: MediaExtractor, decoder: MediaCodec): ByteArray {
    val info = MediaCodec.BufferInfo()
    val output = ByteArrayOutputStream()
    var resampler: MonoResampler? = null
    var inputDone = false
    while (true) {
      currentCoroutineContext().ensureActive()
      if (!inputDone) {
        val index = decoder.dequeueInputBuffer(TIMEOUT_US)
        if (index >= 0) {
          val size = extractor.readSampleData(decoder.getInputBuffer(index)!!, 0)
          if (size < 0) {
            decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            inputDone = true
          } else {
            decoder.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
            extractor.advance()
          }
        }
      }
      val index = decoder.dequeueOutputBuffer(info, TIMEOUT_US)
      if (index < 0) continue
      if (info.size > 0) {
        val active = resampler ?: resampler(decoder.outputFormat).also { resampler = it }
        val buffer = decoder.getOutputBuffer(index)!!.order(ByteOrder.nativeOrder())
        buffer.position(info.offset).limit(info.offset + info.size)
        val samples = buffer.asShortBuffer()
        output.write(active.append(ShortArray(samples.remaining()).also { samples.get(it) }))
      }
      decoder.releaseOutputBuffer(index, false)
      if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return output.toByteArray()
    }
  }

  private fun resampler(format: MediaFormat): MonoResampler {
    val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) format.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
    check(encoding == AudioFormat.ENCODING_PCM_16BIT) { "The decoder returned an unsupported sample format" }
    return MonoResampler(format.getInteger(MediaFormat.KEY_SAMPLE_RATE), format.getInteger(MediaFormat.KEY_CHANNEL_COUNT), SPEECH_RATE)
  }

  private companion object {
    const val SPEECH_RATE = 16_000
    const val FRAME_INTERVAL_MS = 500L
    const val MAX_FRAMES = 240
    const val FRAME_EDGE = 64
    const val TIMEOUT_US = 10_000L
    const val MAX_AUDIO_US = 20L * 60 * 1_000_000
  }
}
