package ai.symbiotic.app

import ai.symbiotic.core.contracts.mesh.*
import ai.symbiotic.core.host.ModelKey
import ai.symbiotic.core.host.install.StarterCatalog
import ai.symbiotic.core.spi.BundleManifest
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID

/** Physical-device checks. Only the calibration samples are pinned. Decisions use the normal host. */
class MeshRuntimeTest {
  @get:org.junit.Rule val proofPower = MeshProofPower()
  private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as SymbioticApplication
  private val graph = app.container
  private val host = graph.host
  private val lite = StarterCatalog.qwen3LiteRt
  private val gguf = StarterCatalog.qwen25Gguf
  private val cpu = StarterCatalog.LITERT_LM_PLUGIN
  private val gpu = StarterCatalog.LITERT_LM_GPU_PLUGIN
  private val llama = StarterCatalog.LLAMA_CPP_PLUGIN
  private val phone = ExecutionLocation.ON_DEVICE
  private val mac = ExecutionLocation.PAIRED_MAC
  private val allowed = PrivacyScope.PAIRED_PEER_ALLOWED
  private val run = InstrumentationRegistry.getArguments().getString("meshProof")
  private val dir = app.filesDir.resolve("mesh-speech")

  @Before fun onlyProof() {
    assumeTrue(run != null)
    check(app.packageName.endsWith(".proof"))
    dir.mkdirs()
  }

  private fun request() = RequestOptions("mesh-runtime", UUID.randomUUID().toString())

  private suspend fun generate(prompt: String, options: RequestOptions, tokens: Int = 32): Outcome.Success<GenerateTextOutput> {
    val input = GenerateTextInput(listOf(ChatMessage(ChatRole.USER, prompt)), tokens, sampling = Sampling.GREEDY)
    val job = host.submit(GenerateText, input, options).orThrow()
    return try {
      withTimeout(120_000) { job.await().orThrow() }
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
      job.cancel()
      throw cancelled
    }
  }

  private suspend fun verify(manifest: BundleManifest) {
    graph.installer.ensureInstalled(manifest.digest)
    val bundle = graph.installer.bundles().single { it.digest == manifest.digest }
    for (spec in manifest.files) {
      val file = requireNotNull(bundle.directory).resolve(spec.name)
      assertEquals(spec.byteSize, file.length())
      assertEquals(spec.sha256, file.inputStream().use { Digest.of(it) })
    }
  }

  private fun report() = JSONObject().put("run", run).put("build", BuildConfig.GIT_COMMIT)
  private fun save(name: String, data: JSONObject) = dir.resolve("$name.json").writeText(data.toString(2))

  @Test fun installVerifySwitchUnload() = runBlocking {
    val results = JSONArray()
    val previous = graph.profiles.defaultFor(GenerateText.id)
    try {
      verify(lite)
      verify(gguf)
      val cases = listOf(Triple(lite, "France", "Paris"), Triple(gguf, "Japan", "Tokyo"), Triple(lite, "Italy", "Rome|Roma"))
      for ((model, country, expected) in cases) {
        host.activate(GenerateText.id, model.digest).getOrThrow()
        val done = generate("What is the capital of $country? Reply with just the city.", request())
        val receipt = done.receipt
        results.put(JSONObject(Json.encodeToString(receipt)).put("answer", done.value.text))
        assertEquals(phone, receipt.location)
        assertEquals(model.digest, receipt.bundleDigest)
        assertTrue(receipt.pluginId in model.pluginIds)
        assertTrue(done.value.text, Regex("(?i)\\b($expected)\\b").containsMatchIn(done.value.text))
      }
      assertTrue(host.evictIdleModels() > 0)
      assertTrue(host.residentModels().isEmpty())
    } finally {
      graph.profiles.setDefault(GenerateText.id, previous)
      save("lifecycle", report().put("jobs", results).put("residentAfter", host.residentModels().size))
    }
  }

