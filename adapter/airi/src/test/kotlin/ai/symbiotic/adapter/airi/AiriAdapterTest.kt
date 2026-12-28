package ai.symbiotic.adapter.airi

import ai.symbiotic.core.contracts.DuplexEvent
import ai.symbiotic.core.contracts.ServiceKind
import ai.symbiotic.core.contracts.ServiceNodeConfig
import ai.symbiotic.core.contracts.ServiceReachability
import ai.symbiotic.core.transport.SymbioticTransport
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class AiriAdapterTest {
  private val server = MockWebServer()
  private val adapter = AiriAdapter(SymbioticTransport.createHttpClient())
  private val received = LinkedBlockingQueue<String>()
  private val config get() = ServiceNodeConfig(ServiceKind.AIRI, "http://127.0.0.1:${server.port}", authToken = "token")

  @Before
  fun setUp() = server.start()

  @After
  fun tearDown() = server.close()

  private fun serve(vararg afterAnnounce: String) = server.enqueue(
    MockResponse.Builder().webSocketUpgrade(
      object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
          val envelope = Json.parseToJsonElement(text).jsonObject
          val event = envelope["json"]?.jsonObject ?: envelope
          val type = event["type"]?.jsonPrimitive?.contentOrNull
          val data = event["data"]?.jsonObject
          when (type) {
            "module:authenticate" -> {
              val ok = data?.get("token")?.jsonPrimitive?.contentOrNull == "token"
              webSocket.send(
                buildJsonObject {
                  putJsonObject("json") {
                    put("type", "module:authenticated")
                    putJsonObject("data") { put("authenticated", ok) }
                  }
                }.toString(),
              )
            }
            "extension:module:announce" -> {
              val id = data?.get("identity")?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull.orEmpty()
              webSocket.send(
                buildJsonObject {
                  putJsonObject("json") {
                    put("type", "extension:module:announced")
                    putJsonObject("data") { putJsonObject("identity") { put("id", id) } }
                  }
                }.toString(),
              )
              afterAnnounce.forEach { webSocket.send(it) }
            }
            else -> received += text
          }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
          webSocket.close(code, null)
        }
      },
    ).build(),
  )

  @Test
  fun chatOutputBecomesTextAndOtherEventsPassThrough() = test {
    serve(
      """{"json":{"type":"module:announce","data":{}}}""",
      """{"json":{"type":"output:gen-ai:chat:message","data":{"text":"Hello"}}}""",
      """{"json":{"type":"output:gen-ai:chat:delta","data":{"delta":" there"}}}""",
    )
    val session = adapter.openSession(config)
    val events = session.events.take(4).toList()
    assertEquals("module:announce", (events[1] as DuplexEvent.ProtocolFrame).eventType)
    assertEquals(listOf("Hello", " there"), events.filterIsInstance<DuplexEvent.TextChunk>().map { it.text })
    session.close()
    val request = server.takeRequest()
    assertEquals("/ws", request.url.encodedPath)
    assertEquals("Bearer token", request.headers["Authorization"])
  }

  @Test
  fun textAndInterruptsUseTheEventEnvelope() = test {
    serve()
    val session = adapter.openSession(config)
    session.sendText("hi")
    session.interrupt()
    val sent = List(2) {
      val env = Json.parseToJsonElement(received.poll(5, TimeUnit.SECONDS)!!).jsonObject
      env["json"]!!.jsonObject
    }
    assertEquals(listOf("input:text", "input:interrupt"), sent.map { it.getValue("type").jsonPrimitive.content })
    assertEquals("hi", sent[0].getValue("data").jsonObject.getValue("text").jsonPrimitive.content)
    session.close()
  }

  @Test
  fun aProbeNeedsARealHandshake() = test {
    serve()
    assertEquals(ServiceReachability.ONLINE, adapter.probe(config).reachability)
    server.enqueue(MockResponse(code = 404))
    assertEquals(ServiceReachability.UNREACHABLE, adapter.probe(config).reachability)
  }

  private fun test(block: suspend () -> Unit) = runBlocking { withTimeout(20_000) { block() } }
}
