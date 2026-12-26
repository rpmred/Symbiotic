package ai.symbiotic.adapter.voicebox

import ai.symbiotic.core.contracts.ServiceKind
import ai.symbiotic.core.contracts.ServiceNodeConfig
import ai.symbiotic.core.contracts.ServiceReachability
import ai.symbiotic.core.contracts.SpeechSynthesisRequest
import ai.symbiotic.core.transport.SymbioticTransport
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceboxAdapterTest {

  @Test
  fun probeParsesHealthAndWellKnownCapabilities() = runTest {
    val engine = MockEngine { request ->
      when (request.url.encodedPath) {
        "/health" -> respond(
          content = """{"status":"ok","gpu_type":"Metal (Apple Silicon via MLX)","model_loaded":true,"model_size":"1.7B"}""",
          status = HttpStatusCode.OK,
          headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
        )
        "/.well-known/voicebox" -> respond(
          content = """{"openai":{"base_url":"http://127.0.0.1:17493/v1"},"mcp":{"url":"http://127.0.0.1:17493/mcp"}}""",
          status = HttpStatusCode.OK,
          headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
        )
        else -> respond("not found", HttpStatusCode.NotFound)
      }
    }
    val adapter = VoiceboxAdapter(SymbioticTransport.createHttpClient(engine))
    val health = adapter.probe(ServiceNodeConfig(ServiceKind.VOICEBOX, "http://127.0.0.1:17493"))

    assertEquals(ServiceReachability.ONLINE, health.reachability)
    assertEquals(200, health.httpStatus)
    assertEquals("Metal (Apple Silicon via MLX)", health.accelerator)
    assertTrue(health.discoveredCapabilities.any { it.contains("OpenAI") })
    assertTrue(health.discoveredCapabilities.any { it.contains("MCP") })
  }

  @Test
  fun listVoicesAndSynthesizeSpeakRealOpenAiRoutes() = runTest {
    val wavBytes = byteArrayOf(0x52, 0x49, 0x46, 0x46, 0x01, 0x02)
    val engine = MockEngine { request ->
      when (request.url.encodedPath) {
        "/v1/audio/voices" -> respond(
          content = """{"voices":[{"id":"kokoro:af_heart","name":"Heart","engine":"kokoro","language":"en"}]}""",
          status = HttpStatusCode.OK,
          headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
        )
        "/v1/audio/speech" -> respond(
          content = wavBytes,
          status = HttpStatusCode.OK,
          headers = headersOf(HttpHeaders.ContentType, "audio/wav"),
        )
        else -> respond("not found", HttpStatusCode.NotFound)
      }
    }
    val adapter = VoiceboxAdapter(SymbioticTransport.createHttpClient(engine))
    val cfg = ServiceNodeConfig(ServiceKind.VOICEBOX, "http://127.0.0.1:17493")

    val voices = adapter.listVoices(cfg)
    assertEquals(1, voices.size)
    assertEquals("kokoro:af_heart", voices[0].id)
    assertEquals("Heart", voices[0].name)

    val audio = adapter.synthesize(cfg, SpeechSynthesisRequest(text = "Hello Symbiotic", voiceId = "kokoro:af_heart"))
    assertArrayEquals(wavBytes, audio.bytes)
    assertEquals(ServiceKind.VOICEBOX, audio.provider)
  }

  @Test
  fun transcribeParsesVerboseJsonSegments() = runTest {
    val engine = MockEngine { request ->
      assertEquals("/v1/audio/transcriptions", request.url.encodedPath)
      respond(
        content = """{"text":"Test dictation","language":"en","segments":[{"start":0.0,"end":1.4,"text":"Test dictation"}]}""",
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
      )
    }
    val adapter = VoiceboxAdapter(SymbioticTransport.createHttpClient(engine))
    val result = adapter.transcribe(
      config = ServiceNodeConfig(ServiceKind.VOICEBOX, "http://127.0.0.1:17493"),
      audioBytes = byteArrayOf(1, 2, 3, 4),
    )

    assertEquals("Test dictation", result.text)
    assertEquals("en", result.language)
    assertEquals(1, result.segments.size)
  }
}
