package ai.symbiotic.adapter.comfyui

import ai.symbiotic.core.contracts.ServiceKind
import ai.symbiotic.core.contracts.ServiceNodeConfig
import ai.symbiotic.core.contracts.ServiceReachability
import ai.symbiotic.core.transport.SymbioticTransport
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ComfyUiAdapterTest {

  @Test
  fun probeSubmitAndHistoryFetchWorkAgainstUpstreamSchema() = runTest {
    val engine = MockEngine { request ->
      when (request.url.encodedPath) {
        "/api/system_stats" -> respond(
          content = """{"system":{"comfyui_version":"0.3.40"},"devices":[{"name":"Apple M4 Max","vram_total":137438953472}]}""",
          status = HttpStatusCode.OK,
          headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
        )
        "/api/queue" -> respond(
          content = """{"queue_running":[["run1"]],"queue_pending":[]}""",
          status = HttpStatusCode.OK,
          headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
        )
        "/api/prompt" -> respond(
          content = """{"prompt_id":"p-123","number":1}""",
          status = HttpStatusCode.OK,
          headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
        )
        "/api/history/p-123" -> respond(
          content = """{"p-123":{"outputs":{"9":{"images":[{"filename":"portrait_00001.png","subfolder":"","type":"output"}]}}}}""",
          status = HttpStatusCode.OK,
          headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
        )
        "/api/history/p-video" -> respond(
          content = """{"p-video":{"status":{"status_str":"success","completed":true,"messages":[]},
            "outputs":{"11":{"images":[{"filename":"clip_00001_.mp4","subfolder":"video","type":"output"}],"animated":[true]}}}}""",
          status = HttpStatusCode.OK,
          headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
        )
        "/api/history/p-failed" -> respond(
          content = """{"p-failed":{"status":{"status_str":"error","completed":false,"messages":[["execution_start",{}],
            ["execution_error",{"node_type":"KSampler","exception_message":"Out of memory\n"}]]},"outputs":{}}}""",
          status = HttpStatusCode.OK,
          headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
        )
        else -> respond("", HttpStatusCode.NotFound)
      }
    }
    val adapter = ComfyUiAdapter(SymbioticTransport.createHttpClient(engine))
    val cfg = ServiceNodeConfig(ServiceKind.COMFY_UI, "http://127.0.0.1:8188")

    val health = adapter.probe(cfg)
    assertEquals(ServiceReachability.ONLINE, health.reachability)
    assertEquals("0.3.40", health.version)
    assertTrue(health.accelerator.orEmpty().contains("Apple M4 Max"))

    val sub = adapter.submitWorkflow(cfg, """{"3":{"class_type":"KSampler"}}""", clientId = "sym-1")
    assertEquals("p-123", sub.promptId)

    val outputs = adapter.fetchHistoryOutputs(cfg, "p-123")
    assertEquals(1, outputs.size)
    assertEquals("portrait_00001.png", outputs[0].filename)
    assertTrue(outputs[0].viewUrl.contains("/api/view?filename=portrait_00001.png"))

    assertEquals("clip_00001_.mp4", adapter.fetchHistoryOutputs(cfg, "p-video").single().filename)
    val failure = runCatching { adapter.fetchHistoryOutputs(cfg, "p-failed") }.exceptionOrNull()
    assertEquals("ComfyUI could not run the workflow: Out of memory", failure?.message)
  }

  @Test fun historyPollingRecoversWhenCompletionEventIsMissed() = kotlinx.coroutines.runBlocking {
    var count = 0
    val client = SymbioticTransport.createHttpClient(MockEngine {
      count++
      respond(if (count == 1) "{}" else """{"job":{"outputs":{"3":{"videos":[{"filename":"harbor.mp4"}]}}}}""")
    })
    try {
      val results = ComfyUiAdapter(client).awaitOutputs(ServiceNodeConfig(ServiceKind.COMFY_UI, "http://localhost"), "job", timeoutMs = 5_000)
      assertEquals("harbor.mp4", results.single().filename)
      assertEquals(2, count)
    } finally { client.close() }
  }

  @Test fun imageAndVideoTemplatesQuoteUserInput() {
    val prompt = "blue sign \"pier 5\""
    for (video in listOf(true, false)) {
      val json = PromptWorkflow.build(prompt, "test.safetensors", video, seed = 1559)
      val root = ai.symbiotic.core.transport.SymbioticJson.instance.parseToJsonElement(json).jsonObject
      assertEquals(prompt, root.getValue("2").jsonObject.getValue("inputs").jsonObject.getValue("text").jsonPrimitive.content)
      assertEquals(video, json.contains("SaveVideo"))
    }
  }
}
