package ai.symbiotic.adapter.frontier

import ai.symbiotic.core.host.*
import ai.symbiotic.core.host.testing.TestDatabase
import ai.symbiotic.core.providers.RemoteSpeechPlugin
import ai.symbiotic.core.providers.ServiceInventory
import ai.symbiotic.adapter.airi.AiriAdapter
import ai.symbiotic.adapter.opennotebook.OpenNotebookAdapter
import ai.symbiotic.core.registry.ServiceMeshRegistry
import ai.symbiotic.core.registry.SymbioticOrchestrator
import ai.symbiotic.adapter.voicebox.VoiceboxAdapter
import ai.symbiotic.core.contracts.*
import ai.symbiotic.core.transport.SymbioticTransport
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import javax.imageio.ImageIO
import javax.sound.sampled.AudioFileFormat
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem
import kotlin.random.Random
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Only compiled with symbioticHostProof. Connects exclusively to dedicated loopback peers. */
class LiveBridgeTest {
  private val http = SymbioticTransport.createHttpClient()
  private val output = File("build/host-proof").apply { mkdirs() }
  private val voice = VoiceboxAdapter(http)
  private val registry = ServiceMeshRegistry(
    listOf(AiriAdapter(http), voice, OpenNotebookAdapter(http),
      SophonRealtimeAdapter(http), StreamingSwapAdapter(http)),
    initialRoutingPolicy = RoutingPolicy.HOST_ONLY,
  ).apply {
    for ((kind, port) in mapOf(ServiceKind.AIRI to 16121, ServiceKind.SOPHON_REALTIME to 18780,
      ServiceKind.STREAMING_SWAP to 18900)) {
      updateConfig(ServiceNodeConfig(kind, "http://127.0.0.1:$port"))
    }
  }
  private val store = FileArtifactStore(kotlin.io.path.createTempDirectory("live-bridge").toFile())
  private val database = TestDatabase()
  private val host = InferenceHost(
    store, SqlJobJournal(database), listOf(RemoteSpeechPlugin(voice) { registry.configFor(voice.kind) }),
    listOf(ServiceInventory { registry.configs.value }), DeviceProfiles(null, "test"),
  )
  private val orchestrator = SymbioticOrchestrator(registry, host, store)
  private suspend fun connect(kind: ServiceKind) =
    requireNotNull(registry.capabilityFor<RealtimeDuplexCapability>(kind)).openSession(registry.configFor(kind))
  @After fun close() { http.close(); database.close() }

  private fun validate(answer: String) {
    assertTrue(answer, listOf("umbrella", "raincoat", "waterproof").any { answer.contains(it, true) })
  }

  @Test fun companion() = runBlocking {
    val session = connect(ServiceKind.AIRI)
    try {
      val tag = UUID.randomUUID().toString().replace("-", "").take(9)
      val message = "Lantern lantern$tag. It is raining at the harbor. What should I bring to stay dry?"
      session.sendText(message)
      val reply = withTimeout(20_000) { session.events.filterIsInstance<DuplexEvent.TextChunk>().first() }
      output.resolve("companion.txt").writeText("$message\n${reply.text}")
      validate(reply.text)
    } finally { session.close() }
  }

  @Test fun voiceConversation() = runBlocking {
    val session = connect(ServiceKind.SOPHON_REALTIME)
    try {
      val prompt = "I am visiting pier ${Random.nextInt(10,99)}. It is raining. What should I bring to stay dry?"
      val question = orchestrator.synthesizeSpeech(SpeechSynthesisRequest(prompt, "kokoro:af_heart"))
      val pcm = AudioSystem.getAudioInputStream(question.bytes.inputStream()).use {
        assertEquals(24000, it.format.sampleRate.toInt())
        it.readBytes()
      }
      val response = ByteArrayOutputStream()
      val text = StringBuilder()
      val receiver = async {
        withTimeout(35_000) {
          session.events.first { event ->
            when (event) {
              is DuplexEvent.AudioChunk -> {
                assertEquals(24000, event.sampleRateHz)
                response.write(event.pcmBytes)
              }
              is DuplexEvent.TextChunk -> if (event.source == "sophon") text.append(event.text)
              else -> Unit
            }
            event is DuplexEvent.ProtocolFrame && event.eventType == "response.done"
          }
        }
      }
      for (i in pcm.indices step 1920) {
        session.sendAudioPcm(pcm.copyOfRange(i, minOf(i + 1920, pcm.size)))
        delay(40)
      }
      receiver.await()
      val wav = output.resolve("conversation.wav")
      val format = AudioFormat(24000f, 16, 1, true, false)
      AudioInputStream(response.toByteArray().inputStream(), format, response.size() / 2L).use {
        AudioSystem.write(it, AudioFileFormat.Type.WAVE, wav)
      }
      val heard = orchestrator.transcribeSpeech(wav.readBytes())
      output.resolve("conversation.txt").writeText("$prompt\n$text\nWhisper heard: ${heard.text}\n${pcm.size} bytes sent, ${response.size()} received")
      validate(text.toString())
      validate(heard.text)
    } finally { session.close() }
  }

