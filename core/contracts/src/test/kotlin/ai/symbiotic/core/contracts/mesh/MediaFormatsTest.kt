package ai.symbiotic.core.contracts.mesh

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaFormatsTest {
  @Test
  fun resamplingKeepsTheToneAndDoesNotDependOnBlockSize() {
    for ((rate, channels) in listOf(48_000 to 2, 44_100 to 1, 16_000 to 1, 8_000 to 2)) {
      fun tone(at: Double) = 10_000 * sin(2 * PI * 440 * at)
      val source = ShortArray(rate * channels) { i -> tone((i / channels).toDouble() / rate).toInt().toShort() }
      val whole = MonoResampler(rate, channels, 16_000).append(source)
      val piecewise = MonoResampler(rate, channels, 16_000).let { r ->
        source.toList().chunked(channels * 777).map { r.append(it.toShortArray()) }.reduce(ByteArray::plus)
      }
      assertTrue(whole.contentEquals(piecewise))
      assertTrue(abs(whole.size / 2 - 16_000) <= 2)
      val samples = ByteBuffer.wrap(whole).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
      for (i in 0 until samples.limit() - 2) assertEquals(tone(i / 16_000.0), samples.get(i).toDouble(), 450.0)
    }
  }

  @Test
  fun wavSurvivesARoundTrip() {
    val pcm = ByteArray(3_200) { it.toByte() }
    val decoded = WavAudio.decode(WavAudio(16_000, pcm).encode())!!
    assertTrue(decoded.pcm16.contentEquals(pcm))
    assertEquals(100, decoded.durationMs)
    assertEquals(null, WavAudio.decode("not audio at all".encodeToByteArray()))
  }
}
