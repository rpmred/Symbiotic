package ai.symbiotic.engine.media3

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/** Linear PCM16 gain processor shared identically by CompositionPlayer and Transformer. */
@OptIn(UnstableApi::class)
internal class GainAudioProcessor(
  private val gain: Float,
) : BaseAudioProcessor() {

  override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
    if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
      throw UnhandledAudioFormatException(inputAudioFormat)
    }
    return inputAudioFormat
  }

  override fun queueInput(inputBuffer: ByteBuffer) {
    val remaining = inputBuffer.remaining()
    if (remaining == 0) return
    val out = replaceOutputBuffer(remaining)
    if (gain == 1.0f) {
      out.put(inputBuffer)
    } else {
      while (inputBuffer.remaining() >= 2) {
        val sample = inputBuffer.short.toInt()
        val scaled = (sample * gain).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        out.putShort(scaled.toShort())
      }
    }
    out.flip()
  }
}
