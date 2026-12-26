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
    return AiriDuplexSession(wsUrl, session)
  }

  private class AiriDuplexSession(
    private val endpointUrl: String,
    private val ws: WebSocketSession,
  ) : DuplexSession {
    override val events: Flow<DuplexEvent> = flow {
      emit(DuplexEvent.Connected(endpointUrl))
      try {
        for (frame in ws.incoming) {
          if (frame is Frame.Text) {
            val raw = frame.readText()
            val obj = runCatching { SymbioticJson.instance.parseToJsonElement(raw).jsonObject }.getOrNull()
            val type = obj?.get("type")?.jsonPrimitive?.contentOrNull ?: "raw"
            if (type.startsWith("output:gen-ai:chat")) {
              val text = obj?.get("data")?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
                ?: obj?.get("data")?.jsonObject?.get("delta")?.jsonPrimitive?.contentOrNull
              if (!text.isNullOrEmpty()) {
                emit(DuplexEvent.TextChunk(text = text, source = "airi"))
                continue
              }
            }
            emit(DuplexEvent.ProtocolFrame(eventType = type, payloadJson = raw))
          }
        }
        emit(DuplexEvent.Disconnected(null))
      } catch (t: Throwable) {
        emit(DuplexEvent.Disconnected(t.message))
      }
    }

    override suspend fun sendText(text: String) {
      val envelope = buildJsonObject {
        put("type", "input:text")
        putJsonObject("data") {
          put("text", text)
        }
        putJsonObject("metadata") {
          put("source", "symbiotic-android")
          putJsonObject("event") {
            put("id", UUID.randomUUID().toString())
          }
        }
      }
      ws.send(Frame.Text(envelope.toString()))
    }

    override suspend fun sendAudioPcm(pcmBytes: ByteArray) {
      ws.send(Frame.Binary(fin = true, data = pcmBytes))
    }

    override suspend fun interrupt() {
      val envelope = buildJsonObject {
        put("type", "input:interrupt")
        putJsonObject("data") {}
        putJsonObject("metadata") {
          put("source", "symbiotic-android")
          putJsonObject("event") { put("id", UUID.randomUUID().toString()) }
        }
      }
      ws.send(Frame.Text(envelope.toString()))
    }

    override suspend fun close() {
      ws.close(CloseReason(CloseReason.Codes.NORMAL, "closed"))
    }
  }
}
