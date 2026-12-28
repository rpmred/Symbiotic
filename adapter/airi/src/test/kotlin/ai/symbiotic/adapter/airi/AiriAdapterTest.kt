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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

  private fun serve(vararg messages: String) = server.enqueue(
    MockResponse.Builder().webSocketUpgrade(
      object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) = messages.forEach { webSocket.send(it) }

        override fun onMessage(webSocket: WebSocket, text: String) {
          received += text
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
      """{"type":"module:announce","data":{}}""",
      """{"type":"output:gen-ai:chat:message","data":{"text":"Hello"}}""",
      """{"type":"output:gen-ai:chat:delta","data":{"delta":" there"}}""",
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
    val sent = List(2) { Json.parseToJsonElement(received.poll(5, TimeUnit.SECONDS)!!).jsonObject }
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
