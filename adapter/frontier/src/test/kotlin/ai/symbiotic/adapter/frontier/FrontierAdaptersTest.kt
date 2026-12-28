package ai.symbiotic.adapter.frontier

import ai.symbiotic.core.contracts.ServiceKind
import ai.symbiotic.core.contracts.ServiceNodeConfig
import ai.symbiotic.core.contracts.ServiceReachability
import ai.symbiotic.core.contracts.WebRtcSdp
import ai.symbiotic.core.transport.SymbioticTransport
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class FrontierAdaptersTest {

  @Test
  fun sophonProbeHitsLiveGatewayHealth() = runTest {
    val engine = MockEngine { request ->
      assertEquals("/health", request.url.encodedPath)
      respond("""{"ok":true}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
    }
    val adapter = SophonRealtimeAdapter(SymbioticTransport.createHttpClient(engine))
    val health = adapter.probe(ServiceNodeConfig(ServiceKind.SOPHON_REALTIME, "http://127.0.0.1:8780"))
    assertEquals(ServiceReachability.ONLINE, health.reachability)
  }

  @Test
  fun locAvatarStatusAndWebRtcNegotiationWork() = runTest {
    val engine = MockEngine { request ->
      when (request.url.encodedPath) {
        "/api/avatar-live/status" -> respond(
          content = """{"ready":true,"engine":"vidu-s3","voice":"default","gpu":"Apple Silicon MLX"}""",
          status = HttpStatusCode.OK,
          headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
        )
        "/api/avatar-live/offer" -> respond(
          content = """{"type":"answer","sdp":"v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\n"}""",
          status = HttpStatusCode.OK,
          headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
        )
        else -> respond("", HttpStatusCode.NotFound)
      }
    }
    val adapter = LocAvatarAdapter(SymbioticTransport.createHttpClient(engine))
    val cfg = ServiceNodeConfig(ServiceKind.LOCAVATAR, "http://127.0.0.1:8894")

    val health = adapter.probe(cfg)
    assertEquals(ServiceReachability.ONLINE, health.reachability)
    assertEquals("Apple Silicon MLX", health.accelerator)

    val answer = adapter.negotiateWebRtc(cfg, WebRtcSdp("offer", "v=0"))
    assertEquals("answer", answer.type)
  }

  @Test
  fun streamingSwapReportsHonestResearchPendingByDefault() = runTest {
    val engine = MockEngine { respond("", HttpStatusCode.NotFound) }
    val adapter = StreamingSwapAdapter(SymbioticTransport.createHttpClient(engine))
    assertFalse(adapter.isUpstreamRuntimeReleased)

    val health = adapter.probe(ServiceNodeConfig(ServiceKind.STREAMING_SWAP, ""))
    assertEquals(ServiceReachability.RESEARCH_PENDING, health.reachability)
  }

  @Test fun avatarRequiresAnExplicitReadyState() = runTest {
    for ((body, ready) in listOf("{}" to false, """{"phase":"loading"}""" to false, """{"phase":"ready"}""" to true)) {
      val client = SymbioticTransport.createHttpClient(MockEngine { respond(body, HttpStatusCode.OK) })
      try {
        val status = LocAvatarAdapter(client).status(ServiceNodeConfig(ServiceKind.LOCAVATAR, "http://localhost"))
        assertEquals(ready, status.ready)
      } finally { client.close() }
    }
  }
}
