package ai.symbiotic.adapter.frontier

import ai.symbiotic.core.contracts.AvatarEngineStatus
import ai.symbiotic.core.contracts.DuplexEvent
import ai.symbiotic.core.contracts.DuplexSession
import ai.symbiotic.core.contracts.RealtimeDuplexCapability
import ai.symbiotic.core.contracts.ServiceHealth
import ai.symbiotic.core.contracts.ServiceKind
import ai.symbiotic.core.contracts.ServiceNodeConfig
import ai.symbiotic.core.contracts.ServiceReachability
import ai.symbiotic.core.contracts.VideoAvatarCapability
import ai.symbiotic.core.contracts.VideoFrameTransformCapability
import ai.symbiotic.core.contracts.WebRtcSdp
import ai.symbiotic.core.transport.EndpointUrls
import ai.symbiotic.core.transport.SymbioticJson
import ai.symbiotic.core.transport.measureLatencyMs
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.websocket.readBytes
import kotlinx.coroutines.withTimeout
import io.ktor.client.request.forms.formData
import io.ktor.client.request.forms.submitFormWithBinaryData
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.close
import io.ktor.websocket.readText
import java.util.Base64
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Adapter for Sophon-Realtime (`adventists-ai/sophon-realtime`) Live Gateway (`:8780`).
 * Supports `GET /health`, OpenAI Realtime `WS /v1/realtime`, and GPT-Live `WS /v1/live/sessions`.
 */
class SophonRealtimeAdapter(
  private val httpClient: HttpClient,
) : RealtimeDuplexCapability {

  override val kind: ServiceKind = ServiceKind.SOPHON_REALTIME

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
        httpClient.get(EndpointUrls.joinPath(base, "/health")) {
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
          errorDetail = "HTTP $status from /health",
        )
      }
      ServiceHealth(
        kind = kind,
        reachability = ServiceReachability.ONLINE,
        checkedAtEpochMs = System.currentTimeMillis(),
        latencyMs = latencyMs,
        httpStatus = status,
        summary = "Sophon-Realtime gateway online",
        discoveredCapabilities = listOf("WS /v1/realtime", "WS /v1/live/sessions", "WS /v1/live/frames"),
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

  override suspend fun openSession(config: ServiceNodeConfig, sessionPath: String?): DuplexSession {
    val wsUrl = EndpointUrls.toWebSocketUrl(config.baseUrl, sessionPath ?: "/v1/realtime")
    val ws = httpClient.webSocketSession(urlString = wsUrl) {
      EndpointUrls.bearerHeaderOrNull(config.authToken)?.let { (k, v) -> header(k, v) }
    }
    ws.send(Frame.Text("""{"type":"session.update","session":{"type":"realtime","audio":{"input":{"format":{"type":"audio/pcm","rate":24000}},"output":{"format":{"type":"audio/pcm","rate":24000}}}}}"""))
    return SophonDuplexSession(wsUrl, ws)
  }

  private class SophonDuplexSession(
    private val endpointUrl: String,
    private val ws: WebSocketSession,
  ) : DuplexSession {
    override val events: Flow<DuplexEvent> = flow {
      emit(DuplexEvent.Connected(endpointUrl))
      for (frame in ws.incoming) {
        if (frame is Frame.Text) {
          val raw = frame.readText()
          val obj = runCatching { SymbioticJson.instance.parseToJsonElement(raw).jsonObject }.getOrNull()
          val type = obj?.get("type")?.jsonPrimitive?.contentOrNull ?: "unknown"
          when (type) {
            "response.output_audio.delta", "response.audio.delta" -> {
              val b64 = obj?.get("delta")?.jsonPrimitive?.contentOrNull
              if (!b64.isNullOrEmpty()) {
                val pcm = Base64.getDecoder().decode(b64)
                emit(DuplexEvent.AudioChunk(pcmBytes = pcm, sampleRateHz = 24_000))
              }
            }
            "conversation.item.input_audio_transcription.completed" -> {
              obj?.get("transcript")?.jsonPrimitive?.contentOrNull?.let { emit(DuplexEvent.TextChunk(it, "you")) }
            }
            "response.output_audio_transcript.delta", "response.output_text.delta",
            "response.audio_transcript.delta", "response.text.delta" -> {
              val delta = obj?.get("delta")?.jsonPrimitive?.contentOrNull
              if (!delta.isNullOrEmpty()) {
                emit(DuplexEvent.TextChunk(text = delta, source = "sophon"))
              }
            }
            else -> emit(DuplexEvent.ProtocolFrame(eventType = type, payloadJson = raw))
          }
        }
      }
      emit(DuplexEvent.Disconnected(null))
    }.catch { emit(DuplexEvent.Disconnected(it.message)) }

    override suspend fun sendText(text: String) {
      require(text.isNotBlank())
      val reply = buildJsonObject {
        put("type", "response.create")
        putJsonObject("response") { put("say", text) }
      }
      ws.send(Frame.Text(reply.toString()))
    }

    override suspend fun sendAudioPcm(pcmBytes: ByteArray) {
      val b64 = Base64.getEncoder().encodeToString(pcmBytes)
      val append = buildJsonObject {
        put("type", "input_audio_buffer.append")
        put("audio", b64)
      }
      ws.send(Frame.Text(append.toString()))
    }

    override suspend fun interrupt() {
      ws.send(Frame.Text(buildJsonObject { put("type", "response.cancel") }.toString()))
    }

    override suspend fun close() {
      ws.close(CloseReason(CloseReason.Codes.NORMAL, "closed"))
    }
  }
}

