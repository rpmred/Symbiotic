package ai.symbiotic.tools.macpeer

import ai.symbiotic.core.contracts.mesh.CancelDisposition
import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.FailureCode
import ai.symbiotic.core.contracts.mesh.FinishReason
import ai.symbiotic.core.contracts.mesh.GenerateText
import ai.symbiotic.core.contracts.mesh.GenerateTextInput
import ai.symbiotic.core.contracts.mesh.GenerateTextOutput
import ai.symbiotic.core.contracts.mesh.JsonSchemas
import ai.symbiotic.core.contracts.mesh.Operation
import ai.symbiotic.core.spi.ArtifactAccess
import ai.symbiotic.core.spi.BundleOrigin
import ai.symbiotic.core.spi.CancelSignal
import ai.symbiotic.core.spi.InventorySource
import ai.symbiotic.core.spi.LoadConfig
import ai.symbiotic.core.spi.LoadedModel
import ai.symbiotic.core.spi.PluginResult
import ai.symbiotic.core.spi.ProbeLevel
import ai.symbiotic.core.spi.ProbeVerdict
import ai.symbiotic.core.spi.RuntimePlugin
import ai.symbiotic.core.spi.VerifiedBundle
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Text generation through a loopback server on this Mac. The operator must serve local weights.
 */
class LocalServerPlugin(
  private val baseUrl: HttpUrl,
  modelName: String,
  /** SHA-256 of the weights the server was started with. */
  modelDigest: Digest,
  private val servedModelId: String? = null,
) : RuntimePlugin, InventorySource {
  init {
    require(baseUrl.host in setOf("127.0.0.1", "localhost", "::1")) { "The model server must run on this machine" }
  }

  private val http = OkHttpClient.Builder().readTimeout(10, TimeUnit.MINUTES).followRedirects(false).build()

  override val pluginId = "local-server"
  override val sourceId = "local-server"
  override val supportedOperations = setOf(GenerateText.id)

  val bundle = VerifiedBundle(
    digest = modelDigest,
    displayName = servedModelId ?: modelName,
    origin = BundleOrigin.REMOTE,
    pluginIds = setOf(pluginId),
    operations = supportedOperations,
    footprintBytes = 0,
    diskBytes = 0,
  )

  override suspend fun bundles() = listOf(bundle)

  override suspend fun probe(bundle: VerifiedBundle, level: ProbeLevel): ProbeVerdict = withContext(Dispatchers.IO) {
    try {
      http.newCall(Request.Builder().url(baseUrl.resolve("/v1/models")!!).build()).execute().use {
        if (!it.isSuccessful) return@use ProbeVerdict.Fail("The model server answered HTTP ${it.code}")
        if (servedModelId != null) {
          val body = it.body.string()
          val models = runCatching { Json.parseToJsonElement(body).jsonObject["data"]?.jsonArray }.getOrNull()
          if (models.orEmpty().none { entry -> (entry as? JsonObject)?.get("id") == JsonPrimitive(servedModelId) }) {
            return@use ProbeVerdict.Fail("The server does not list $servedModelId")
          }
        }
        ProbeVerdict.Pass
      }
    } catch (e: IOException) {
      ProbeVerdict.Fail("The model server is not running: ${e.message}")
    }
  }

  override suspend fun load(bundle: VerifiedBundle, config: LoadConfig): LoadedModel = object : LoadedModel {
    override val bundleDigest = bundle.digest
    override val actualBackend = "local model server"
    override val estimatedFootprintBytes = 0L

    override suspend fun unload() = Unit

    @Suppress("UNCHECKED_CAST")
    override suspend fun <I : Any, D : Any, O : Any> execute(
      operation: Operation<I, D, O>,
      input: I,
      artifacts: ArtifactAccess,
      emitDelta: suspend (D) -> Unit,
      cancelSignal: CancelSignal,
    ): PluginResult<O> = generate(input as GenerateTextInput, { emitDelta(it as D) }, cancelSignal) as PluginResult<O>
  }

  private suspend fun generate(
    input: GenerateTextInput,
    emit: suspend (String) -> Unit,
    signal: CancelSignal,
  ): PluginResult<GenerateTextOutput> = withContext(Dispatchers.IO) {
    val body = requestBody(input).toString().toRequestBody("application/json".toMediaType())
    val call = http.newCall(Request.Builder().url(baseUrl.resolve("/v1/chat/completions")!!).post(body).build())
    try {
      signal.onCancel { call.cancel() }.use {
        call.execute().use { response ->
          if (!response.isSuccessful) {
            val transient = response.code >= 500
            return@withContext PluginResult.Failed(FailureCode.EXECUTION_FAILED, "The model server answered HTTP ${response.code}", transient)
          }
          val text = StringBuilder()
          var finish: String? = null
          val source = response.body.source()
          while (true) {
            val line = source.readUtf8Line() ?: break
            val data = line.removePrefix("data:").trim()
            if (!line.startsWith("data:") || data == "[DONE]") continue
            val choice = Json.parseToJsonElement(data).jsonObject["choices"]?.jsonArray?.firstOrNull()?.jsonObject ?: continue
            ((choice["delta"] as? JsonObject)?.get("content") as? JsonPrimitive)?.contentOrNull?.let {
              text.append(it)
              emit(it)
            }
            (choice["finish_reason"] as? JsonPrimitive)?.contentOrNull?.let { finish = it }
          }
          // A stream that just stops is a crash, not a short answer.
          if (finish == null) throw IOException("The model server stopped before it finished")
          val clean = JsonSchemas.stripReasoning(text.toString()).trim()
          PluginResult.Completed(
            GenerateTextOutput(
              clean,
              structured = input.schema?.let { JsonSchemas.parseModelOutput(clean) },
              finishReason = if (finish == "length") FinishReason.LENGTH else FinishReason.STOP,
            ),
          )
        }
      }
    } catch (e: IOException) {
      if (signal.isCancelled) {
        PluginResult.Cancelled(CancelDisposition.STOPPED_CLEANLY)
      } else {
        PluginResult.Failed(FailureCode.EXECUTION_FAILED, e.message ?: "The model server failed", transient = true)
      }
    }
  }

  private fun requestBody(input: GenerateTextInput) = buildJsonObject {
    put("model", bundle.displayName)
    put("stream", true)
    put("max_tokens", input.maxOutputTokens)
    put("temperature", input.sampling.temperature)
    put("top_p", input.sampling.topP)
    put("seed", input.sampling.seed)
    putJsonArray("messages") {
      input.messages.forEach {
        addJsonObject {
          put("role", it.role.name.lowercase())
          put("content", it.text)
        }
      }
    }
    input.schema?.let { schema ->
      putJsonObject("response_format") {
        put("type", "json_schema")
        putJsonObject("json_schema") {
          put("name", "output")
          put("strict", true)
          put("schema", schema)
        }
      }
    }
  }
}
