package ai.symbiotic.adapter.airi

import ai.symbiotic.core.contracts.DuplexEvent
import ai.symbiotic.core.contracts.DuplexSession
import ai.symbiotic.core.contracts.RealtimeDuplexCapability
import ai.symbiotic.core.contracts.ServiceHealth
import ai.symbiotic.core.contracts.ServiceKind
import ai.symbiotic.core.contracts.ServiceNodeConfig
import ai.symbiotic.core.contracts.ServiceReachability
import ai.symbiotic.core.transport.EndpointUrls
import ai.symbiotic.core.transport.SymbioticJson
import ai.symbiotic.core.transport.measureLatencyMs
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.header
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.close
import io.ktor.websocket.readText
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.booleanOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Adapter for Project AIRI (`moeru-ai/airi`) server-runtime WebSocket bus (`ws://<host>:6121/ws`).
 * Speaks the `@proj-airi/server-shared` event envelope so Symbiotic acts as a native Android peer.
 */
class AiriAdapter(
  private val httpClient: HttpClient,
) : RealtimeDuplexCapability {

  override val kind: ServiceKind = ServiceKind.AIRI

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

    val wsUrl = EndpointUrls.toWebSocketUrl(base, kind.defaultWsPath ?: "/ws")
    return runCatching {
      val (latencyMs, _) = measureLatencyMs {
        httpClient.webSocket(
          urlString = wsUrl,
          request = {
            EndpointUrls.bearerHeaderOrNull(config.authToken)?.let { (k, v) -> header(k, v) }
          },
        ) {
          close(CloseReason(CloseReason.Codes.NORMAL, "symbiotic-probe"))
        }
      }
      ServiceHealth(
        kind = kind,
        reachability = ServiceReachability.ONLINE,
        checkedAtEpochMs = System.currentTimeMillis(),
        latencyMs = latencyMs,
        summary = "AIRI WebSocket bus reachable",
        discoveredCapabilities = listOf("WS /ws", "Eventa peer"),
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
    val wsUrl = EndpointUrls.toWebSocketUrl(config.baseUrl, sessionPath ?: kind.defaultWsPath ?: "/ws")
    val session = httpClient.webSocketSession(urlString = wsUrl) {
      EndpointUrls.bearerHeaderOrNull(config.authToken)?.let { (k, v) -> header(k, v) }
    }
    val peer = AiriDuplexSession(wsUrl, session)
    try {
      withTimeout(10_000) { peer.prepare(config.authToken) }
      return peer
    } catch (failure: Throwable) {
      session.close()
      throw failure
    }
  }

  private class AiriDuplexSession(
    private val endpointUrl: String,
    private val ws: WebSocketSession,
  ) : DuplexSession {
    private val id = UUID.randomUUID().toString()
    private val name = "symbiotic-android"
    private suspend fun heartbeat(kind: String) {
      send("transport:connection:heartbeat", buildJsonObject {
        put("kind", kind)
        put("message", if (kind == "ping") "🩵" else "💛")
        put("at", System.currentTimeMillis())
      })
    }

    private suspend fun send(type: String, data: JsonObject) {
      val event = buildJsonObject {
        put("type", type)
        put("data", data)
        putJsonObject("metadata") {
          putJsonObject("source") {
            put("kind", "plugin")
            put("id", id)
            putJsonObject("plugin") { put("id", name) }
          }
          putJsonObject("event") { put("id", UUID.randomUUID().toString()) }
        }
      }
      ws.send(Frame.Text(buildJsonObject { put("json", event) }.toString()))
    }

    private fun decode(raw: String): JsonObject? = runCatching {
      val envelope = SymbioticJson.instance.parseToJsonElement(raw).jsonObject
      envelope["json"] as? JsonObject ?: envelope
    }.getOrNull()

    private suspend fun awaitEvent(expected: String, matches: (JsonObject) -> Boolean) {
      for (frame in ws.incoming) {
        if (frame !is Frame.Text) continue
        val event = decode(frame.readText()) ?: continue
        val type = event["type"]?.jsonPrimitive?.contentOrNull ?: continue
        val data = event["data"] as? JsonObject ?: continue
        check(!type.contains("error")) { "AIRI rejected the connection ($type)" }
        if (type == expected && matches(data)) return
        if (expected == "extension:module:announced" && type == "registry:modules:sync" &&
          (data["modules"] as? JsonArray)?.any { it is JsonObject && matches(it) } == true) return
      }
      error("AIRI closed during handshake")
    }

    suspend fun prepare(token: String) {
      if (token.isNotBlank()) {
        send("module:authenticate", buildJsonObject { put("token", token) })
        awaitEvent("module:authenticated") { it["authenticated"]?.jsonPrimitive?.booleanOrNull == true }
      }
      send("extension:module:announce", buildJsonObject {
        put("name", name)
        putJsonObject("identity") {
          put("id", id)
          putJsonObject("extension") { put("id", name) }
        }
        put("possibleEvents", JsonArray(listOf(JsonPrimitive("input:text"))))
        put("dependencies", JsonArray(emptyList()))
      })
      awaitEvent("extension:module:announced") {
        (it["identity"] as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull == id
      }
    }

    override val events: Flow<DuplexEvent> = flow {
      val keepAlive = ws.launch {
        while (true) {
          delay(15_000)
          heartbeat("ping")
        }
      }
      try {
        emit(DuplexEvent.Connected(endpointUrl))
        for (frame in ws.incoming) {
          if (frame !is Frame.Text) continue
          val obj = decode(frame.readText()) ?: continue
          val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: continue
          val data = obj["data"] as? JsonObject ?: continue
          if (type == "transport:connection:heartbeat" && data["kind"]?.jsonPrimitive?.contentOrNull == "ping") {
            heartbeat("pong")
            continue
          }
          if (type.startsWith("output:gen-ai:chat")) {
            val value = (data["message"] as? JsonObject)?.get("content") ?: data["text"] ?: data["delta"]
            val text = when (value) {
              is JsonPrimitive -> value.contentOrNull
              is JsonArray -> value.mapNotNull { (it as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull }.joinToString("")
              else -> null
            }
            if (!text.isNullOrBlank()) {
              emit(DuplexEvent.TextChunk(text, "airi"))
              continue
            }
          }
          if (!type.contains("auth") && !type.contains("heartbeat")) emit(DuplexEvent.ProtocolFrame(type, data.toString()))
        }
        emit(DuplexEvent.Disconnected(null))
      } finally {
        keepAlive.cancel()
      }
    }.catch { emit(DuplexEvent.Disconnected(it.message)) }

    override suspend fun sendText(text: String) = send("input:text", buildJsonObject { put("text", text) })

    override suspend fun sendAudioPcm(pcmBytes: ByteArray) {
      error("AIRI accepts transcribed turns. Use Sophon for PCM streaming.")
    }

    override suspend fun interrupt() = send("input:interrupt", buildJsonObject {})

    override suspend fun close() {
      ws.close(CloseReason(CloseReason.Codes.NORMAL, "closed"))
    }
  }
}