/**
 * Adapter for LocAvatar (`locraftapp/locavatar`) `vidu_live.py` server (`:8894`).
 * Bridges `/api/avatar-live/status`, WebRTC `/api/avatar-live/offer`, `/portrait`, `/engine`, `/voice`.
 */
class LocAvatarAdapter(
  private val httpClient: HttpClient,
) : VideoAvatarCapability {

  override val kind: ServiceKind = ServiceKind.LOCAVATAR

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
      val (latencyMs, avatarStatus) = measureLatencyMs { status(config) }
      ServiceHealth(
        kind = kind,
        reachability = ServiceReachability.ONLINE,
        checkedAtEpochMs = System.currentTimeMillis(),
        latencyMs = latencyMs,
        httpStatus = 200,
        accelerator = avatarStatus.gpuInfo,
        summary = buildString {
          append(if (avatarStatus.ready) "LocAvatar ready" else "LocAvatar is not ready")
          avatarStatus.activeEngine?.let { append(" · $it") }
        },
        discoveredCapabilities = listOf("WebRTC /api/avatar-live/offer", "Portrait upload", "Voice clone"),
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

  override suspend fun status(config: ServiceNodeConfig): AvatarEngineStatus {
    val base = EndpointUrls.normalizeBaseUrl(config.baseUrl)
    require(base.isNotEmpty()) { "LocAvatar base URL is not configured" }
    val resp = httpClient.get(EndpointUrls.joinPath(base, "/api/avatar-live/status"))
    val body = resp.bodyAsText()
    if (!resp.status.isSuccess()) {
      error("LocAvatar /api/avatar-live/status failed (HTTP ${resp.status.value})")
    }
    val obj = runCatching { SymbioticJson.instance.parseToJsonElement(body).jsonObject }.getOrNull()
    return AvatarEngineStatus(
      ready = obj?.get("ready")?.jsonPrimitive?.booleanOrNull ?: (obj?.get("phase")?.jsonPrimitive?.contentOrNull == "ready"),
      activeEngine = obj?.get("video_engine")?.jsonPrimitive?.contentOrNull
        ?: obj?.get("engine")?.jsonPrimitive?.contentOrNull
        ?: obj?.get("engine_type")?.jsonPrimitive?.contentOrNull,
      activeVoice = obj?.get("voice")?.jsonPrimitive?.contentOrNull,
      gpuInfo = obj?.get("gpu")?.jsonPrimitive?.contentOrNull
        ?: obj?.get("device")?.jsonPrimitive?.contentOrNull,
      rawJson = body,
    )
  }

  override suspend fun negotiateWebRtc(config: ServiceNodeConfig, offer: WebRtcSdp): WebRtcSdp {
    val base = EndpointUrls.normalizeBaseUrl(config.baseUrl)
    require(base.isNotEmpty()) { "LocAvatar base URL is not configured" }
    val resp = httpClient.post(EndpointUrls.joinPath(base, "/api/avatar-live/offer")) {
      contentType(ContentType.Application.Json)
      setBody(
        buildJsonObject {
          put("type", offer.type)
          put("sdp", offer.sdp)
          put("language", offer.language)
        }.toString(),
      )
    }
    val body = resp.bodyAsText()
    if (!resp.status.isSuccess()) {
      error("LocAvatar WebRTC offer failed (HTTP ${resp.status.value}): ${body.take(250)}")
    }
    val obj = SymbioticJson.instance.parseToJsonElement(body).jsonObject
    return WebRtcSdp(
      type = obj["type"]?.jsonPrimitive?.contentOrNull ?: "answer",
      sdp = obj["sdp"]?.jsonPrimitive?.contentOrNull ?: error("Missing SDP answer"),
    )
  }

  override suspend fun uploadPortrait(
    config: ServiceNodeConfig,
    imageBytes: ByteArray,
    filename: String,
  ): String {
    val base = EndpointUrls.normalizeBaseUrl(config.baseUrl)
    require(base.isNotEmpty()) { "LocAvatar base URL is not configured" }
    val resp = httpClient.submitFormWithBinaryData(
      url = EndpointUrls.joinPath(base, "/api/avatar-live/portrait"),
      formData = formData {
        append(
          key = "portrait",
          value = imageBytes,
          headers = Headers.build {
            append(HttpHeaders.ContentType, "image/png")
            append(HttpHeaders.ContentDisposition, "filename=\"$filename\"")
          },
        )
      },
    )
    val body = resp.bodyAsText()
    if (!resp.status.isSuccess()) {
      error("LocAvatar portrait upload failed (HTTP ${resp.status.value}): ${body.take(250)}")
    }
    return body
  }

  override suspend fun selectEngine(config: ServiceNodeConfig, engine: String) {
    val base = EndpointUrls.normalizeBaseUrl(config.baseUrl)
    val resp = httpClient.post(EndpointUrls.joinPath(base, "/api/avatar-live/engine")) {
      contentType(ContentType.Application.Json)
      setBody(buildJsonObject { put("engine", engine) }.toString())
    }
    if (!resp.status.isSuccess()) {
      error("LocAvatar engine switch failed (HTTP ${resp.status.value})")
    }
  }

  override suspend fun selectVoice(config: ServiceNodeConfig, voice: String) {
    val base = EndpointUrls.normalizeBaseUrl(config.baseUrl)
    val resp = httpClient.post(EndpointUrls.joinPath(base, "/api/avatar-live/voice")) {
      contentType(ContentType.Application.Json)
      setBody(buildJsonObject { put("voice", voice) }.toString())
    }
    if (!resp.status.isSuccess()) {
      error("LocAvatar voice switch failed (HTTP ${resp.status.value})")
    }
  }
}

/**
 * Honest contract adapter for StreamingSwap (`aim-uofa/StreamingSwap`).
 * Reports `RESEARCH_PENDING` by default because the upstream repo currently publishes
 * only the paper and README. If a user deploys a custom worker URL exposing `/health`,
 * probes that live endpoint directly without fabricating readiness.
 */
class StreamingSwapAdapter(
  private val httpClient: HttpClient,
) : VideoFrameTransformCapability {

  override val kind: ServiceKind = ServiceKind.STREAMING_SWAP
  override val isUpstreamRuntimeReleased: Boolean = false

  override fun transform(config: ServiceNodeConfig, frames: Flow<ByteArray>): Flow<ByteArray> = flow {
    require(config.enabled && config.baseUrl.isNotBlank()) { "Enable and configure a video worker first" }
    val endpoint = EndpointUrls.toWebSocketUrl(config.baseUrl, requireNotNull(kind.defaultWsPath))
    val session = httpClient.webSocketSession(urlString = endpoint) {
      EndpointUrls.bearerHeaderOrNull(config.authToken)?.let { (k, v) -> header(k, v) }
    }
    try {
      frames.collect { jpeg ->
        require(isJpeg(jpeg)) { "Expected a JPEG under 4 MiB" }
        val reply = withTimeout(10_000L) {
          session.send(Frame.Binary(true, jpeg))
          session.incoming.receive()
        }
        check(reply is Frame.Binary) { "Worker must return a binary JPEG frame" }
        val result = reply.readBytes()
        check(isJpeg(result)) { "Worker sent an invalid JPEG frame" }
        emit(result)
      }
    } finally {
      session.close()
    }
  }

  private fun isJpeg(data: ByteArray) = data.size in 4..4_194_304 &&
    data[0] == 0xff.toByte() && data[1] == 0xd8.toByte() &&
    data[data.lastIndex - 1] == 0xff.toByte() && data.last() == 0xd9.toByte()

  override suspend fun probe(config: ServiceNodeConfig): ServiceHealth {
    val base = EndpointUrls.normalizeBaseUrl(config.baseUrl)
    if (base.isEmpty()) {
      return ServiceHealth(
        kind = kind,
        reachability = ServiceReachability.RESEARCH_PENDING,
        checkedAtEpochMs = System.currentTimeMillis(),
        summary = "Configure a compatible JPEG worker URL to stream video",
      )
    }
    return runCatching {
      val (latencyMs, resp) = measureLatencyMs {
        httpClient.get(EndpointUrls.joinPath(base, "/health")) {
          EndpointUrls.bearerHeaderOrNull(config.authToken)?.let { (k, v) -> header(k, v) }
        }
      }
      val status = resp.status.value
      if (resp.status.isSuccess()) {
        ServiceHealth(
          kind = kind,
          reachability = ServiceReachability.ONLINE,
          checkedAtEpochMs = System.currentTimeMillis(),
          latencyMs = latencyMs,
          httpStatus = status,
          summary = "Custom worker reachable. Stream a clip to verify transforms.",
          discoveredCapabilities = emptyList(),
        )
      } else {
        ServiceHealth(
          kind = kind,
          reachability = ServiceReachability.UNREACHABLE,
          checkedAtEpochMs = System.currentTimeMillis(),
          latencyMs = latencyMs,
          httpStatus = status,
          errorDetail = "HTTP $status from custom worker /health",
        )
      }
    }.getOrElse { err ->
      ServiceHealth(
        kind = kind,
        reachability = ServiceReachability.UNREACHABLE,
        checkedAtEpochMs = System.currentTimeMillis(),
        errorDetail = err.message ?: err::class.simpleName,
      )
    }
  }
}
