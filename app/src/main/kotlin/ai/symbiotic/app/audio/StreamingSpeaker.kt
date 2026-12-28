package ai.symbiotic.app.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Plays 16-bit mono PCM as it arrives. [silence] drops what has not been heard yet. */
class StreamingSpeaker {
  private var track: AudioTrack? = null
  private var rate = 0

  @Volatile
  private var generation = 0

  suspend fun play(pcm16: ByteArray, sampleRateHz: Int) = withContext(Dispatchers.IO) {
    val started = generation
    val output = trackFor(sampleRateHz)
    var offset = 0
    // Short writes, so that silence() never has to wait for a long one.
    while (offset < pcm16.size && generation == started) {
      val written = output.write(pcm16, offset, pcm16.size - offset, AudioTrack.WRITE_NON_BLOCKING)
      check(written >= 0) { "Playback failed (error $written)" }
      offset += written
      if (written == 0) delay(10)
    }
  }

  @Synchronized
  fun silence() {
    generation++
    track?.run {
      pause()
      flush()
      play()
    }
  }

  @Synchronized
  fun release() {
    generation++
    track?.release()
    track = null
  }

  @Synchronized
  private fun trackFor(sampleRateHz: Int): AudioTrack {
    track?.takeIf { rate == sampleRateHz }?.let { return it }
    track?.release()
    val size = AudioTrack.getMinBufferSize(sampleRateHz, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
    return AudioTrack.Builder()
      .setAudioAttributes(
        AudioAttributes.Builder()
          .setUsage(AudioAttributes.USAGE_ASSISTANT)
          .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
          .build(),
      )
      .setAudioFormat(
        AudioFormat.Builder()
          .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
          .setSampleRate(sampleRateHz)
          .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
          .build(),
      )
      .setBufferSizeInBytes(size.coerceAtLeast(sampleRateHz / 5 * 2))
      .setTransferMode(AudioTrack.MODE_STREAM)
      .build()
      .also {
        it.play()
        track = it
        rate = sampleRateHz
      }
  }
}
