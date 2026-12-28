package ai.symbiotic.adapter.xybrid

import ai.symbiotic.core.contracts.mesh.Synthesize
import ai.symbiotic.core.contracts.mesh.Transcribe
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Reads what a downloaded model does from its `model_metadata.json`. */
internal object XybridMetadata {
  fun operations(json: String): Set<String> {
    val root = try {
      Json.parseToJsonElement(json) as? JsonObject
    } catch (_: SerializationException) {
      null
    } ?: return emptySet()
    val task = root.objectAt("metadata").textAt("task")
    val steps = (root["postprocessing"] as? List<*>).orEmpty().mapNotNull { (it as? JsonObject).textAt("type") }
    val template = root.objectAt("execution_template").textAt("type")
    return when {
      // Xybrid's Android library is built without the runtime that these files need.
      template == "SafeTensors" -> emptySet()
      task in setOf("text-to-speech", "tts") || "TTSAudioEncode" in steps -> setOf(Synthesize.id)
      task in setOf("automatic-speech-recognition", "speech-recognition", "asr") -> setOf(Transcribe.id)
      steps.any { it == "CTCDecode" || it == "WhisperDecode" } -> setOf(Transcribe.id)
      // A GGML Whisper model returns text directly and lists no decoding step.
      template.contains("whisper", ignoreCase = true) -> setOf(Transcribe.id)
      else -> emptySet()
    }
  }

  private fun JsonObject?.objectAt(key: String) = this?.get(key) as? JsonObject

  private fun JsonObject?.textAt(key: String) = (this?.get(key) as? JsonPrimitive)?.content.orEmpty()
}
