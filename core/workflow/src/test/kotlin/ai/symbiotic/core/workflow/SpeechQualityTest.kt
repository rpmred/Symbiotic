package ai.symbiotic.core.workflow

import ai.symbiotic.core.contracts.mesh.WavAudio
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechQualityTest {
  private val silence = WavAudio(16_000, ByteArray(32_000))

  @Test fun matchingTextAloneDoesNotEstablishAudibility() {
    val result = measureSpeech(silence, "It’s open!", "it's OPEN.", listOf("open"))
    assertEquals(0.0, result.wordErrorRate, 0.0)
    assertTrue(result.missingWords.isEmpty())
    assertEquals(0.0, result.rms, 0.0)
    assertEquals(1_000L, result.durationMs)
  }

  @Test fun measuresBothRailsAndChecksWholeWordsAgainstBothTexts() {
    val audio = WavAudio(16_000, byteArrayOf(0, -128, -1, 127, 0, 0, 0, 0))
    val result = measureSpeech(audio, "The bridge opens now", "The bridges open now", listOf("bridge", "open"))
    assertEquals(0.5, result.fullScaleFraction, 0.0)
    assertEquals(0.7071, result.rms, 0.0001)
    assertEquals(0.5, result.wordErrorRate, 0.0)
    assertEquals(listOf("bridge", "open"), result.missingWords)
  }

  @Test fun countsDroppedAndInventedWords() {
    assertEquals(1.0, measureSpeech(silence, "All gone", "").wordErrorRate, 0.0)
    assertEquals(2.0, measureSpeech(silence, "yes", "yes no no").wordErrorRate, 0.0)
    assertEquals(0.25, measureSpeech(silence, "the old bridge opens", "the bridge opens").wordErrorRate, 0.0)
  }
}
