package ai.symbiotic.core.providers

import ai.symbiotic.core.contracts.MediaGraphCapability
import ai.symbiotic.core.contracts.ServiceNodeConfig
import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.ExecutionLocation
import ai.symbiotic.core.contracts.mesh.FailureCode
import ai.symbiotic.core.contracts.mesh.GenerateImage
import ai.symbiotic.core.contracts.mesh.GenerateImageInput
import ai.symbiotic.core.contracts.mesh.GenerateImageOutput
import ai.symbiotic.core.contracts.mesh.GenerateVideo
import ai.symbiotic.core.contracts.mesh.GenerateVideoInput
import ai.symbiotic.core.contracts.mesh.GenerateVideoOutput
import ai.symbiotic.core.contracts.mesh.Operation
import ai.symbiotic.core.spi.ArtifactAccess
import ai.symbiotic.core.spi.CancelSignal
import ai.symbiotic.core.spi.LoadConfig
import ai.symbiotic.core.spi.LoadedModel
import ai.symbiotic.core.spi.PluginResult
import ai.symbiotic.core.spi.ProbeLevel
import ai.symbiotic.core.spi.RuntimePlugin
import ai.symbiotic.core.spi.VerifiedBundle
import ai.symbiotic.core.spi.write
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A reviewed ComfyUI graph with named holes. Symbiotic never accepts an arbitrary graph as an operation. */
class ComfyTemplate(
  val id: String,
  /** What the graph makes: [GenerateImage] or [GenerateVideo]. */
  val operationId: String,
  private val graph: String,
  val parameters: Map<String, Parameter>,
) {
  sealed interface Parameter {
    val default: JsonPrimitive

    data class Number(val range: LongRange, val step: Long, override val default: JsonPrimitive) : Parameter

    data class Name(override val default: JsonPrimitive) : Parameter
  }

  val digest: Digest = Digest.ofParts(id, graph)

  /** Returns why [given] does not fit this template, or null. */
  fun problemWith(given: Map<String, String>): String? {
    given.keys.firstOrNull { it !in parameters }?.let { return "Template $id has no parameter '$it'" }
    for ((name, value) in given) {
      val rule = parameters.getValue(name)
      if (rule is Parameter.Number) {
        val number = value.toLongOrNull() ?: return "$name must be a whole number"
        if (number !in rule.range || (number - rule.range.first) % rule.step != 0L) {
          return "$name must be from ${rule.range.first} to ${rule.range.last} in steps of ${rule.step}"
        }
      } else if (value.isBlank()) {
        return "$name is empty"
      }
    }
    return null
  }

  fun fill(prompt: String, seed: Long, given: Map<String, String>): String {
    val values = parameters.mapValues { (name, rule) ->
      val value = given[name] ?: return@mapValues rule.default
      if (rule is Parameter.Number) JsonPrimitive(value.toLong()) else JsonPrimitive(value)
    } + mapOf("prompt" to JsonPrimitive(prompt), "seed" to JsonPrimitive(seed))
    return substitute(Json.parseToJsonElement(graph), values).toString()
  }

  /** Replaces whole values in the parsed graph, so a prompt cannot add or change nodes. */
  private fun substitute(element: JsonElement, values: Map<String, JsonPrimitive>): JsonElement = when (element) {
    is JsonObject -> JsonObject(element.mapValues { substitute(it.value, values) })
    is JsonPrimitive ->
      if (element.isString && element.content.startsWith("$")) values.getValue(element.content.drop(1)) else element
    is kotlinx.serialization.json.JsonArray ->
      kotlinx.serialization.json.JsonArray(element.map { substitute(it, values) })
  }

  companion object {
    private fun size(default: Int) = Parameter.Number(256L..1024L, 8, JsonPrimitive(default))

    /** The stock text-to-image graph, using only nodes that ship with ComfyUI. */
    val textToImage = ComfyTemplate(
      id = "text-to-image",
      operationId = GenerateImage.id,
      graph = """{
        "1": {"class_type": "CheckpointLoaderSimple", "inputs": {"ckpt_name": "${'$'}checkpoint"}},
        "2": {"class_type": "CLIPTextEncode", "inputs": {"text": "${'$'}prompt", "clip": ["1", 1]}},
        "3": {"class_type": "CLIPTextEncode", "inputs": {"text": "", "clip": ["1", 1]}},
        "4": {"class_type": "EmptyLatentImage", "inputs": {"width": "${'$'}width", "height": "${'$'}height", "batch_size": 1}},
        "5": {"class_type": "KSampler", "inputs": {"model": ["1", 0], "positive": ["2", 0], "negative": ["3", 0],
          "latent_image": ["4", 0], "seed": "${'$'}seed", "steps": "${'$'}steps", "cfg": 7.0,
          "sampler_name": "euler", "scheduler": "normal", "denoise": 1.0}},
        "6": {"class_type": "VAEDecode", "inputs": {"samples": ["5", 0], "vae": ["1", 2]}},
        "7": {"class_type": "SaveImage", "inputs": {"images": ["6", 0], "filename_prefix": "symbiotic"}}
      }""",
      parameters = mapOf(
        "checkpoint" to Parameter.Name(JsonPrimitive("v1-5-pruned-emaonly-fp16.safetensors")),
        "width" to size(512),
        "height" to size(512),
        "steps" to Parameter.Number(1L..60L, 1, JsonPrimitive(20)),
      ),
    )

    private fun videoSize(default: Int) = Parameter.Number(256L..1280L, 16, JsonPrimitive(default))

    /** The stock Wan 2.1 text-to-video graph at 16 frames a second, using only nodes that ship with ComfyUI. */
    val textToVideo = ComfyTemplate(
      id = "text-to-video",
      operationId = GenerateVideo.id,
      graph = """{
        "1": {"class_type": "UNETLoader", "inputs": {"unet_name": "${'$'}model", "weight_dtype": "default"}},
        "2": {"class_type": "ModelSamplingSD3", "inputs": {"model": ["1", 0], "shift": 8.0}},
        "3": {"class_type": "CLIPLoader", "inputs": {"clip_name": "${'$'}text_encoder", "type": "wan", "device": "default"}},
        "4": {"class_type": "CLIPTextEncode", "inputs": {"text": "${'$'}prompt", "clip": ["3", 0]}},
        "5": {"class_type": "CLIPTextEncode", "inputs": {"text": "", "clip": ["3", 0]}},
        "6": {"class_type": "EmptyHunyuanLatentVideo", "inputs": {"width": "${'$'}width", "height": "${'$'}height",
          "length": "${'$'}frames", "batch_size": 1}},
        "7": {"class_type": "KSampler", "inputs": {"model": ["2", 0], "positive": ["4", 0], "negative": ["5", 0],
          "latent_image": ["6", 0], "seed": "${'$'}seed", "steps": "${'$'}steps", "cfg": 6.0,
          "sampler_name": "uni_pc", "scheduler": "simple", "denoise": 1.0}},
        "8": {"class_type": "VAELoader", "inputs": {"vae_name": "${'$'}vae"}},
        "9": {"class_type": "VAEDecode", "inputs": {"samples": ["7", 0], "vae": ["8", 0]}},
        "10": {"class_type": "CreateVideo", "inputs": {"images": ["9", 0], "fps": 16.0}},
        "11": {"class_type": "SaveVideo", "inputs": {"video": ["10", 0], "filename_prefix": "symbiotic",
          "format": "mp4", "codec": "h264"}}
      }""",
      parameters = mapOf(
        "model" to Parameter.Name(JsonPrimitive("wan2.1_t2v_1.3B_fp16.safetensors")),
        "text_encoder" to Parameter.Name(JsonPrimitive("umt5_xxl_fp8_e4m3fn_scaled.safetensors")),
        "vae" to Parameter.Name(JsonPrimitive("wan_2.1_vae.safetensors")),
        "width" to videoSize(832),
        "height" to videoSize(480),
        // The model packs four frames into one step of its latent, after the first frame.
        "frames" to Parameter.Number(1L..81L, 4, JsonPrimitive(33)),
        "steps" to Parameter.Number(1L..60L, 1, JsonPrimitive(30)),
      ),
    )
  }
}

