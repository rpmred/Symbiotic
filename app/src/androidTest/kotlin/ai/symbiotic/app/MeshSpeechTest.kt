package ai.symbiotic.app

import ai.symbiotic.app.data.LocalNetworkAccess
import ai.symbiotic.core.contracts.mesh.*
import ai.symbiotic.core.host.Provider
import ai.symbiotic.core.peer.PeerDiscovery
import ai.symbiotic.core.workflow.measureSpeech
import android.net.wifi.WifiManager
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/** Opt in with an isolated proof APK and a disposable, unpaired Mac server. */
class MeshSpeechTest {
  @get:org.junit.Rule val proofPower = MeshProofPower()
  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val app = instrumentation.targetContext.applicationContext as SymbioticApplication
  private val graph = app.container
  private val mac = ExecutionLocation.PAIRED_MAC
  private val phone = ExecutionLocation.ON_DEVICE

  private val args = InstrumentationRegistry.getArguments()
  private val voice = args.getString("ttsId") ?: "phonon-31m-en"
  private val dir = app.filesDir.resolve("mesh-speech")

  private fun requireSameRun() {
    check(dir.resolve("run").readText() == args.getString("meshProof"))
  }

  @Before fun requireProofBuild() {
    assumeTrue("Run via scripts/check_paired_mac.sh", args.containsKey("meshProof"))
    check(app.packageName.endsWith(".proof"))
  }

  @Test fun pairAndGenerate() {
    val pin = requireNotNull(args.getString("macPin"))
    val port = requireNotNull(args.getString("macPort")).toInt()
    check(graph.pairedMac.peerName == null)
    dir.mkdirs()
    dir.resolve("run").writeText(requireNotNull(args.getString("meshProof")))
    for (name in listOf("peer", "interrupted", "recovery.json", "placement.json")) {
      val file = dir.resolve(name)
      check(!file.exists() || file.delete())
    }
    if (Build.VERSION.SDK_INT >= LocalNetworkAccess.ENFORCED_SINCE_API) {
      instrumentation.uiAutomation.grantRuntimePermission(app.packageName, LocalNetworkAccess.PERMISSION)
    }
    val lock = app.getSystemService(WifiManager::class.java).createMulticastLock("Symbiotic:mesh-test")
    lock.acquire()
    try {
      runBlocking {
        val peer = withTimeout(20_000) {
          PeerDiscovery.hosts().first { hosts -> hosts.any { it.port == port } }.single { it.port == port }
        }
        val challenge = graph.pairedMac.beginPairing(peer)
        val wrong = if (pin == "0000") "0001" else "0000"
        assertTrue(runCatching { graph.pairedMac.pair(challenge, wrong) }.exceptionOrNull() is IOException)
        assertNull(graph.pairedMac.peerName)
        graph.pairedMac.pair(challenge, pin)
        assertTrue(runCatching { graph.pairedMac.pair(challenge, pin) }.isFailure)
      }
    } finally {
      lock.release()
    }
    runBlocking {
      val rejected = graph.host.submit(GenerateText, prompt("park"), options(mac))
      assertEquals(RejectionCode.PRIVACY_VIOLATION, (rejected as Admission.Rejected).code)
      val first = remoteJob().orThrow()
      assertEquals(mac, first.receipt.location)
      assertTrue(first.value.text.isNotBlank())
      dir.resolve("peer").writeText(requireNotNull(first.receipt.peerId))
    }
  }

  // The runner stops the real peer after the first token. Reuse the same payload and key across processes.
  private suspend fun streamedJob() = graph.host.submit(
    GenerateText,
    GenerateTextInput(listOf(ChatMessage(ChatRole.USER,
      "Write a long story about an ocean voyage. Use at least five hundred words.")),
      maxOutputTokens = 384, sampling = Sampling.GREEDY),
    options(mac).copy(inlineScope = PrivacyScope.PAIRED_PEER_ALLOWED,
      idempotencyKey = "stream-${args.getString("meshProof")}"),
  )

