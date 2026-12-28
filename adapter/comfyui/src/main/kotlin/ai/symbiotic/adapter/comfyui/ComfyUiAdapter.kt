package ai.symbiotic.adapter.comfyui

import ai.symbiotic.core.contracts.MediaGraphCapability
import ai.symbiotic.core.contracts.MediaGraphEvent
import ai.symbiotic.core.contracts.MediaJobSubmission
import ai.symbiotic.core.contracts.MediaOutputRef
import ai.symbiotic.core.contracts.MediaQueueStatus
import ai.symbiotic.core.contracts.ServiceHealth
import ai.symbiotic.core.contracts.ServiceKind
import ai.symbiotic.core.contracts.ServiceNodeConfig
import ai.symbiotic.core.contracts.ServiceReachability
import ai.symbiotic.core.transport.EndpointUrls
import ai.symbiotic.core.transport.SymbioticJson
import ai.symbiotic.core.transport.measureLatencyMs
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.forms.formData
import io.ktor.client.request.forms.submitFormWithBinaryData
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.http.isSuccess
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

class ComfyUiAdapter(
  private val httpClient: HttpClient,
) : MediaGraphCapability {

  override val kind: ServiceKind = ServiceKind.COMFY_UI

  override suspend fun probe(config: ServiceNodeConfig): ServiceHealth {
    val base = EndpointUrls.normalizeBaseUrl(config.baseUrl)
    if (base.isEmpty()) {
      return ServiceHealth(
        kind = kind,
        reachability = ServiceReachability.UNREACHABLE,
        checkedAtEpochMs = System.currentTimeMillis(),
        errorDetail = "Base URL is empty",
      )
    }

    return runCatching {
      val (latencyMs, resp) = measureLatencyMs {
        httpClient.get(EndpointUrls.joinPath(base, "/api/system_stats")) {
          EndpointUrls.bearerHeaderOrNull(config.authToken)?.let { (k, v) -> header(k, v) }
        }
      }
      val status = resp.status.value
      val body = resp.bodyAsText()
      if (!resp.status.isSuccess()) {
        return ServiceHealth(
          kind = kind,
          reachability = if (status == 401 || status == 403) ServiceReachability.AUTH_REQUIRED else ServiceReachability.UNREACHABLE,
          checkedAtEpochMs = System.currentTimeMillis(),
          latencyMs = latencyMs,
          httpStatus = status,
          errorDetail = "HTTP $status from /system_stats",
        )
      }

      val obj = runCatching { SymbioticJson.instance.parseToJsonElement(body).jsonObject }.getOrNull()
      val systemObj = obj?.get("system")?.jsonObject
      val version = systemObj?.get("comfyui_version")?.jsonPrimitive?.contentOrNull
      val firstDevice = obj?.get("devices")?.jsonArray?.firstOrNull()?.jsonObject
      val deviceName = firstDevice?.get("name")?.jsonPrimitive?.contentOrNull
      val vramTotalGb = firstDevice?.get("vram_total")?.jsonPrimitive?.longOrNull?.let { it / (1024.0 * 1024.0 * 1024.0) }
      val accel = buildString {
        if (!deviceName.isNullOrBlank()) append(deviceName)
        if (vramTotalGb != null && vramTotalGb > 0.0) {
          if (isNotEmpty()) append(" · ")
          append(String.format("%.1f GB VRAM", vramTotalGb))
        }
      }.ifBlank { null }

      val queue = runCatching { queueStatus(config) }.getOrNull()
      val caps = mutableListOf("REST /prompt", "WS /ws")
      if (queue != null) {
        caps += "Queue: ${queue.runningCount} running, ${queue.pendingCount} pending"
      }

      ServiceHealth(
        kind = kind,
        reachability = ServiceReachability.ONLINE,
        checkedAtEpochMs = System.currentTimeMillis(),
        latencyMs = latencyMs,
        httpStatus = status,
        version = version,
        accelerator = accel,
        summary = buildString {
          append("ComfyUI ready")
          if (!version.isNullOrBlank()) append(" · v$version")
        },
        discoveredCapabilities = caps,
      )
    }.getOrElse { err ->
      ServiceHealth(
        kind = kind,
        reachability = ServiceReachability.UNREACHABLE,
        checkedAtEpochMs = System.currentTimeMillis(),
        errorDetail = err.message ?: err::class.simpleName,
      )
    }
  }

  override suspend fun queueStatus(config: ServiceNodeConfig): MediaQueueStatus {
    val base = EndpointUrls.normalizeBaseUrl(config.baseUrl)
    require(base.isNotEmpty()) { "ComfyUI base URL is not configured" }
    val resp = httpClient.get(EndpointUrls.joinPath(base, "/api/queue")) {
      EndpointUrls.bearerHeaderOrNull(config.authToken)?.let { (k, v) -> header(k, v) }
    }
    if (!resp.status.isSuccess()) {
      error("ComfyUI /queue failed (HTTP ${resp.status.value})")
    }
    val obj = SymbioticJson.instance.parseToJsonElement(resp.bodyAsText()).jsonObject
    val running = obj["queue_running"]?.jsonArray?.size ?: 0
    val pending = obj["queue_pending"]?.jsonArray?.size ?: 0
    return MediaQueueStatus(runningCount = running, pendingCount = pending)
  }

  override suspend fun submitWorkflow(
    config: ServiceNodeConfig,
    workflowJson: String,
    clientId: String,
  ): MediaJobSubmission {
    val base = EndpointUrls.normalizeBaseUrl(config.baseUrl)
    require(base.isNotEmpty()) { "ComfyUI base URL is not configured" }
    val graphElement = SymbioticJson.instance.parseToJsonElement(workflowJson)
    require(graphElement is JsonObject) { "ComfyUI API workflow must be a JSON object mapping node IDs to node specs" }

    val requestBody = buildJsonObject {
      put("prompt", graphElement)
      put("client_id", clientId)
    }

    val resp = httpClient.post(EndpointUrls.joinPath(base, "/api/prompt")) {
      contentType(ContentType.Application.Json)
      EndpointUrls.bearerHeaderOrNull(config.authToken)?.let { (k, v) -> header(k, v) }
      setBody(requestBody.toString())
    }
    val text = resp.bodyAsText()
    if (!resp.status.isSuccess()) {
      error("ComfyUI /prompt failed (HTTP ${resp.status.value}): ${text.take(300)}")
    }
    val obj = SymbioticJson.instance.parseToJsonElement(text).jsonObject
    val promptId = obj["prompt_id"]?.jsonPrimitive?.contentOrNull
      ?: error("ComfyUI /prompt response missing prompt_id: ${text.take(200)}")
    val number = obj["number"]?.jsonPrimitive?.intOrNull
    return MediaJobSubmission(promptId = promptId, queuePosition = number)
  }

  override suspend fun fetchHistoryOutputs(
    config: ServiceNodeConfig,
    promptId: String,
  ): List<MediaOutputRef> {
    val base = EndpointUrls.normalizeBaseUrl(config.baseUrl)
    require(base.isNotEmpty()) { "ComfyUI base URL is not configured" }
    val resp = httpClient.get(EndpointUrls.joinPath(base, "/api/history/${promptId.encodeURLParameter()}")) {
      EndpointUrls.bearerHeaderOrNull(config.authToken)?.let { (k, v) -> header(k, v) }
    }
    if (!resp.status.isSuccess()) {
      error("ComfyUI /history failed (HTTP ${resp.status.value})")
    }
    val root = SymbioticJson.instance.parseToJsonElement(resp.bodyAsText()).jsonObject
    val entry = root[promptId]?.jsonObject ?: return emptyList()
    val status = entry["status"] as? JsonObject
    if (status?.get("status_str")?.jsonPrimitive?.contentOrNull == "error") {
      error("ComfyUI could not run the workflow: ${executionError(status) ?: "no reason given"}")
    }
    val outputs = entry["outputs"]?.jsonObject ?: return emptyList()
    val refs = mutableListOf<MediaOutputRef>()
    outputs.values.forEach { nodeOut ->
      val nodeObj = nodeOut as? JsonObject ?: return@forEach
      listOf("images", "gifs", "videos").forEach { key ->
        nodeObj[key]?.jsonArray?.forEach { fileEl ->
          val fObj = fileEl as? JsonObject ?: return@forEach
          val filename = fObj["filename"]?.jsonPrimitive?.contentOrNull ?: return@forEach
          val subfolder = fObj["subfolder"]?.jsonPrimitive?.contentOrNull.orEmpty()
          val type = fObj["type"]?.jsonPrimitive?.contentOrNull ?: "output"
          refs += MediaOutputRef(
            filename = filename,
            subfolder = subfolder,
            type = type,
            viewUrl = buildViewUrl(base, filename, subfolder, type),
          )
        }
      }
    }
    return refs
  }

  /** Reads the reason from the `execution_error` entry of the message list. */
  private fun executionError(status: JsonObject): String? = (status["messages"] as? JsonArray).orEmpty()
    .mapNotNull { it as? JsonArray }
    .firstOrNull { (it.firstOrNull() as? JsonPrimitive)?.contentOrNull == "execution_error" }
    ?.let { it.getOrNull(1) as? JsonObject }
    ?.get("exception_message")?.jsonPrimitive?.contentOrNull?.trim()?.take(300)

  override suspend fun fetchAssetBytes(config: ServiceNodeConfig, ref: MediaOutputRef): ByteArray {
    val endpoint = buildViewUrl(EndpointUrls.normalizeBaseUrl(config.baseUrl), ref.filename, ref.subfolder, ref.type)
    val resp = httpClient.get(endpoint) {
      EndpointUrls.bearerHeaderOrNull(config.authToken)?.let { (k, v) -> header(k, v) }
    }
    if (!resp.status.isSuccess()) {
      error("ComfyUI /view download failed (HTTP ${resp.status.value})")
    }
    return resp.bodyAsBytes()
  }

  override suspend fun uploadImage(
    config: ServiceNodeConfig,
    bytes: ByteArray,
    filename: String,
  ): MediaOutputRef {
    val base = EndpointUrls.normalizeBaseUrl(config.baseUrl)
    require(base.isNotEmpty()) { "ComfyUI base URL is not configured" }
    val resp = httpClient.submitFormWithBinaryData(
      url = EndpointUrls.joinPath(base, "/api/upload/image"),
      formData = formData {
        append(
          key = "image",
          value = bytes,
          headers = Headers.build {
            append(HttpHeaders.ContentType, "image/png")
            append(HttpHeaders.ContentDisposition, "filename=\"$filename\"")
          },
        )
        append("overwrite", "true")
      },
    ) {
      EndpointUrls.bearerHeaderOrNull(config.authToken)?.let { (k, v) -> header(k, v) }
    }
    val text = resp.bodyAsText()
    if (!resp.status.isSuccess()) {
      error("ComfyUI /upload/image failed (HTTP ${resp.status.value}): ${text.take(250)}")
    }
    val obj = SymbioticJson.instance.parseToJsonElement(text).jsonObject
    val savedName = obj["name"]?.jsonPrimitive?.contentOrNull ?: filename
    val subfolder = obj["subfolder"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: "input"
    return MediaOutputRef(
      filename = savedName,
      subfolder = subfolder,
      type = type,
      viewUrl = buildViewUrl(base, savedName, subfolder, type),
    )
  }

  override suspend fun interrupt(config: ServiceNodeConfig) {
    val base = EndpointUrls.normalizeBaseUrl(config.baseUrl)
    require(base.isNotEmpty()) { "ComfyUI base URL is not configured" }
    val resp = httpClient.post(EndpointUrls.joinPath(base, "/api/interrupt")) {
      EndpointUrls.bearerHeaderOrNull(config.authToken)?.let { (k, v) -> header(k, v) }
    }
    if (!resp.status.isSuccess()) {
      error("ComfyUI /interrupt failed (HTTP ${resp.status.value})")
    }
  }

  override fun observeEvents(config: ServiceNodeConfig, clientId: String): Flow<MediaGraphEvent> = flow {
    val wsUrl = EndpointUrls.toWebSocketUrl(config.baseUrl, "/ws?clientId=${clientId.encodeURLParameter()}")
    httpClient.webSocket(urlString = wsUrl) {
      for (frame in incoming) {
        if (frame is Frame.Text) {
          val raw = frame.readText()
          val parsed = parseWsMessage(raw)
          if (parsed != null) emit(parsed)
        }
      }
    }
  }

  private fun parseWsMessage(raw: String): MediaGraphEvent? {
    val obj = runCatching { SymbioticJson.instance.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
    val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: return null
    val data = obj["data"] as? JsonObject
    return when (type) {
      "status" -> {
        val remaining = data?.get("status")?.jsonObject
          ?.get("exec_info")?.jsonObject
          ?.get("queue_remaining")?.jsonPrimitive?.intOrNull ?: 0
        MediaGraphEvent.QueueRemaining(remaining)
      }
      "executing" -> {
        val promptId = data?.get("prompt_id")?.jsonPrimitive?.contentOrNull
        val node = (data?.get("node") as? JsonPrimitive)?.contentOrNull
        if (node == null && promptId != null) {
          MediaGraphEvent.Completed(promptId)
        } else {
          MediaGraphEvent.NodeExecuting(promptId = promptId, nodeId = node)
        }
      }
      "progress" -> {
        val promptId = data?.get("prompt_id")?.jsonPrimitive?.contentOrNull
        val value = data?.get("value")?.jsonPrimitive?.intOrNull ?: 0
        val max = data?.get("max")?.jsonPrimitive?.intOrNull ?: 0
        MediaGraphEvent.SamplingProgress(promptId = promptId, value = value, max = max)
      }
      else -> MediaGraphEvent.RawEvent(type = type, payload = raw)
    }
  }

  private fun buildViewUrl(base: String, filename: String, subfolder: String, type: String): String =
    buildString {
      append(EndpointUrls.joinPath(base, "/api/view"))
      append("?filename=").append(filename.encodeURLParameter())
      if (subfolder.isNotEmpty()) append("&subfolder=").append(subfolder.encodeURLParameter())
      append("&type=").append(type.encodeURLParameter())
    }
}

suspend fun MediaGraphCapability.awaitOutputs(
  config: ServiceNodeConfig,
  promptId: String,
  timeoutMs: Long = 900_000,
): List<MediaOutputRef> = kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
  var outputs = fetchHistoryOutputs(config, promptId)
  while (outputs.isEmpty()) {
    kotlinx.coroutines.delay(1500)
    outputs = fetchHistoryOutputs(config, promptId)
  }
  outputs
} ?: error("No saved outputs yet. Reload the job history or check the workflow's save nodes.")
