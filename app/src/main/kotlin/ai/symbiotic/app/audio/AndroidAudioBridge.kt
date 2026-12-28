package ai.symbiotic.app.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.MediaRecorder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Real Android audio playback and microphone WAV recording helper for Voicebox and Xybrid.
 */
class AndroidAudioBridge(
  private val appContext: Context,
) {
  private var pcmPlayer: AudioTrack? = null
  private var activePlayer: MediaPlayer? = null
  private var activeRecorder: AudioRecord? = null
  private var recordingJob: Job? = null
  private var pcmBuffer = ByteArrayOutputStream()

  @SuppressLint("MissingPermission")
  fun startRecording(scope: CoroutineScope, sampleRateHz: Int = 16_000) {
    stopRecordingAndBuildWav() // Ensure clean state
    val channelConfig = AudioFormat.CHANNEL_IN_MONO
    val audioFormat = AudioFormat.ENCODING_PCM_16BIT
    val minBuffer = AudioRecord.getMinBufferSize(sampleRateHz, channelConfig, audioFormat)
      .coerceAtLeast(4096)

    val recorder = AudioRecord(
      MediaRecorder.AudioSource.VOICE_RECOGNITION,
      sampleRateHz,
      channelConfig,
      audioFormat,
      minBuffer * 2,
    )
    try {
      check(recorder.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord failed to initialize" }
      recorder.startRecording()
      check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Cannot start microphone" }
    } catch (failure: Exception) {
      recorder.release()
      throw failure
    }
    val buffer = ByteArrayOutputStream()
    pcmBuffer = buffer
    activeRecorder = recorder

    recordingJob = scope.launch(Dispatchers.IO) {
      val chunk = ByteArray(minBuffer)
      while (isActive) {
        val read = recorder.read(chunk, 0, chunk.size)
        if (read <= 0) break
        if (isActive) buffer.write(chunk, 0, read)
      }
    }
  }

  fun stopRecordingAndBuildWav(sampleRateHz: Int = 16_000): ByteArray {
    recordingJob?.cancel()
    recordingJob = null
    activeRecorder?.let { rec ->
      try { rec.stop() } catch (_: Throwable) {}
      try { rec.release() } catch (_: Throwable) {}
    }
    activeRecorder = null
    val rawPcm = pcmBuffer.toByteArray()
    pcmBuffer = ByteArrayOutputStream()
    if (rawPcm.isEmpty()) return ByteArray(0)
    return wrapPcm16AsWav(rawPcm, sampleRateHz = sampleRateHz, channels = 1)
  }

  suspend fun playAudio(bytes: ByteArray, mimeType: String, sampleRateHz: Int? = null) =
    withContext(Dispatchers.IO) {
      stopPlayback()
      if (mimeType.contains("pcm", ignoreCase = true)) {
        playRawPcm16(bytes, sampleRateHz ?: 24_000)
        return@withContext
      }
      val ext = when {
        mimeType.contains("mpeg") || mimeType.contains("mp3") -> ".mp3"
        mimeType.contains("opus") || mimeType.contains("ogg") -> ".ogg"
        else -> ".wav"
      }
      val tempFile = File.createTempFile("symbiotic_tts_", ext, appContext.cacheDir)
      tempFile.writeBytes(bytes)
      val player = MediaPlayer().apply {
        setAudioAttributes(
          AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build(),
        )
        setDataSource(tempFile.absolutePath)
        setOnCompletionListener { mp ->
          mp.release()
          tempFile.delete()
          if (activePlayer === mp) activePlayer = null
        }
        prepare()
        start()
      }
      activePlayer = player
    }

  private fun playRawPcm16(pcmBytes: ByteArray, sampleRateHz: Int) {
    val track = AudioTrack.Builder()
      .setAudioAttributes(
        AudioAttributes.Builder()
          .setUsage(AudioAttributes.USAGE_MEDIA)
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
      .setBufferSizeInBytes(pcmBytes.size.coerceAtLeast(4096))
      .setTransferMode(AudioTrack.MODE_STATIC)
      .build()
    pcmPlayer = track
    track.setPlaybackPositionUpdateListener(object : AudioTrack.OnPlaybackPositionUpdateListener {
      override fun onMarkerReached(completed: AudioTrack) {
        if (pcmPlayer === completed) {
          pcmPlayer = null
          completed.release()
        }
      }
      override fun onPeriodicNotification(track: AudioTrack) {}
    }, android.os.Handler(android.os.Looper.getMainLooper()))
    track.notificationMarkerPosition = pcmBytes.size / 2
    track.write(pcmBytes, 0, pcmBytes.size)
    track.play()
  }

  /** Microphone audio as 16-bit mono PCM, for as long as it is collected. */
  @SuppressLint("MissingPermission")
  fun microphone(sampleRateHz: Int = 16_000): Flow<ByteArray> = flow {
    val size = AudioRecord.getMinBufferSize(sampleRateHz, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
      .coerceAtLeast(4_096)
    val recorder = AudioRecord(
      MediaRecorder.AudioSource.VOICE_COMMUNICATION, sampleRateHz, AudioFormat.CHANNEL_IN_MONO,
      AudioFormat.ENCODING_PCM_16BIT, size * 2,
    )
    try {
      check(recorder.state == AudioRecord.STATE_INITIALIZED) { "The microphone is not available" }
      recorder.startRecording()
      val chunk = ByteArray(sampleRateHz / 10 * 2)
      while (true) {
        val read = recorder.read(chunk, 0, chunk.size)
        check(read >= 0) { "The microphone stopped (error $read)" }
        if (read > 0) emit(chunk.copyOf(read))
      }
    } finally {
      recorder.release()
    }
  }.flowOn(Dispatchers.IO)

  fun stopPlayback() {
    pcmPlayer?.release()
    pcmPlayer = null
    activePlayer?.let { mp ->
      try { mp.stop() } catch (_: Throwable) {}
      try { mp.release() } catch (_: Throwable) {}
    }
    activePlayer = null
  }

  companion object {
    fun wrapPcm16AsWav(pcmData: ByteArray, sampleRateHz: Int = 16_000, channels: Int = 1): ByteArray {
      val bitsPerSample = 16
      val byteRate = sampleRateHz * channels * bitsPerSample / 8
      val blockAlign = channels * bitsPerSample / 8
      val totalDataLen = pcmData.size + 36
      val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray(Charsets.US_ASCII))
        putInt(totalDataLen)
        put("WAVE".toByteArray(Charsets.US_ASCII))
        put("fmt ".toByteArray(Charsets.US_ASCII))
        putInt(16)
        putShort(1)
        putShort(channels.toShort())
        putInt(sampleRateHz)
        putInt(byteRate)
        putShort(blockAlign.toShort())
        putShort(bitsPerSample.toShort())
        put("data".toByteArray(Charsets.US_ASCII))
        putInt(pcmData.size)
      }.array()
      return header + pcmData
    }
  }
}
