package ai.symbiotic.adapter.opennotebook

import ai.symbiotic.core.contracts.KnowledgeCapability
import ai.symbiotic.core.contracts.KnowledgeSearchHit
import ai.symbiotic.core.contracts.NotebookSummary
import ai.symbiotic.core.contracts.ServiceHealth
import ai.symbiotic.core.contracts.ServiceKind
import ai.symbiotic.core.contracts.ServiceNodeConfig
import ai.symbiotic.core.contracts.ServiceReachability
import ai.symbiotic.core.contracts.SourceIngestRequest
import ai.symbiotic.core.contracts.SourceSummary
import ai.symbiotic.core.transport.EndpointUrls
import ai.symbiotic.core.transport.SymbioticJson
import ai.symbiotic.core.transport.measureLatencyMs
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.encodeURLParameter
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class OpenNotebookAdapter(
  private val httpClient: HttpClient,
) : KnowledgeCapability {

  override val kind: ServiceKind = ServiceKind.OPEN_NOTEBOOK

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
      val (latencyMs, healthResp) = measureLatencyMs {
        httpClient.get(EndpointUrls.joinPath(base, "/health")) {
          EndpointUrls.bearerHeaderOrNull(config.authToken)?.let { (k, v) -> header(k, v) }
        }
      }
      val status = healthResp.status.value
      if (!healthResp.status.isSuccess()) {
        return ServiceHealth(
          kind = kind,
          reachability = if (status == 401 || status == 403) ServiceReachability.AUTH_REQUIRED else ServiceReachability.UNREACHABLE,
          checkedAtEpochMs = System.currentTimeMillis(),
          latencyMs = latencyMs,
          httpStatus = status,
          errorDetail = "HTTP $status from /health",
        )
      }

      var version: String? = null
      val discovered = mutableListOf<String>()

      try {
        val cfgResp = httpClient.get(EndpointUrls.joinPath(base, "/api/config"))
        if (cfgResp.status.isSuccess()) {
          val obj = SymbioticJson.instance.parseToJsonElement(cfgResp.bodyAsText()).jsonObject
          version = obj["version"]?.jsonPrimitive?.contentOrNull
        }
      } catch (_: Throwable) {
        // Optional metadata route.
      }

      try {
        val capResp = httpClient.get(EndpointUrls.joinPath(base, "/api/capabilities")) {
          EndpointUrls.bearerHeaderOrNull(config.authToken)?.let { (k, v) -> header(k, v) }
        }
        if (capResp.status.value == 401 || capResp.status.value == 403) {
          return ServiceHealth(
            kind = kind,
            reachability = ServiceReachability.AUTH_REQUIRED,
            checkedAtEpochMs = System.currentTimeMillis(),
            latencyMs = latencyMs,
            httpStatus = capResp.status.value,
            version = version,
            errorDetail = "OPEN_NOTEBOOK_PASSWORD Bearer token required",
          )
        }
        if (capResp.status.isSuccess()) {
          val capObj = SymbioticJson.instance.parseToJsonElement(capResp.bodyAsText()).jsonObject
          if (capObj["docling_available"]?.jsonPrimitive?.booleanOrNull == true) discovered += "Docling"
          if (capObj["crawl4ai_available"]?.jsonPrimitive?.booleanOrNull == true) discovered += "Crawl4AI"
        }
      } catch (_: Throwable) {
        // Optional capabilities route.
      }

      ServiceHealth(
        kind = kind,
        reachability = ServiceReachability.ONLINE,
        checkedAtEpochMs = System.currentTimeMillis(),
        latencyMs = latencyMs,
        httpStatus = status,
        version = version,
        summary = buildString {
          append("Open Notebook ready")
          if (!version.isNullOrBlank()) append(" · v$version")
        },
        discoveredCapabilities = discovered,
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

  override suspend fun listNotebooks(config: ServiceNodeConfig): List<NotebookSummary> {
    val base = EndpointUrls.normalizeBaseUrl(config.baseUrl)
    require(base.isNotEmpty()) { "Open Notebook base URL is not configured" }
    val resp = httpClient.get(EndpointUrls.joinPath(base, "/api/notebooks")) {
      EndpointUrls.bearerHeaderOrNull(config.authToken)?.let { (k, v) -> header(k, v) }
    }
    val text = resp.bodyAsText()
    if (!resp.status.isSuccess()) {
      error("Open Notebook list failed (HTTP ${resp.status.value}): ${text.take(250)}")
    }
    val root = SymbioticJson.instance.parseToJsonElement(text)
    val array: JsonArray = when (root) {
      is JsonArray -> root
      is JsonObject -> root["notebooks"]?.jsonArray ?: root["items"]?.jsonArray ?: return emptyList()
      else -> return emptyList()
    }
    return array.mapNotNull { el ->
      val obj = el as? JsonObject ?: return@mapNotNull null
      val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
      NotebookSummary(
        id = id,
        name = obj["name"]?.jsonPrimitive?.contentOrNull ?: id,
        description = obj["description"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        archived = obj["archived"]?.jsonPrimitive?.booleanOrNull == true,
      )
    }
  }

  override suspend fun createNotebook(
    config: ServiceNodeConfig,
    name: String,
    description: String,
  ): NotebookSummary {
    val base = EndpointUrls.normalizeBaseUrl(config.baseUrl)
    require(base.isNotEmpty()) { "Open Notebook base URL is not configured" }
    require(name.isNotBlank()) { "Notebook name must not be blank" }
    val resp = httpClient.post(EndpointUrls.joinPath(base, "/api/notebooks")) {
      contentType(ContentType.Application.Json)
      EndpointUrls.bearerHeaderOrNull(config.authToken)?.let { (k, v) -> header(k, v) }
      setBody(CreateNotebookPayload(name = name.trim(), description = description.trim()))
    }
    val text = resp.bodyAsText()
    if (!resp.status.isSuccess()) {
      error("Create notebook failed (HTTP ${resp.status.value}): ${text.take(250)}")
    }
    val obj = SymbioticJson.instance.parseToJsonElement(text).jsonObject
    return NotebookSummary(
      id = obj["id"]?.jsonPrimitive?.contentOrNull ?: error("Missing notebook id in response"),
      name = obj["name"]?.jsonPrimitive?.contentOrNull ?: name.trim(),
      description = obj["description"]?.jsonPrimitive?.contentOrNull.orEmpty(),
      archived = obj["archived"]?.jsonPrimitive?.booleanOrNull == true,
    )
  }

  override suspend fun addSource(
    config: ServiceNodeConfig,
    request: SourceIngestRequest,
  ): SourceSummary {
    val base = EndpointUrls.normalizeBaseUrl(config.baseUrl)
    require(base.isNotEmpty()) { "Open Notebook base URL is not configured" }
    val resp = httpClient.post(EndpointUrls.joinPath(base, "/api/sources/json")) {
      contentType(ContentType.Application.Json)
      EndpointUrls.bearerHeaderOrNull(config.authToken)?.let { (k, v) -> header(k, v) }
      setBody(
        CreateSourcePayload(
          type = request.sourceType,
          title = request.title,
          content = request.content,
          notebooks = listOf(request.notebookId),
        ),
      )
    }
    val text = resp.bodyAsText()
    if (!resp.status.isSuccess()) {
      error("Add source failed (HTTP ${resp.status.value}): ${text.take(250)}")
    }
    val obj = SymbioticJson.instance.parseToJsonElement(text).jsonObject
    return SourceSummary(
      id = obj["id"]?.jsonPrimitive?.contentOrNull ?: error("Missing source ID"),
      title = obj["title"]?.jsonPrimitive?.contentOrNull ?: request.title,
      status = obj["status"]?.jsonPrimitive?.contentOrNull,
    )
  }

  override suspend fun search(
    config: ServiceNodeConfig,
    query: String,
    limit: Int,
  ): List<KnowledgeSearchHit> {
    val base = EndpointUrls.normalizeBaseUrl(config.baseUrl)
    require(base.isNotEmpty()) { "Open Notebook base URL is not configured" }
    require(query.isNotBlank()) { "Search query must not be blank" }
    val resp = httpClient.post(EndpointUrls.joinPath(base, "/api/search")) {
      contentType(ContentType.Application.Json)
      EndpointUrls.bearerHeaderOrNull(config.authToken)?.let { (k, v) -> header(k, v) }
      setBody(
        SearchPayload(
          query = query.trim(),
          type = "text",
          limit = limit,
          searchSources = true,
          searchNotes = true,
        ),
      )
    }
    val text = resp.bodyAsText()
    if (!resp.status.isSuccess()) {
      error("Open Notebook search failed (HTTP ${resp.status.value}): ${text.take(250)}")
    }
    val root = SymbioticJson.instance.parseToJsonElement(text)
    val results = when (root) {
      is JsonArray -> root
      is JsonObject -> root["results"]?.jsonArray ?: return emptyList()
      else -> return emptyList()
    }
    return results.mapNotNull { el ->
      val obj = el as? JsonObject ?: return@mapNotNull null
      val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: obj["parent_id"]?.jsonPrimitive?.contentOrNull ?: ""
      val title = obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
      val snippet = obj["matches"]?.let { m ->
        if (m is JsonArray) m.mapNotNull { it.jsonPrimitive.contentOrNull }.joinToString(" ")
        else m.jsonPrimitive.contentOrNull
      } ?: obj["content"]?.jsonPrimitive?.contentOrNull
        ?: obj["full_text"]?.jsonPrimitive?.contentOrNull
        ?: ""
      val score = obj["relevance"]?.jsonPrimitive?.doubleOrNull
        ?: obj["similarity"]?.jsonPrimitive?.doubleOrNull
        ?: obj["score"]?.jsonPrimitive?.doubleOrNull
      val summary = if (snippet.isBlank() && id.startsWith("source:") && id.matches(Regex("source:[A-Za-z0-9_-]+"))) {
        val detail = httpClient.get(EndpointUrls.joinPath(base, "/api/sources/${id.encodeURLParameter()}")) {
          EndpointUrls.bearerHeaderOrNull(config.authToken)?.let { (k, v) -> header(k, v) }
        }
        if (detail.status.isSuccess()) {
          SymbioticJson.instance.parseToJsonElement(detail.bodyAsText()).jsonObject["full_text"]
            ?.jsonPrimitive?.contentOrNull.orEmpty().take(500)
        } else ""
      } else snippet
      KnowledgeSearchHit(id = id, title = title, snippet = summary, score = score)
    }
  }
}

@Serializable
private data class CreateNotebookPayload(
  val name: String,
  val description: String,
)

@Serializable
private data class CreateSourcePayload(
  val type: String,
  val title: String,
  val content: String,
  val notebooks: List<String>,
)

@Serializable
private data class SearchPayload(
  val query: String,
  val type: String = "text",
  val limit: Int = 10,
  @SerialName("search_sources") val searchSources: Boolean = true,
  @SerialName("search_notes") val searchNotes: Boolean = true,
)