  @Test fun dictateSearchAndReadBack() = runBlocking {
    val tag = "almanac" + UUID.randomUUID().toString().take(8)
    val book = requireNotNull(registry.capabilityFor<KnowledgeCapability>(ServiceKind.OPEN_NOTEBOOK))
      .createNotebook(registry.configFor(ServiceKind.OPEN_NOTEBOOK), "Journal $tag")
    val input = "The museum keeps a blue compass in room ${Random.nextInt(20,90)}."
    val speech = orchestrator.synthesizeSpeech(SpeechSynthesisRequest(input, "kokoro:af_heart"))
    val added = orchestrator.dictateToNotebook(speech.bytes, book.id, tag)
    assertTrue(added.transcript.text, added.transcript.text.contains("compass", true))
    withTimeout(20_000) {
      val knowledge = requireNotNull(registry.capabilityFor<KnowledgeCapability>(ServiceKind.OPEN_NOTEBOOK))
      while (knowledge.search(registry.configFor(ServiceKind.OPEN_NOTEBOOK), tag).none {
          it.id == added.ingestedSource.id && it.snippet.contains("compass", true)
        }) delay(300)
    }
    val spoken = orchestrator.researchToSpeech(tag, "kokoro:af_heart")
    val heard = orchestrator.transcribeSpeech(spoken.audio.bytes)
    output.resolve("pipeline.wav").writeBytes(spoken.audio.bytes)
    output.resolve("pipeline.txt").writeText("$input\n${added.transcript.text}\n${book.id} ${added.ingestedSource.id}\n${spoken.synthesizedText}\n${heard.text}")
    assertTrue(heard.text, heard.text.contains("compass", true))
  }

  @Test fun generatedClip() = runBlocking {
    val dir = output.resolve("frames").apply { mkdirs() }
    val movie = File("artifacts/service-proof/lighthouse.mp4")
    val decode = ProcessBuilder("ffmpeg", "-v", "error", "-y", "-i", movie.path,
      "-q:v", "2", dir.resolve("%02d.jpg").path).inheritIO().start()
    assertEquals(0, decode.waitFor())
    val inputs = (1..24).map { dir.resolve(it.toString().padStart(2, '0') + ".jpg").readBytes() }
    var index = 0
    var worst = 0.0
    val adapter = requireNotNull(registry.capabilityFor<VideoFrameTransformCapability>(ServiceKind.STREAMING_SWAP))
    val start = System.nanoTime()
    adapter.transform(registry.configFor(ServiceKind.STREAMING_SWAP), inputs.asFlow()).collect { bytes ->
      val input = inputs[index++]
      val before = ImageIO.read(input.inputStream())
      val after = ImageIO.read(bytes.inputStream())
      if (index == 1) {
        output.resolve("input.jpg").writeBytes(input)
        output.resolve("filtered.jpg").writeBytes(bytes)
      }
      assertEquals(before.width, after.width)
      assertEquals(before.height, after.height)
      var total = 0L
      for (x in 0 until before.width) for (y in 0 until before.height) {
        for (shift in 0..16 step 8) {
          val a = (before.getRGB(x,y) ushr shift) and 255
          val b = (after.getRGB(x,y) ushr shift) and 255
          total += kotlin.math.abs(a + b - 255)
        }
      }
      worst = maxOf(worst, total.toDouble() / (before.width * before.height * 3))
    }
    output.resolve("video.txt").writeText("$index frames, worst mean channel error $worst / 255, ${(System.nanoTime()-start)/1000000} ms including comparison")
    assertEquals(24, index)
    assertTrue(worst < 10)
  }
}
