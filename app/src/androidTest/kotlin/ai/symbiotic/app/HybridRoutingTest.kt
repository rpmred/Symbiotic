package ai.symbiotic.app

import ai.symbiotic.core.contracts.*
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Exercise one existing registry and orchestrator across a change of speech route. */
class HybridRoutingTest {
  @Test fun switchPhoneHostFallbackAndRecover() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    assumeTrue(InstrumentationRegistry.getArguments().getString("hybrid") == "true")
    val app = instrumentation.targetContext.applicationContext as SymbioticApplication
    check(app.packageName.endsWith(".proof")) { "Use the isolated proof build" }
    val registry = app.container.registry
    val services = app.container.orchestrator
    val previous = registry.configs.value
    val policy = registry.routingPolicy.value
    val phone = ServiceKind.XYBRID
    val host = ServiceKind.VOICEBOX
    val notebook = ServiceKind.OPEN_NOTEBOOK
    val report = mutableListOf<String>()
    runBlocking {
      try {
        registry.updateConfig(ServiceNodeConfig(phone, "", preferredModelId = "phonon-31m-en",
          transcriptionModelId = "whisper-tiny-ggml"))
        val voice = ServiceNodeConfig(host, "http://127.0.0.1:17493")
        registry.updateConfig(voice)
        registry.updateConfig(ServiceNodeConfig(notebook, "http://127.0.0.1:5055"))
        assertTrue(registry.probe(phone).isOperational)
        val room = Random.nextInt(20, 90)
        val prompt = "There is a silver telescope in room $room."
        registry.setRoutingPolicy(RoutingPolicy.ON_DEVICE_ONLY)
        val local = services.synthesizeSpeech(SpeechSynthesisRequest(prompt))
        assertEquals(phone, local.provider)
        assertTrue(local.bytes.any { it.toInt() != 0 })
        report += "$prompt Phone speech ${local.provider} ${local.bytes.size} bytes"
        registry.setRoutingPolicy(RoutingPolicy.HOST_ONLY)
        val hosted = services.synthesizeSpeech(SpeechSynthesisRequest(prompt, "kokoro:af_heart"))
        assertEquals(host, hosted.provider)
        val tag = "observatory" + UUID.randomUUID().toString().take(8)
        val knowledge = requireNotNull(registry.capabilityFor<KnowledgeCapability>(notebook))
        val book = knowledge.createNotebook(registry.configFor(notebook), "Sky notes $tag")
        val note = services.dictateToNotebook(hosted.bytes, book.id, tag)
        assertEquals(host, note.transcript.provider)
        assertTrue(note.transcript.text, note.transcript.text.contains("telescope", true))
        report += "Host speech ${hosted.provider}, dictation ${note.transcript.text} -> ${note.ingestedSource.id}"
        withTimeout(20_000) {
          while (knowledge.search(registry.configFor(notebook), tag).none {
              it.id == note.ingestedSource.id && it.snippet.contains("telescope", true)
            }) delay(300)
        }
        registry.setRoutingPolicy(RoutingPolicy.PREFER_HOST_FALLBACK_ON_DEVICE)
        registry.updateConfig(voice.copy(baseUrl = "http://127.0.0.1:1"))
        val fallback = services.researchToSpeech(tag, voiceId = "kokoro:af_heart")
        assertEquals(phone, fallback.audio.provider)
        assertTrue(fallback.audio.bytes.any { it.toInt() != 0 })
        report += "Host unavailable, search read by ${fallback.audio.provider} ${fallback.audio.bytes.size} bytes"
        registry.updateConfig(voice)
        val recovered = services.researchToSpeech(tag, voiceId = "kokoro:af_heart")
        assertEquals(host, recovered.audio.provider)
        assertEquals(fallback.synthesizedText, recovered.synthesizedText)
        report += "Host restored, same result read by ${recovered.audio.provider} ${recovered.audio.bytes.size} bytes"
        File(app.filesDir, "hybrid.txt").writeText(report.joinToString("\n"))
      } finally {
        registry.replaceAllConfigs(previous)
        registry.setRoutingPolicy(policy)
      }
    }
  }
}
