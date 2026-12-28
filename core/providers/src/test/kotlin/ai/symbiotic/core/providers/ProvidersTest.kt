package ai.symbiotic.core.providers

import ai.symbiotic.core.contracts.AudioPayload
import ai.symbiotic.core.contracts.MediaGraphCapability
import ai.symbiotic.core.contracts.MediaGraphEvent
import ai.symbiotic.core.contracts.MediaJobSubmission
import ai.symbiotic.core.contracts.MediaOutputRef
import ai.symbiotic.core.contracts.MediaQueueStatus
import ai.symbiotic.core.contracts.ServiceHealth
import ai.symbiotic.core.contracts.ServiceKind
import ai.symbiotic.core.contracts.ServiceNodeConfig
import ai.symbiotic.core.contracts.ServiceReachability
import ai.symbiotic.core.contracts.SpeechRecognitionCapability
import ai.symbiotic.core.contracts.SpeechSynthesisCapability
import ai.symbiotic.core.contracts.SpeechSynthesisRequest
import ai.symbiotic.core.contracts.TranscriptResult
import ai.symbiotic.core.contracts.mesh.DetectScenes
import ai.symbiotic.core.contracts.mesh.DetectScenesInput
import ai.symbiotic.core.contracts.mesh.ExecutionLocation
import ai.symbiotic.core.contracts.mesh.FailureCode
import ai.symbiotic.core.contracts.mesh.GenerateImage
import ai.symbiotic.core.contracts.mesh.GenerateImageInput
import ai.symbiotic.core.contracts.mesh.GenerateVideo
import ai.symbiotic.core.contracts.mesh.GenerateVideoInput
import ai.symbiotic.core.contracts.mesh.LumaFrame
import ai.symbiotic.core.contracts.mesh.Outcome
import ai.symbiotic.core.contracts.mesh.PrivacyScope
import ai.symbiotic.core.contracts.mesh.SceneInterval
import ai.symbiotic.core.contracts.mesh.Synthesize
import ai.symbiotic.core.contracts.mesh.SynthesizeInput
import ai.symbiotic.core.contracts.mesh.TimedFrame
import ai.symbiotic.core.contracts.mesh.WavAudio
import ai.symbiotic.core.contracts.mesh.orThrow
import ai.symbiotic.core.contracts.mesh.putBytes
import ai.symbiotic.core.host.testing.LocalStubs
import ai.symbiotic.core.host.testing.options
import ai.symbiotic.core.host.testing.withHost
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProvidersTest {
  private class FakeVoicebox(var reachability: ServiceReachability = ServiceReachability.ONLINE) :
    SpeechSynthesisCapability, SpeechRecognitionCapability {
    override val kind = ServiceKind.VOICEBOX
    val calls = AtomicInteger()

    override suspend fun probe(config: ServiceNodeConfig) = ServiceHealth(kind, reachability)

    override suspend fun listVoices(config: ServiceNodeConfig) = error("not used")

    override suspend fun synthesize(config: ServiceNodeConfig, request: SpeechSynthesisRequest): AudioPayload {
      calls.incrementAndGet()
      return AudioPayload(WavAudio(24_000, ByteArray(48_000)).encode(), "audio/wav", null, kind)
    }

    override suspend fun transcribe(
      config: ServiceNodeConfig, audioBytes: ByteArray, fileName: String, mimeType: String, language: String?, model: String?,
    ) = TranscriptResult("remote", provider = kind)
  }

  private class FakeComfy : MediaGraphCapability {
    override val kind = ServiceKind.COMFY_UI
    val submitted = mutableListOf<String>()
    val interrupts = AtomicInteger()
    var ready = true
    var problem: String? = null
    var result = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10, 0)

    override suspend fun probe(config: ServiceNodeConfig) = ServiceHealth(kind, ServiceReachability.ONLINE)

    override suspend fun queueStatus(config: ServiceNodeConfig) = MediaQueueStatus(0, 0)

    override suspend fun submitWorkflow(config: ServiceNodeConfig, workflowJson: String, clientId: String): MediaJobSubmission {
      submitted += workflowJson
      return MediaJobSubmission("p")
    }

    override suspend fun fetchHistoryOutputs(config: ServiceNodeConfig, promptId: String): List<MediaOutputRef> {
      problem?.let { error(it) }
      return if (ready) listOf(MediaOutputRef("a", viewUrl = "")) else emptyList()
    }

    override suspend fun fetchAssetBytes(config: ServiceNodeConfig, ref: MediaOutputRef) = result

    override suspend fun uploadImage(config: ServiceNodeConfig, bytes: ByteArray, filename: String) = error("not used")

    override suspend fun interrupt(config: ServiceNodeConfig) {
      interrupts.incrementAndGet()
    }

    override fun observeEvents(config: ServiceNodeConfig, clientId: String): Flow<MediaGraphEvent> = emptyFlow()
  }

  private fun inventory(kind: ServiceKind) =
    ServiceInventory { mapOf(kind to ServiceNodeConfig(kind, "http://host:1")) }

  private val peerOk = listOf(ExecutionLocation.CONFIGURED_SERVICE, ExecutionLocation.ON_DEVICE)

  @Test
  fun aServiceGetsOnlySharedDataAndTheLocalVoiceCoversTheRest() {
    val voicebox = FakeVoicebox()
    val stub = LocalStubs()
    val plugins = listOf(RemoteSpeechPlugin(voicebox) { ServiceNodeConfig(ServiceKind.VOICEBOX, "http://host:1") }, stub)
    withHost(plugins, listOf(inventory(ServiceKind.VOICEBOX), stub)) { host, _ ->
      suspend fun run(key: String, scope: PrivacyScope) = host.submit(
        Synthesize, SynthesizeInput("hello"), options(key).copy(allowedLocations = peerOk, inlineScope = scope),
      ).orThrow().await().orThrow()
      val shared = run("1", PrivacyScope.PAIRED_PEER_ALLOWED)
      assertEquals("voicebox", shared.receipt.pluginId)
      assertEquals(1_000L, shared.value.durationMs)
      assertEquals("stub", run("2", PrivacyScope.DEVICE_ONLY).receipt.pluginId)
      voicebox.reachability = ServiceReachability.UNREACHABLE
      assertEquals("stub", run("3", PrivacyScope.PAIRED_PEER_ALLOWED).receipt.pluginId)
      assertEquals(1, voicebox.calls.get())
    }
  }

  @Test
  fun comfyRunsOnlyReviewedTemplates() {
    val comfy = FakeComfy()
    val plugin = ComfyTemplatePlugin(comfy, { ServiceNodeConfig(ServiceKind.COMFY_UI, "http://host:1") }, pollMs = 5)
    withHost(listOf(plugin), listOf(inventory(ServiceKind.COMFY_UI))) { host, _ ->
      suspend fun submit(key: String, input: GenerateImageInput) = host.submit(
        GenerateImage, input, options(key).copy(allowedLocations = peerOk, inlineScope = PrivacyScope.PAIRED_PEER_ALLOWED),
      ).orThrow()
      val bad = submit("1", GenerateImageInput("text-to-image", "cat", 1, mapOf("width" to "513"))).await() as Outcome.Failed
      assertTrue(bad.message.contains("steps of 8"))
      val unknown = submit("2", GenerateImageInput("text-to-image", "cat", 1, mapOf("lora" to "x"))).await() as Outcome.Failed
      assertEquals(FailureCode.EXECUTION_FAILED, unknown.code)
      assertTrue("Nothing was sent for a bad request", comfy.submitted.isEmpty())

      val tricky = "cat\"}, \"9\": {\"class_type\": \"Evil"
      val done = submit("3", GenerateImageInput("text-to-image", tricky, 42, mapOf("steps" to "5"))).await().orThrow()
      assertEquals("image/png", done.value.image.mimeType)
      val graph = Json.parseToJsonElement(comfy.submitted.single()).jsonObject
      assertEquals(7, graph.size)
      assertEquals(tricky, graph["2"]!!.jsonObject["inputs"]!!.jsonObject["text"]!!.jsonPrimitive.content)
      assertEquals("42", graph["5"]!!.jsonObject["inputs"]!!.jsonObject["seed"].toString())

      comfy.ready = false
      val slow = submit("4", GenerateImageInput("text-to-image", "dog", 1))
      while (comfy.submitted.size < 2) delay(5)
      slow.cancel()
      assertTrue(slow.await() is Outcome.Cancelled)
      assertEquals(1, comfy.interrupts.get())
    }
  }

  @Test
  fun comfyMakesVideosFromTheirOwnTemplate() {
    val comfy = FakeComfy()
    val plugin = ComfyTemplatePlugin(comfy, { ServiceNodeConfig(ServiceKind.COMFY_UI, "http://host:1") }, pollMs = 5)
    withHost(listOf(plugin), listOf(inventory(ServiceKind.COMFY_UI))) { host, _ ->
      suspend fun run(key: String, input: GenerateVideoInput) = host.submit(
        GenerateVideo, input, options(key).copy(allowedLocations = peerOk, inlineScope = PrivacyScope.PAIRED_PEER_ALLOWED),
      ).orThrow().await()
      val wrongKind = run("1", GenerateVideoInput("text-to-image", "waves", 1)) as Outcome.Failed
      assertTrue(wrongKind.message.contains("Known: text-to-video"))
      val badLength = run("2", GenerateVideoInput("text-to-video", "waves", 1, mapOf("frames" to "32"))) as Outcome.Failed
      assertTrue(badLength.message.contains("steps of 4"))
      assertTrue("Nothing was sent for a bad request", comfy.submitted.isEmpty())

      val stillImage = run("3", GenerateVideoInput("text-to-video", "waves", 1)) as Outcome.Failed
      assertTrue(stillImage.message.contains("does not fit"))

      comfy.result = byteArrayOf(0, 0, 0, 24) + "ftypisom".toByteArray() + ByteArray(8)
      val done = run("4", GenerateVideoInput("text-to-video", "waves", 42, mapOf("frames" to "49"))).orThrow()
      assertEquals("video/mp4", done.value.video.mimeType)
      assertEquals(ComfyTemplate.textToVideo.digest, done.value.templateDigest)
      val graph = Json.parseToJsonElement(comfy.submitted.last()).jsonObject
      fun inputs(node: String) = graph.getValue(node).jsonObject.getValue("inputs").jsonObject
      assertEquals("49", inputs("6")["length"].toString())
      assertEquals("waves", inputs("4")["text"]!!.jsonPrimitive.content)
      assertEquals("42", inputs("7")["seed"].toString())

      comfy.problem = "ComfyUI could not run the workflow: Out of memory"
      val failed = run("5", GenerateVideoInput("text-to-video", "waves", 1)) as Outcome.Failed
      assertTrue(failed.message, failed.message.contains("Out of memory"))
    }
  }

  @Test
  fun scenesSplitAtCutsAndIgnoreSmallMotion() {
    val detector = SceneDetectorPlugin()
    withHost(listOf(detector), listOf(detector)) { host, store ->
      val random = Random(3)
      val dark = ByteArray(64 * 36) { (30 + random.nextInt(20)).toByte() }
      val light = ByteArray(64 * 36) { (190 + random.nextInt(20)).toByte() }
      val frames = (0 until 10).map { i ->
        val base = if (i < 6) dark else light
        val jitter = ByteArray(base.size) { p -> (base[(p + i) % base.size]) }
        TimedFrame(i * 500L, store.putBytes(LumaFrame(64, 36, jitter).encode(), LumaFrame.MIME_TYPE, PrivacyScope.DEVICE_ONLY, "t"))
      }
      val result = host.submit(DetectScenes, DetectScenesInput(frames, 5_000), options("k")).orThrow().await().orThrow()
      assertEquals(listOf(SceneInterval(0, 3_000), SceneInterval(3_000, 5_000)), result.value.scenes)
      assertEquals(PrivacyScope.DEVICE_ONLY, result.value.metadata.privacyScope)
    }
  }

  @Test
  fun wavSurvivesARoundTripAndMixesStereo() {
    val pcm = byteArrayOf(1, 0, 2, 0, 3, 0)
    assertTrue(WavAudio.decode(WavAudio(16_000, pcm).encode())!!.pcm16.contentEquals(pcm))
    val stereo = WavAudio(8_000, byteArrayOf(10, 0, 20, 0, 30, 0, 50, 0)).encode().also { it[22] = 2 }
    assertTrue(WavAudio.decode(stereo)!!.pcm16.contentEquals(byteArrayOf(15, 0, 40, 0)))
  }
}
