package ai.symbiotic.core.contracts.mesh

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A small greyscale frame, which is all that scene detection needs from a video. */
class LumaFrame(val width: Int, val height: Int, val luma: ByteArray) {
  init {
    require(width > 0 && height > 0 && luma.size == width * height) { "A ${width}x$height frame needs ${width * height} bytes" }
  }

  fun encode(): ByteArray = ByteBuffer.allocate(8 + luma.size).putInt(width).putInt(height).put(luma).array()

  companion object {
    const val MIME_TYPE = "image/x-symbiotic-luma8"

    fun decode(bytes: ByteArray): LumaFrame {
      val buffer = ByteBuffer.wrap(bytes)
      val width = buffer.getInt()
      val height = buffer.getInt()
      return LumaFrame(width, height, ByteArray(buffer.remaining()).also(buffer::get))
    }
  }
}

/** Mono 16-bit PCM in a WAV container. */
class WavAudio(val sampleRateHz: Int, val pcm16: ByteArray) {
  val durationMs: Long get() = pcm16.size / 2 * 1_000L / sampleRateHz

  fun encode(): ByteArray = ByteBuffer.allocate(HEADER + pcm16.size).order(ByteOrder.LITTLE_ENDIAN)
    .put("RIFF".encodeToByteArray()).putInt(HEADER - 8 + pcm16.size).put("WAVEfmt ".encodeToByteArray())
    .putInt(16).putShort(1).putShort(1).putInt(sampleRateHz).putInt(sampleRateHz * 2).putShort(2).putShort(16)
    .put("data".encodeToByteArray()).putInt(pcm16.size).put(pcm16).array()

  companion object {
    const val MIME_TYPE = "audio/wav"
    private const val HEADER = 44

    /** Reads 16-bit PCM WAV and mixes any channels down to one. Returns null for other encodings. */
    fun decode(bytes: ByteArray): WavAudio? {
      if (bytes.size < 12 || bytes.tag(0) != "RIFF" || bytes.tag(8) != "WAVE") return null
      val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
      var rate = 0
      var channels = 0
      var at = 12
      while (at + 8 <= bytes.size) {
        val size = buffer.getInt(at + 4)
        val body = at + 8
        when (bytes.tag(at)) {
          "fmt " -> {
            val format = buffer.getShort(body).toInt()
            channels = buffer.getShort(body + 2).toInt()
            rate = buffer.getInt(body + 4)
            // 0xFFFE is the extensible header that some encoders use for plain PCM.
            if ((format != 1 && format != -2) || buffer.getShort(body + 14).toInt() != 16) return null
          }
          "data" -> {
            if (rate <= 0 || channels <= 0) return null
            // Streaming encoders write a placeholder size, so trust the bytes that are there.
            val end = if (size < 0 || body + size > bytes.size) bytes.size else body + size
            return WavAudio(rate, mono(bytes.copyOfRange(body, end), channels))
          }
        }
        if (size < 0) return null
        at = body + size + (size and 1)
      }
      return null
    }

    private fun mono(pcm: ByteArray, channels: Int): ByteArray {
      if (channels == 1) return pcm.copyOf(pcm.size and 1.inv())
      val input = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
      val frames = input.remaining() / channels
      val output = ByteBuffer.allocate(frames * 2).order(ByteOrder.LITTLE_ENDIAN)
      repeat(frames) { f ->
        var sum = 0
        repeat(channels) { c -> sum += input.get(f * channels + c) }
        output.putShort((sum / channels).toShort())
      }
      return output.array()
    }

    private fun ByteArray.tag(at: Int) = String(this, at, 4, Charsets.US_ASCII)
  }
}

/** Converts interleaved PCM16 of any rate and channel count to mono at [targetRateHz], piece by piece. */
class MonoResampler(private val sourceRateHz: Int, private val channels: Int, private val targetRateHz: Int) {
  private var previous = 0f
  private var started = false
  private var framesRead = 0L
  private var framesWritten = 0L

  fun append(pcm: ShortArray): ByteArray {
    val frames = pcm.size / channels
    val output = ByteBuffer.allocate(((frames.toLong() * targetRateHz / sourceRateHz + 2) * 2).toInt()).order(ByteOrder.LITTLE_ENDIAN)
    repeat(frames) { f ->
      var sum = 0
      repeat(channels) { c -> sum += pcm[f * channels + c] }
      val current = sum.toFloat() / channels
      if (!started) {
        previous = current
        started = true
      }
      // Emit every output sample that falls between the previous input frame and this one.
      while (framesWritten * sourceRateHz <= framesRead * targetRateHz) {
        val position = framesWritten.toDouble() * sourceRateHz / targetRateHz - (framesRead - 1)
        output.putShort((previous + (current - previous) * position).toInt().toShort())
        framesWritten++
      }
      previous = current
      framesRead++
    }
    return output.array().copyOf(output.position())
  }
}
