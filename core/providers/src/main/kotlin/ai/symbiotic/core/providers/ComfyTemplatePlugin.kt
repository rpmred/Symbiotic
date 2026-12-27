package ai.symbiotic.core.providers

import ai.symbiotic.core.contracts.MediaGraphCapability
import ai.symbiotic.core.contracts.ServiceNodeConfig
import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.ExecutionLocation
import ai.symbiotic.core.contracts.mesh.FailureCode
import ai.symbiotic.core.contracts.mesh.GenerateImage
import ai.symbiotic.core.contracts.mesh.GenerateImageInput
import ai.symbiotic.core.contracts.mesh.GenerateImageOutput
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
class ComfyTemplate(val id: String, private val graph: String, val parameters: Map<String, Parameter>) {
  sealed interface Parameter {
    val default: JsonPrimitive

    data class Number(val range: LongRange, val step: Long, override val default: JsonPrimitive) : Parameter

    data class Name(override val default: JsonPrimitive) : Parameter
  }

  val digest: Digest = Digest.ofParts(id, graph)

  /** Returns why [input] does not fit this template, or null. */
  fun problemWith(input: GenerateImageInput): String? {
    input.parameters.keys.firstOrNull { it !in parameters }?.let { return "Template $id has no parameter '$it'" }
    for ((name, value) in input.parameters) {
      val rule = parameters.getValue(name)
      if (rule is Parameter.Number) {
        val number = value.toLongOrNull() ?: return "$name must be a whole number"
        if (number !in rule.range || number % rule.step != 0L) {
          return "$name must be from ${rule.range.first} to ${rule.range.last} in steps of ${rule.step}"
        }
      } else if (value.isBlank()) {
        return "$name is empty"
      }
    }
    return null
  }

  fun fill(input: GenerateImageInput): String {
    val values = parameters.mapValues { (name, rule) ->
      val given = input.parameters[name] ?: return@mapValues rule.default
      if (rule is Parameter.Number) JsonPrimitive(given.toLong()) else JsonPrimitive(given)
    } + mapOf("prompt" to JsonPrimitive(input.prompt), "seed" to JsonPrimitive(input.seed))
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
  }
}

class ComfyTemplatePlugin(
  private val adapter: MediaGraphCapability,
  private val config: () -> ServiceNodeConfig,
  templates: List<ComfyTemplate> = listOf(ComfyTemplate.textToImage),
  private val pollMs: Long = 1_000,
) : RuntimePlugin {
  private val templates = templates.associateBy { it.id }

  override val pluginId = adapter.kind.id
  override val supportedOperations = setOf(GenerateImage.id)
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
      ): PluginResult<O> = cancellable(cancelSignal) { generate(input as GenerateImageInput, artifacts) } as PluginResult<O>
    }

  private suspend fun generate(input: GenerateImageInput, artifacts: ArtifactAccess): PluginResult<GenerateImageOutput> {
    val template = templates[input.templateId]
      ?: return invalid("Unknown template '${input.templateId}'. Known: ${templates.keys.joinToString()}")
    template.problemWith(input)?.let { return invalid(it) }
    val node = config()
    val job = adapter.submitWorkflow(node, template.fill(input), UUID.randomUUID().toString())
    try {
      while (true) {
        val output = adapter.fetchHistoryOutputs(node, job.promptId).firstOrNull()
        if (output != null) {
          val bytes = adapter.fetchAssetBytes(node, output)
          val mime = imageType(bytes) ?: return invalid("ComfyUI returned something that is not an image")
          return PluginResult.Completed(GenerateImageOutput(artifacts.write(mime, bytes), template.digest))
        }
        delay(pollMs)
      }
    } catch (e: CancellationException) {
      withContext(NonCancellable) { runCatching { adapter.interrupt(node) } }
      throw e
    }
  }

  private fun invalid(reason: String) = PluginResult.Failed(FailureCode.EXECUTION_FAILED, reason, transient = false)

  private fun imageType(bytes: ByteArray): String? = when {
    bytes.size > 8 && bytes[0] == 0x89.toByte() && String(bytes, 1, 3, Charsets.US_ASCII) == "PNG" -> "image/png"
    bytes.size > 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> "image/jpeg"
    bytes.size > 12 && String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP" -> "image/webp"
    else -> null
  }
}
