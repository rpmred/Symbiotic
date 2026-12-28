package ai.symbiotic.runtime.llamacpp

import ai.symbiotic.core.contracts.mesh.ChatMessage
import ai.symbiotic.core.contracts.mesh.ChatRole
import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.EmbedText
import ai.symbiotic.core.contracts.mesh.EmbedTextInput
import ai.symbiotic.core.contracts.mesh.FailureCode
import ai.symbiotic.core.contracts.mesh.GenerateText
import ai.symbiotic.core.contracts.mesh.GenerateTextInput
import ai.symbiotic.core.contracts.mesh.JsonSchemas
import ai.symbiotic.core.contracts.mesh.Outcome
import ai.symbiotic.core.contracts.mesh.Sampling
import ai.symbiotic.core.contracts.mesh.orThrow
import ai.symbiotic.core.host.testing.options
import ai.symbiotic.core.host.testing.withHost
import ai.symbiotic.core.spi.BundleConstraints
import ai.symbiotic.core.spi.BundleFile
import ai.symbiotic.core.spi.BundleManifest
import ai.symbiotic.core.spi.BundleOrigin
import ai.symbiotic.core.spi.DeviceInfo
import ai.symbiotic.core.spi.FileRole
import ai.symbiotic.core.spi.InventorySource
import ai.symbiotic.core.spi.ProbeLevel
import ai.symbiotic.core.spi.ProbeVerdict
import ai.symbiotic.core.spi.VerifiedBundle
import kotlin.io.path.createTempDirectory
import kotlin.math.abs
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Runs the real JNI library and the real llama.cpp on a small random model. */
class LlamaCppPluginTest {
  private val dir = createTempDirectory("llama").toFile()
  private val weights = dir.resolve("tiny.gguf").also { TinyGguf.write(it) }
  private val manifest = BundleManifest(
    "tiny", "1", "qwen2", setOf(GenerateText.id, EmbedText.id), setOf("llama.cpp"),
    listOf(BundleFile(FileRole.WEIGHTS, weights.name, Digest.of(weights.readBytes()), weights.length())),
    "none", "test", "f32", 4_096, weights.length(), BundleConstraints(abis = listOf("test")),
  )
  private val bundle = VerifiedBundle(
    manifest.digest, "tiny", BundleOrigin.MANAGED, manifest.pluginIds, manifest.operations, weights.length(),
    weights.length(), dir, manifest,
  )
  private val plugin = LlamaCppPlugin(DeviceInfo("t", "t", "t", listOf("test"), 36, 1L shl 40), threads = 2)
  private val inventory = object : InventorySource {
    override val sourceId = "test"

    override suspend fun bundles() = listOf(bundle)
  }

  @After
  fun tearDown() {
    dir.deleteRecursively()
  }

  private fun ask(text: String, tokens: Int = 24, sampling: Sampling = Sampling(seed = 3), schema: JsonObject? = null) =
    GenerateTextInput(listOf(ChatMessage(ChatRole.USER, text)), tokens, 2_048, sampling, schema)

  @Test
  fun generationIsRepeatableAndKeepsNothingBetweenCalls() = withHost(listOf(plugin), listOf(inventory)) { host, _ ->
    val job = host.submit(GenerateText, ask("hello"), options("a")).orThrow()
    val first = job.await().orThrow()
    assertEquals(first.value.text, job.deltas().toList().joinToString("").trim())
    assertTrue(first.value.promptTokens!! > 5)
    assertTrue(first.value.outputTokens!! in 1..24)
    host.submit(GenerateText, ask("something else entirely"), options("b")).orThrow().await().orThrow()
    val again = host.submit(GenerateText, ask("hello"), options("c")).orThrow().await().orThrow()
    assertEquals(first.value.text, again.value.text)
    assertTrue(again.receipt.warmStart)
  }

  @Test
  fun aSchemaForcesValidJsonOutOfARandomModel() = withHost(listOf(plugin), listOf(inventory)) { host, _ ->
    val schema = Json.parseToJsonElement(
      """{"type":"object","additionalProperties":false,"required":["kind","items"],"properties":{
        "note":{"type":"string","maxLength":8},
        "kind":{"enum":["a \"quoted\" one","b"]},
        "items":{"type":"array","minItems":1,"maxItems":3,"items":{"type":"object","additionalProperties":false,
          "required":["n","ok"],"properties":{"n":{"type":"integer"},"ok":{"type":"boolean"},"x":{"type":"null"}}}}}}""",
    ) as JsonObject
    repeat(12) { seed ->
      val input = ask("json", tokens = 400, sampling = Sampling(temperature = 1.5f, topK = 0, topP = 1f, seed = seed), schema = schema)
      val value = host.submit(GenerateText, input, options("s$seed")).orThrow().await().orThrow().value
      assertEquals(null, JsonSchemas.problem(schema, value.structured!!))
    }
  }

  @Test
  fun cancellingStopsTheNativeLoop() = withHost(listOf(plugin), listOf(inventory)) { host, _ ->
    val endless = Json.parseToJsonElement("""{"type":"array","minItems":400,"items":{"type":"integer"}}""") as JsonObject
    val job = host.submit(GenerateText, ask("count", tokens = 1_900, schema = endless), options("x")).orThrow()
    job.deltas().first()
    job.cancel()
    assertTrue(job.await() is Outcome.Cancelled)
    host.submit(GenerateText, ask("next"), options("y")).orThrow().await().orThrow()
  }

  @Test
  fun embeddingsAreNormalisedAndDependOnTheText() = withHost(listOf(plugin), listOf(inventory)) { host, _ ->
    val (a, b, c) = host.submit(EmbedText, EmbedTextInput(listOf("one text", "another", "one text")), options("e"))
      .orThrow().await().orThrow().value.vectors
    assertEquals(a, c)
    assertNotEquals(a, b)
    assertTrue(abs(a.sumOf { (it * it).toDouble() } - 1) < 1e-4)
  }

  @Test
  fun anOversizedPromptFailsWithAReason() = withHost(listOf(plugin), listOf(inventory)) { host, _ ->
    val outcome = host.submit(GenerateText, ask("x".repeat(3_000)), options("big")).orThrow().await() as Outcome.Failed
    assertEquals(FailureCode.EXECUTION_FAILED, outcome.code)
    assertTrue(outcome.message, "the context holds 2048" in outcome.message)
  }

  @Test
  fun aFileThatIsNotGgufIsRefusedBeforeLoading() = runBlocking {
    weights.writeText("<html>")
    assertEquals(ProbeVerdict.Fail("tiny.gguf is not a GGUF file"), plugin.probe(bundle, ProbeLevel.STATIC))
  }

  @Test
  fun textCutInsideACharacterIsDecodedOnce() {
    val bytes = "a😀é".encodeToByteArray()
    val stream = Utf8Stream()
    val pieces = bytes.map { stream.append(byteArrayOf(it)) } + stream.finish()
    assertEquals("a😀é", pieces.joinToString(""))
    assertEquals("a", Utf8Stream().run { append(byteArrayOf('a'.code.toByte())) })
  }
}