  @Test fun automaticPlacement() = runBlocking {
    check(dir.resolve("run").readText() == run)
    val previous = graph.profiles.defaultFor(GenerateText.id)
    val measurements = JSONArray()
    val result = report().put("trials", measurements)
    val prompt = "Write a detailed story of at least two hundred words about a lighthouse in a storm."
    val options = request().copy(allowedLocations = listOf(phone, mac), inlineScope = allowed)
    try {
      graph.profiles.setDefault(GenerateText.id, null)
      host.evictIdleModels()
      val peer = graph.pairedMac.bundles().single()
      val candidates = listOf(
        ModelKey(cpu, lite.digest), ModelKey(gpu, lite.digest),
        ModelKey(llama, gguf.digest), ModelKey(graph.pairedMac.pluginId, peer.digest),
      )
      for (key in candidates) {
        // Start a fresh workload sample in the isolated proof app. Short smoke jobs skew the median.
        graph.profiles.beginCalibration(key)
        val location = if (key.pluginId == graph.pairedMac.pluginId) mac else phone
        val trial = request().copy(
          modelPin = ModelPin(key.bundleDigest, key.pluginId), allowedLocations = listOf(location),
          inlineScope = if (location == mac) allowed else PrivacyScope.DEVICE_ONLY,
        )
        try {
          repeat(3) {
            val done = generate(prompt, trial.copy(idempotencyKey = UUID.randomUUID().toString()), 192)
            val receipt = done.receipt
            measurements.put(JSONObject(Json.encodeToString(receipt)))
            assertEquals(key.pluginId, receipt.pluginId)
            if (key.pluginId == gpu) assertEquals("LiteRT GPU", receipt.actualBackend)
            assertEquals(key.bundleDigest, receipt.bundleDigest)
            assertEquals(location, receipt.location)
            assertTrue(done.value.text, done.value.text.length > 80)
          }
        } catch (failure: JobFailedException) {
          if (key.pluginId != gpu || failure.outcome !is Outcome.Failed) throw failure
          // Keep the failure visible even when the CPU can serve the same weights.
          result.put("gpuFailure", failure.message)
          check(graph.profiles.profile(key).usable != true)
        } finally {
          host.evictIdleModels()
          save("placement", result)
        }
      }
      val locals = host.explain(GenerateText.id, allowed, listOf(phone)).providers
      val remote = host.explain(GenerateText.id, allowed, listOf(mac)).providers.single()
      check(locals.any { it.plugin.pluginId == cpu } && locals.any { it.plugin.pluginId == llama })
      val predictions = JSONObject()
      for (provider in locals + remote) {
        check(provider.estimate.runSamples >= 2)
        predictions.put(provider.plugin.pluginId, requireNotNull(provider.estimate.totalMs))
      }
      result.put("estimatedMs", predictions)
      val best = locals.minBy { predictions.getLong(it.plugin.pluginId) }
      val local = generate(prompt, options, 192).receipt
      result.put("automaticLocal", JSONObject(Json.encodeToString(local)))
      assertEquals(phone, local.location)
      assertEquals(best.plugin.pluginId, local.pluginId)
      assertEquals(best.bundle.digest, local.bundleDigest)
      host.evictIdleModels()

      // Derive a budget strictly between measured cold estimates. Never inject timings into the scheduler.
      val localMs = host.explain(GenerateText.id, allowed, listOf(phone)).providers.minOf {
        requireNotNull(it.estimate.totalMs)
      }
      result.put("fastestColdLocalMs", localMs)
      val remoteMs = predictions.getLong(remote.plugin.pluginId)
      check(remoteMs < localMs) { "No measured offload window: local $localMs ms, Mac $remoteMs ms" }
      val budget = remoteMs + (localMs - remoteMs) * 3 / 4
      result.put("deadlineBudgetMs", budget)
      val deadline = System.currentTimeMillis() + budget
      result.put("deadlineMs", deadline)
      val routed = generate(prompt, options.copy(idempotencyKey = UUID.randomUUID().toString(), deadlineMs = deadline), 192)
      result.put("automaticMac", JSONObject(Json.encodeToString(routed.receipt)))
      assertEquals(mac, routed.receipt.location)
      assertTrue(routed.receipt.placementReason.contains("deadline"))
      assertEquals(dir.resolve("peer").readText(), routed.receipt.peerId)
      assertTrue(routed.receipt.completedAtMs <= deadline)
    } finally {
      graph.profiles.setDefault(GenerateText.id, previous)
      save("placement", result)
    }
  }
}
