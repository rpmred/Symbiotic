package ai.symbiotic.app.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** Sophon uses mono PCM16 at 24 kHz. Keep both audio buffers bounded. */
class ConversationAudio {
  private val rate = 24_000
  private var speaker: AudioTrack? = null

  @SuppressLint("MissingPermission")
  suspend fun record(send: suspend (ByteArray) -> Unit) = withContext(Dispatchers.IO) {
    val channel = AudioFormat.CHANNEL_IN_MONO
    val encoding = AudioFormat.ENCODING_PCM_16BIT
    val buffer = AudioRecord.getMinBufferSize(rate, channel, encoding)
    require(buffer > 0) { "24 kHz microphone capture unavailable" }
    val mic = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, channel, encoding, maxOf(buffer, 4800))
    val echo = runCatching { AcousticEchoCanceler.create(mic.audioSessionId) }.getOrNull()
    try {
      echo?.enabled = true
      mic.startRecording()
      check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Microphone unavailable" }
      val frame = ByteArray(1920)
      while (currentCoroutineContext().isActive) {
        val n = mic.read(frame, 0, frame.size)
        check(n > 0) { "Microphone read failed ($n)" }
        send(frame.copyOf(n))
      }
    } finally {
      echo?.release()
      mic.release()
    }
  }

  suspend fun play(pcm: ByteArray, sampleRate: Int) = withContext(Dispatchers.IO) {
    require(sampleRate == rate && pcm.size % 2 == 0)
    val track = synchronized(this@ConversationAudio) {
      speaker ?: AudioTrack.Builder()
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
          .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
          .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
        .setBufferSizeInBytes(maxOf(9600, AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)))
        .setTransferMode(AudioTrack.MODE_STREAM).build().also { speaker = it; it.play() }
    }
    var offset = 0
    while (offset < pcm.size && currentCoroutineContext().isActive) {
      val written = track.write(pcm, offset, pcm.size - offset)
      if (synchronized(this@ConversationAudio) { track !== speaker }) break
      check(written > 0) { "Speaker write failed ($written)" }
      offset += written
    }
  }

  @Synchronized fun stop() {
    speaker?.let { it.pause(); it.flush(); it.release() }
    speaker = null
  }
}