  @Test fun losePeerDuringGeneration() = runBlocking {
    requireSameRun()
    val job = streamedJob().orThrow()
    dir.resolve("interrupted").writeText(job.id.value)
    withTimeout(60_000) {
      job.deltas().first { it.isNotBlank() }
      instrumentation.sendStatus(2, android.os.Bundle().apply { putString("stream", "MESH_FIRST_TOKEN") })
      val outcome = job.await()
      assertTrue("Expected a lost stream, got $outcome",
        outcome is Outcome.Failed && outcome.code == FailureCode.PEER_DISCONNECTED)
      assertFalse(graph.host.milestones(job.id).any { it.state == JobState.COMPLETED })
    }
  }

  @Test fun recoverInterruptedJobOnce() = runBlocking {
    requireSameRun()
    val job = streamedJob().orThrow()
    assertEquals(dir.resolve("interrupted").readText(), job.id.value)
    val result = withTimeout(120_000) { job.await().orThrow() }
    assertEquals(dir.resolve("peer").readText(), result.receipt.peerId)
    assertTrue(result.value.text.length > 100)
    val duplicate = streamedJob() as Admission.Accepted
    assertTrue(duplicate.attached)
    assertEquals(result.receipt, duplicate.handle.await().orThrow().receipt)
    val history = graph.host.milestones(job.id)
    assertTrue(history.any { it.state == JobState.FAILED })
    assertEquals(1, history.count { it.state == JobState.COMPLETED })
    assertTrue(result.receipt.attempt >= 2)
    dir.resolve("recovery.json").writeText(JSONObject(Json.encodeToString(result.receipt))
      .put("run", args.getString("meshProof")).put("build", BuildConfig.GIT_COMMIT)
      .put("history", org.json.JSONArray(Json.encodeToString(history))).toString(2))
  }

  @Test fun unavailableMacFailsWithoutLocalFallback() = runBlocking {
    requireSameRun()
    assertNotNull(graph.pairedMac.peerName)
    val result = remoteJob()
    assertEquals(FailureCode.NO_PROVIDER, (result as Outcome.Failed).code)
    assertNotNull(graph.pairedMac.peerName)
  }

  @Test fun reconnectAndCheckAnnouncements() {
    requireSameRun()
    try {
      runBlocking {
        withTimeout(600_000) {
          assertEquals(dir.resolve("peer").readText(), remoteJob().orThrow().receipt.peerId)
          graph.xybridAdapter.downloadModel(voice)
          graph.xybridAdapter.downloadModel("whisper-tiny-ggml")
          val checks = listOf(
            "garden" to "open today", "museum" to "closed tomorrow",
            "train" to "arrives early", "ferry" to "leaves tonight",
          ).map { (subject, facts) -> announcement(subject, facts) }
          assertTrue("See files/mesh-speech for measurements", checks.all { it })
        }
      }
    } finally {
      graph.pairedMac.forget()
    }
    assertNull(graph.pairedMac.peerName)
    runBlocking {
      assertTrue(graph.pairedMac.bundles().isEmpty())
      assertEquals(FailureCode.NO_PROVIDER, (remoteJob() as Outcome.Failed).code)
    }
  }

  @Test fun forgetInterruptedProof() {
    requireSameRun()
    graph.pairedMac.forget()
  }

  private suspend fun remoteJob() = withTimeout(60_000) {
    val allowed = options(mac).copy(inlineScope = PrivacyScope.PAIRED_PEER_ALLOWED)
    graph.host.submit(GenerateText, prompt("park"), allowed).orThrow().await()
  }

  private fun prompt(place: String, facts: String = "open today") = GenerateTextInput(
    listOf(ChatMessage(ChatRole.USER,
      "Make a public announcement about the ${if (place == "ferry") "island ferry" else place}. The news is: $facts. " +
        "Include the exact noun $place and the phrase $facts. Write one short English sentence. Use only these facts. Never add names or details.")),
    maxOutputTokens = 48, sampling = Sampling.GREEDY,
  )

