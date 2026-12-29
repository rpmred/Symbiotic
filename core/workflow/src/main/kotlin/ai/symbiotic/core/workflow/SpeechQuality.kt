package ai.symbiotic.core.workflow

import ai.symbiotic.core.contracts.mesh.WavAudio
import kotlinx.serialization.Serializable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/** Measurements for a short English voice clip. The transcript should come from independent ASR. */
@Serializable
data class SpeechQuality(
  val durationMs: Long,
  val rms: Double,
  val fullScaleFraction: Double,
  val wordErrorRate: Double,
  val missingWords: List<String>,
)

fun measureSpeech(
  audio: WavAudio,
  script: String,
  transcript: String,
  requiredWords: List<String> = emptyList(),
): SpeechQuality {
  require(audio.sampleRateHz > 0 && audio.pcm16.isNotEmpty() && audio.pcm16.size % 2 == 0)
  val expected = words(script)
  val heard = words(transcript)
  require(expected.isNotEmpty())
  val missing = requiredWords.filter { word ->
    val key = words(word).single()
    key !in expected || key !in heard
  }

  val samples = ByteBuffer.wrap(audio.pcm16).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
  val count = samples.remaining()
  var energy = 0.0
  var fullScale = 0
  while (samples.hasRemaining()) {
    val sample = samples.get()
    if (sample == Short.MIN_VALUE || sample == Short.MAX_VALUE) fullScale++
    val amplitude = sample / 32768.0
    energy += amplitude * amplitude
  }
  return SpeechQuality(
    audio.durationMs, sqrt(energy / count), fullScale.toDouble() / count,
    edits(expected, heard).toDouble() / expected.size, missing,
  )
}

private val wordPattern = Regex("[a-z0-9]+")
private fun words(text: String) = wordPattern.findAll(text.lowercase().replace("’", "").replace("'", ""))
  .map { it.value }.toList()

// Levenshtein distance on words. Insertions can legitimately drive WER above 1.
private fun edits(expected: List<String>, heard: List<String>): Int {
  val row = IntArray(heard.size + 1) { it }
  for ((i, word) in expected.withIndex()) {
    var diagonal = row[0]
    row[0] = i + 1
    for ((j, actual) in heard.withIndex()) {
      val above = row[j + 1]
      row[j + 1] = if (word == actual) diagonal else 1 + minOf(diagonal, above, row[j])
      diagonal = above
    }
  }
  return row.last()
}
