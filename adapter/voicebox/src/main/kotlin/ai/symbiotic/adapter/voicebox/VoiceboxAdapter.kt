package ai.symbiotic.adapter.voicebox

import ai.symbiotic.core.contracts.AudioPayload
import ai.symbiotic.core.contracts.ServiceHealth
import ai.symbiotic.core.contracts.ServiceKind
import ai.symbiotic.core.contracts.ServiceNodeConfig
import ai.symbiotic.core.contracts.ServiceReachability
import ai.symbiotic.core.contracts.SpeechRecognitionCapability
import ai.symbiotic.core.contracts.SpeechSynthesisCapability
import ai.symbiotic.core.contracts.SpeechSynthesisRequest
import ai.symbiotic.core.contracts.TranscriptResult
import ai.symbiotic.core.contracts.TranscriptSegment
import ai.symbiotic.core.contracts.VoiceDescriptor
import ai.symbiotic.core.transport.EndpointUrls
import ai.symbiotic.core.transport.SymbioticJson
import ai.symbiotic.core.transport.measureLatencyMs
import io.ktor.client.HttpClient
import io.ktor.client.call.body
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
import io.ktor.http.isSuccess
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class VoiceboxAdapter(
  private val httpClient: HttpClient,
) : SpeechSynthesisCapability, SpeechRecognitionCapability {

  override val kind: ServiceKind = ServiceKind.VOICEBOX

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
      val (latencyMs, response) = measureLatencyMs {
        httpClient.get(EndpointUrls.joinPath(base, "/health")) {
          EndpointUrls.bearerHeaderOrNull(config.authToken)?.let { (k, v) -> header(k, v) }
        }
      }
      val status = response.status.value
      val bodyText = response.bodyAsText()
      if (!response.status.isSuccess()) {
        return ServiceHealth(
          kind = kind,
          reachability = if (status == 401 || status == 403) ServiceReachability.AUTH_REQUIRED else ServiceReachability.UNREACHABLE,
          checkedAtEpochMs = System.currentTimeMillis(),
          latencyMs = latencyMs,
          httpStatus = status,
          errorDetail = "HTTP $status from /health: ${bodyText.take(200)}",
        )
      }

      val obj = runCatching { SymbioticJson.instance.parseToJsonElement(bodyText).jsonObject }.getOrNull()
      val gpuType = obj?.get("gpu_type")?.jsonPrimitive?.contentOrNull
      val backendType = obj?.get("backend_type")?.jsonPrimitive?.contentOrNull
      val modelLoaded = obj?.get("model_loaded")?.jsonPrimitive?.booleanOrNull == true
      val modelSize = obj?.get("model_size")?.jsonPrimitive?.contentOrNull

      val capabilities = mutableListOf<String>()
      try {
        val wkResp = httpClient.get(EndpointUrls.joinPath(base, "/.well-known/voicebox"))
        if (wkResp.status.isSuccess()) {
          val wkJson = SymbioticJson.instance.parseToJsonElement(wkResp.bodyAsText()).jsonObject
          if (wkJson["openai"] != null || wkJson["routes"] != null) capabilities += "OpenAI /v1 audio"
          if (wkJson["mcp"] != null) capabilities += "MCP server"
        }
      } catch (_: Throwable) {
        // Optional discovery route may not exist on older Voicebox builds.
      }
      if (modelLoaded) {
        capabilities += "Model loaded${modelSize?.let { " ($it)" } ?: ""}"
      }

      val accelLabel = gpuType ?: backendType
      ServiceHealth(
        kind = kind,
        reachability = ServiceReachability.ONLINE,
        checkedAtEpochMs = System.currentTimeMillis(),
        latencyMs = latencyMs,
        httpStatus = status,
        accelerator = accelLabel,
        summary = buildString {
          append("Voicebox ready")
          if (!accelLabel.isNullOrBlank()) append(" · $accelLabel")
        },
        discoveredCapabilities = capabilities,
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

  override suspend fun listVoices(config: ServiceNodeConfig): List<VoiceDescriptor> {
    val base = EndpointUrls.normalizeBaseUrl(config.baseUrl)
    require(base.isNotEmpty()) { "Voicebox base URL is not configured" }

    // Prefer 0.7+ OpenAI-compatible GET /v1/audio/voices; fallback to native GET /profiles.
    val voicesResp = httpClient.get(EndpointUrls.joinPath(base, "/v1/audio/voices")) {
      EndpointUrls.bearerHeaderOrNull(config.authToken)?.let { (k, v) -> header(k, v) }
    }
    if (voicesResp.status.isSuccess()) {
      val parsed = parseVoicesPayload(voicesResp.bodyAsText())
      if (parsed.isNotEmpty()) return parsed
    }

    val profilesResp = httpClient.get(EndpointUrls.joinPath(base, "/profiles")) {
      EndpointUrls.bearerHeaderOrNull(config.authToken)?.let { (k, v) -> header(k, v) }
    }
    if (!profilesResp.status.isSuccess()) {
      error("Voicebox voice list failed: HTTP ${profilesResp.status.value}")
    }
    return parseVoicesPayload(profilesResp.bodyAsText())
  }

  override suspend fun synthesize(
    config: ServiceNodeConfig,
    request: SpeechSynthesisRequest,
  ): AudioPayload {
    val base = EndpointUrls.normalizeBaseUrl(config.baseUrl)
    require(base.isNotEmpty()) { "Voicebox base URL is not configured" }
    require(request.text.isNotBlank()) { "Speech text must not be blank" }

    val payload = OpenAiSpeechRequest(
      model = request.model?.takeIf { it.isNotBlank() } ?: "tts-1",
      input = request.text,
      voice = request.voiceId?.takeIf { it.isNotBlank() },
      responseFormat = request.responseFormat,
      speed = request.speed,
      instructions = request.instructions?.takeIf { it.isNotBlank() },
    )

    val response = httpClient.post(EndpointUrls.joinPath(base, "/v1/audio/speech")) {
      contentType(ContentType.Application.Json)
      EndpointUrls.bearerHeaderOrNull(config.authToken)?.let { (k, v) -> header(k, v) }
      setBody(payload)
    }
    if (!response.status.isSuccess()) {
      val errText = response.bodyAsText().take(300)
      error("Voicebox synthesis failed (HTTP ${response.status.value}): $errText")
    }
    val bytes = response.bodyAsBytes()
    require(bytes.isNotEmpty()) { "Voicebox returned empty audio" }
    val mime = response.contentType()?.toString() ?: when (request.responseFormat) {
      "mp3" -> "audio/mpeg"
      "pcm" -> "audio/pcm"
      "opus" -> "audio/opus"
      "flac" -> "audio/flac"
      else -> "audio/wav"
    }
    return AudioPayload(
      bytes = bytes,
      mimeType = mime,
      sampleRateHz = if (request.responseFormat == "pcm") 24_000 else null,
      provider = kind,
      voiceId = request.voiceId,
    )
  }

  override suspend fun transcribe(
    config: ServiceNodeConfig,
    audioBytes: ByteArray,
    fileName: String,
    mimeType: String,
    language: String?,
    model: String?,
  ): TranscriptResult {
    val base = EndpointUrls.normalizeBaseUrl(config.baseUrl)
    require(base.isNotEmpty()) { "Voicebox base URL is not configured" }
    require(audioBytes.isNotEmpty()) { "Audio buffer is empty" }

    val response = httpClient.submitFormWithBinaryData(
      url = EndpointUrls.joinPath(base, "/v1/audio/transcriptions"),
      formData = formData {
        append(
          key = "file",
          value = audioBytes,
          headers = Headers.build {
            append(HttpHeaders.ContentType, mimeType)
            append(HttpHeaders.ContentDisposition, "filename=\"$fileName\"")
          },
        )
        append("model", model?.takeIf { it.isNotBlank() } ?: "whisper-1")
        append("response_format", "verbose_json")
        if (!language.isNullOrBlank()) {
          append("language", language)
        }
      },
    ) {
      EndpointUrls.bearerHeaderOrNull(config.authToken)?.let { (k, v) -> header(k, v) }
    }

    val textBody = response.bodyAsText()
    if (!response.status.isSuccess()) {
      error("Voicebox transcription failed (HTTP ${response.status.value}): ${textBody.take(300)}")
    }
    val obj = SymbioticJson.instance.parseToJsonElement(textBody).jsonObject
    val transcriptText = obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
    require(transcriptText.isNotBlank()) { "No speech detected" }
    val detectedLang = obj["language"]?.jsonPrimitive?.contentOrNull
    val segments = obj["segments"]?.jsonArray?.mapNotNull { el ->
      val seg = el as? JsonObject ?: return@mapNotNull null
      TranscriptSegment(
        startSeconds = seg["start"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
        endSeconds = seg["end"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
        text = seg["text"]?.jsonPrimitive?.contentOrNull.orEmpty().trim(),
      )
    }.orEmpty()

    return TranscriptResult(
      text = transcriptText,
      language = detectedLang,
      segments = segments,
      provider = kind,
    )
  }

  private fun parseVoicesPayload(rawJson: String): List<VoiceDescriptor> {
    val root = runCatching { SymbioticJson.instance.parseToJsonElement(rawJson) }.getOrNull() ?: return emptyList()
    val items: JsonArray = when (root) {
      is JsonArray -> root
      is JsonObject -> root["voices"]?.jsonArray ?: root["data"]?.jsonArray ?: return emptyList()
      else -> return emptyList()
    }
    return items.mapNotNull { el ->
      when (el) {
        is JsonPrimitive -> {
          val id = el.contentOrNull ?: return@mapNotNull null
          VoiceDescriptor(id = id, name = id, provider = kind)
        }
        is JsonObject -> {
          val id = el["id"]?.jsonPrimitive?.contentOrNull
            ?: el["voice_id"]?.jsonPrimitive?.contentOrNull
            ?: el["name"]?.jsonPrimitive?.contentOrNull
            ?: return@mapNotNull null
          val name = el["name"]?.jsonPrimitive?.contentOrNull ?: id
          val engine = el["engine"]?.jsonPrimitive?.contentOrNull
            ?: el["default_engine"]?.jsonPrimitive?.contentOrNull
          val language = el["language"]?.jsonPrimitive?.contentOrNull
          VoiceDescriptor(id = id, name = name, provider = kind, engine = engine, language = language)
        }
        else -> null
      }
    }
  }
}

@Serializable
private data class OpenAiSpeechRequest(
  val model: String,
  val input: String,
  val voice: String? = null,
  @SerialName("response_format") val responseFormat: String = "wav",
  val speed: Float = 1.0f,
  val instructions: String? = null,
)
