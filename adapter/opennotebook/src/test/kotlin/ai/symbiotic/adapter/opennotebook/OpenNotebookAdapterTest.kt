package ai.symbiotic.adapter.opennotebook

import ai.symbiotic.core.contracts.ServiceKind
import ai.symbiotic.core.contracts.ServiceNodeConfig
import ai.symbiotic.core.contracts.ServiceReachability
import ai.symbiotic.core.contracts.SourceIngestRequest
import ai.symbiotic.core.transport.SymbioticTransport
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenNotebookAdapterTest {

  @Test
  fun probeDetectsAuthRequiredWhenCapabilitiesReturns401() = runTest {
    val engine = MockEngine { request ->
      when (request.url.encodedPath) {
        "/health" -> respond("""{"status":"healthy"}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
        "/api/config" -> respond("""{"version":"1.8.0"}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
        "/api/capabilities" -> respond("""{"detail":"Unauthorized"}""", HttpStatusCode.Unauthorized)
        else -> respond("", HttpStatusCode.NotFound)
      }
    }
    val adapter = OpenNotebookAdapter(SymbioticTransport.createHttpClient(engine))
    val health = adapter.probe(ServiceNodeConfig(ServiceKind.OPEN_NOTEBOOK, "http://127.0.0.1:5055"))

    assertEquals(ServiceReachability.AUTH_REQUIRED, health.reachability)
    assertEquals(401, health.httpStatus)
    assertEquals("1.8.0", health.version)
  }

  @Test
  fun bearerTokenPassesToNotebooksSourcesAndSearch() = runTest {
    val engine = MockEngine { request ->
      assertEquals("Bearer secret-pass", request.headers[HttpHeaders.Authorization])
      when (request.url.encodedPath) {
        "/api/notebooks" -> respond(
          content = """[{"id":"notebook:1","name":"Field Notes","description":"Voice captures","archived":false}]""",
          status = HttpStatusCode.OK,
          headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
        )
        "/api/sources/json" -> respond(
          content = """{"id":"source:99","title":"Morning Memo","status":"queued"}""",
          status = HttpStatusCode.OK,
          headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
        )
        "/api/search" -> respond(
          content = """{"results":[{"id":"source:99","title":"Morning Memo","content":"Unified core layer","score":0.94}]}""",
          status = HttpStatusCode.OK,
          headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
        )
        else -> respond("", HttpStatusCode.NotFound)
      }
    }
    val adapter = OpenNotebookAdapter(SymbioticTransport.createHttpClient(engine))
    val cfg = ServiceNodeConfig(ServiceKind.OPEN_NOTEBOOK, "http://127.0.0.1:5055", authToken = "secret-pass")

    val notebooks = adapter.listNotebooks(cfg)
    assertEquals(1, notebooks.size)
    assertEquals("notebook:1", notebooks[0].id)

    val source = adapter.addSource(cfg, SourceIngestRequest("notebook:1", "Morning Memo", "Unified core layer"))
    assertEquals("source:99", source.id)

    val hits = adapter.search(cfg, "unified core")
    assertEquals(1, hits.size)
    assertTrue(hits[0].snippet.contains("Unified core layer"))
  }
}
