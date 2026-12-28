package ai.symbiotic.app

import ai.symbiotic.core.contracts.*
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.After
import org.junit.Before
import java.io.File

class OfflineSpeechTest {
  private val services = (InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as SymbioticApplication).container
  private val original = services.registry.configFor(ServiceKind.XYBRID)
  private val policy = services.registry.routingPolicy.value

  @Before fun selectPhone() {
    val args = InstrumentationRegistry.getArguments()
    services.registry.setRoutingPolicy(RoutingPolicy.ON_DEVICE_ONLY)
    services.registry.updateConfig(original.copy(enabled = true,
      preferredModelId = args.getString("ttsId") ?: "phonon-31m-en",
      transcriptionModelId = args.getString("asrId") ?: "whisper-tiny-ggml"))
  }

  @After fun restore() {
    services.registry.updateConfig(original)
    services.registry.setRoutingPolicy(policy)
  }

  @Test fun transcribeGeneratedSpeech() {
    val args = InstrumentationRegistry.getArguments()
    assumeTrue(args.containsKey("asrId"))
    val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as SymbioticApplication
    val id = args.getString("asrId")!!
    val adapter = app.container.xybridAdapter
    val config = services.registry.configFor(ServiceKind.XYBRID)
    runBlocking {
      if (args.getString("download") == "true") adapter.downloadAndLoadModel(id)
      val speechId = args.getString("ttsId") ?: "phonon-31m-en"
      if (args.getString("download") == "true" && speechId !in adapter.probe(config).discoveredCapabilities) {
        adapter.downloadAndLoadModel(speechId)
      }
      val inputText = "The cedar bridge opens at nine. Today's code is " + System.currentTimeMillis() % 999
      val audio = services.orchestrator.synthesizeSpeech(SpeechSynthesisRequest(inputText))
      val rate = requireNotNull(audio.sampleRateHz)
      val input = java.nio.ByteBuffer.wrap(audio.bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
      val size = input.limit().toLong() * 16000 / rate
      val out = java.nio.ByteBuffer.allocate(size.toInt() * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
      repeat(size.toInt()) { out.putShort(input.get((it.toLong() * rate / 16000).toInt())) }
      val pcm = out.array()
      File(app.filesDir, "roundtrip.wav").writeBytes(ai.symbiotic.app.audio.AndroidAudioBridge.wrapPcm16AsWav(pcm))
      val transcript = services.orchestrator.transcribeSpeech(ai.symbiotic.app.audio.AndroidAudioBridge.wrapPcm16AsWav(pcm))
      File(app.filesDir, "transcript.txt").writeText("$inputText\n${transcript.text}")
      assertTrue(transcript.text, listOf("bridge", "opens", "code").all { transcript.text.contains(it, true) })
    }
  }

  @Test fun synthesizeFreshText() {
    val args = InstrumentationRegistry.getArguments()
    assumeTrue(args.containsKey("ttsId"))
    val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as SymbioticApplication
    val id = args.getString("ttsId")!!
    val adapter = app.container.xybridAdapter
    runBlocking {
      if (args.getString("download") == "true") adapter.downloadAndLoadModel(id)
      val audio = services.orchestrator.synthesizeSpeech(SpeechSynthesisRequest("The cedar bridge opens at nine. Today's code is " + System.currentTimeMillis() % 999))
      val rate = requireNotNull(audio.sampleRateHz)
      assertTrue(audio.bytes.size > rate && audio.bytes.any { it.toInt() != 0 })
      File(app.filesDir, "proof.wav").writeBytes(ai.symbiotic.app.audio.AndroidAudioBridge.wrapPcm16AsWav(audio.bytes, rate))
    }
  }
}