  private fun options(location: ExecutionLocation) =
    RequestOptions("mesh-speech-test", UUID.randomUUID().toString(), allowedLocations = listOf(location))

  private suspend fun announcement(place: String, facts: String): Boolean {
    val report = JSONObject().put("buildCommit", BuildConfig.GIT_COMMIT).put("voice", voice)
    val owner = UUID.randomUUID().toString()

    suspend fun <I : Any, D : Any, O : Any> run(
      operation: Operation<I, D, O>, input: I, location: ExecutionLocation, model: String? = null,
    ): O {
      val scope = if (location == mac) PrivacyScope.PAIRED_PEER_ALLOWED else PrivacyScope.DEVICE_ONLY
      val route = graph.host.explain(operation.id, scope, listOf(location))
      val provider = route.providers.singleOrNull { model == null || it.bundle.assetId == model }
        ?: error("No unique provider for ${operation.id} / $model: ${route.rejected}")
      val request = options(location).copy(
        inlineScope = scope, modelPin = ModelPin(provider.bundle.digest, provider.plugin.pluginId),
      )
      val done = graph.host.submit(operation, input, request).orThrow().await().orThrow()
      val receipt = done.receipt
      assertEquals(location, receipt.location)
      assertEquals(provider.bundle.digest, receipt.bundleDigest)
      assertEquals(provider.plugin.pluginId, receipt.pluginId)
      assertEquals(scope, receipt.privacyScope)
      if (location == mac) assertEquals(dir.resolve("peer").readText(), receipt.peerId)
      report.put(operation.id, timing(provider, receipt))
      return done.value
    }

    try {
      val script = run(GenerateText, prompt(place, facts), mac).text.trim()
      report.put("script", script).put("run", args.getString("meshProof"))
      val speech = run(Synthesize, SynthesizeInput(script), phone, voice)
      val wav = graph.artifacts.readBytes(speech.audio)
      report.put("wavSha256", Digest.of(wav).sha256Hex)
      dir.resolve("$place.wav").writeBytes(wav)
      val audio = requireNotNull(WavAudio.decode(wav))
      val samples = ShortArray(audio.pcm16.size / 2)
      ByteBuffer.wrap(audio.pcm16).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
      val pcm = MonoResampler(audio.sampleRateHz, 1, 16_000).append(samples)
      val ref = graph.artifacts.putDerived(
        WavAudio.MIME_TYPE, listOf(speech.audio), owner, WavAudio(16_000, pcm).encode().inputStream(),
      )
      val heard = run(Transcribe, TranscribeInput(ref), phone, "whisper-tiny-ggml").text
      report.put("transcript", heard)
      val quality = measureSpeech(audio, script, heard, listOf(place) + facts.split(" "))
      report.put("quality", JSONObject(Json.encodeToString(quality)))
      val passed = quality.missingWords.isEmpty() && quality.wordErrorRate <= 0.25 &&
        quality.rms >= 0.005 && quality.fullScaleFraction < 0.001 && quality.durationMs in 1_000..12_000
      report.put("passed", passed)
      return passed
    } finally {
      dir.resolve("$place.json").writeText(report.toString(2))
      graph.artifacts.release(owner)
    }
  }

  private fun timing(provider: Provider, receipt: Receipt) = JSONObject()
    .put("job", receipt.jobId.value)
    .put("location", receipt.location.name)
    .put("runtime", receipt.pluginId)
    .put("backend", receipt.actualBackend)
    .put("model", receipt.bundleDigest.sha256Hex)
    .put("samples", provider.estimate.runSamples)
    .put("estimatedMs", provider.estimate.totalMs ?: JSONObject.NULL)
    .put("actualMs", receipt.totalMs)
    .put("warm", receipt.warmStart)
    .put("queueMs", receipt.queueWaitMs)
}