class ComfyTemplatePlugin(
  private val adapter: MediaGraphCapability,
  private val config: () -> ServiceNodeConfig,
  templates: List<ComfyTemplate> = listOf(ComfyTemplate.textToImage, ComfyTemplate.textToVideo),
  private val pollMs: Long = 1_000,
) : RuntimePlugin {
  private val templates = templates.associateBy { it.id }

  override val pluginId = adapter.kind.id
  override val supportedOperations = setOf(GenerateImage.id, GenerateVideo.id)
  override val location = ExecutionLocation.CONFIGURED_SERVICE

  override suspend fun probe(bundle: VerifiedBundle, level: ProbeLevel) = adapter.verdict(config())

  override suspend fun load(bundle: VerifiedBundle, config: LoadConfig): LoadedModel =
    object : ServiceModel(bundle, "remote ComfyUI") {
      @Suppress("UNCHECKED_CAST")
      override suspend fun <I : Any, D : Any, O : Any> execute(
        operation: Operation<I, D, O>,
        input: I,
        artifacts: ArtifactAccess,
        emitDelta: suspend (D) -> Unit,
        cancelSignal: CancelSignal,
      ): PluginResult<O> = cancellable(cancelSignal) {
        when (input) {
          is GenerateImageInput ->
            generate(operation.id, input.templateId, input.prompt, input.seed, input.parameters, ::imageType) { mime, bytes, digest ->
              GenerateImageOutput(artifacts.write(mime, bytes), digest)
            }
          is GenerateVideoInput ->
            generate(operation.id, input.templateId, input.prompt, input.seed, input.parameters, ::videoType) { mime, bytes, digest ->
              GenerateVideoOutput(artifacts.write(mime, bytes), digest)
            }
          else -> invalid("ComfyUI does not provide ${operation.id}")
        }
      } as PluginResult<O>
    }

  private suspend fun <T : Any> generate(
    operationId: String,
    templateId: String,
    prompt: String,
    seed: Long,
    parameters: Map<String, String>,
    typeOf: (ByteArray) -> String?,
    output: suspend (mime: String, bytes: ByteArray, template: Digest) -> T,
  ): PluginResult<T> {
    val known = templates.values.filter { it.operationId == operationId }
    val template = known.firstOrNull { it.id == templateId }
      ?: return invalid("Unknown template '$templateId'. Known: ${known.joinToString { it.id }}")
    template.problemWith(parameters)?.let { return invalid(it) }
    val node = config()
    val job = adapter.submitWorkflow(node, template.fill(prompt, seed, parameters), UUID.randomUUID().toString())
    try {
      while (true) {
        val file = adapter.fetchHistoryOutputs(node, job.promptId).firstOrNull()
        if (file != null) {
          val bytes = adapter.fetchAssetBytes(node, file)
          val mime = typeOf(bytes) ?: return invalid("ComfyUI returned a file that does not fit template ${template.id}")
          return PluginResult.Completed(output(mime, bytes, template.digest))
        }
        delay(pollMs)
      }
    } catch (e: CancellationException) {
      withContext(NonCancellable) { runCatching { adapter.interrupt(node) } }
      throw e
    }
  }

  private fun invalid(reason: String) = PluginResult.Failed(FailureCode.EXECUTION_FAILED, reason, transient = false)

  private fun videoType(bytes: ByteArray): String? = when {
    bytes.size > 12 && String(bytes, 4, 4, Charsets.US_ASCII) == "ftyp" -> "video/mp4"
    bytes.size > 4 && bytes.take(4) == listOf(0x1A, 0x45, 0xDF, 0xA3).map { it.toByte() } -> "video/webm"
    else -> null
  }

  private fun imageType(bytes: ByteArray): String? = when {
    bytes.size > 8 && bytes[0] == 0x89.toByte() && String(bytes, 1, 3, Charsets.US_ASCII) == "PNG" -> "image/png"
    bytes.size > 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> "image/jpeg"
    bytes.size > 12 && String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP" -> "image/webp"
    else -> null
  }
}
