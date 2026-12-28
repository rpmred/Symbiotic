package ai.symbiotic.adapter.comfyui

import kotlinx.serialization.json.*
import kotlin.random.Random

/** Standard SD 1.x nodes. Video mode dissolves between two generated images. */
object PromptWorkflow {
  fun build(prompt: String, checkpoint: String, video: Boolean, seed: Long = Random.nextLong(1L shl 48)): String {
    require(prompt.isNotBlank() && checkpoint.isNotBlank())
    val inputs = mutableMapOf<String, JsonObject>()
    fun node(type: String, vararg fields: Pair<String, Any>): String {
      val id = (inputs.size + 1).toString()
      inputs[id] = buildJsonObject {
        put("class_type", type)
        putJsonObject("inputs") {
          fields.forEach { (key, value) ->
            when (value) {
              is JsonElement -> put(key, value)
              is Number -> put(key, value)
              is String -> put(key, value)
              else -> error("Invalid node input $key")
            }
          }
        }
      }
      return id
    }
    fun ref(id: String, slot: Int = 0) = buildJsonArray { add(id); add(slot) }
    val checkpointNode = node("CheckpointLoaderSimple", "ckpt_name" to checkpoint.trim())
    val positive = node("CLIPTextEncode", "clip" to ref(checkpointNode, 1), "text" to prompt.trim())
    val negative = node("CLIPTextEncode", "clip" to ref(checkpointNode, 1), "text" to "watermark, text, blurry")
    val latent = node("EmptyLatentImage", "width" to 384, "height" to 384, "batch_size" to if (video) 2 else 1)
    val sample = node("KSampler", "seed" to seed, "steps" to 16, "cfg" to 7, "sampler_name" to "euler",
      "scheduler" to "normal", "denoise" to 1, "model" to ref(checkpointNode),
      "positive" to ref(positive), "negative" to ref(negative), "latent_image" to ref(latent))
    val image = node("VAEDecode", "samples" to ref(sample), "vae" to ref(checkpointNode, 2))
    node("SaveImage", "images" to ref(image), "filename_prefix" to "Symbiotic_$seed")
    if (video) {
      fun frame(index: Int) = node("ImageFromBatch", "image" to ref(image), "batch_index" to index, "length" to 1)
      val first = frame(0)
      val last = frame(1)
      var frames = first
      for (i in 1..23) {
        val next = if (i == 23) last else node("ImageBlend", "image1" to ref(first), "image2" to ref(last),
          "blend_factor" to i / 23.0, "blend_mode" to "normal")
        frames = node("ImageBatch", "image1" to ref(frames), "image2" to ref(next))
      }
      val clip = node("CreateVideo", "images" to ref(frames), "fps" to 12)
      node("SaveVideo", "video" to ref(clip), "filename_prefix" to "Symbiotic_$seed",
        "format" to "auto", "format.codec" to "auto")
    }
    return JsonObject(inputs).toString()
  }
}
