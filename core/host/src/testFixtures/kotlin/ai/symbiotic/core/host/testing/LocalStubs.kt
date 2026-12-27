package ai.symbiotic.core.host.testing

import ai.symbiotic.core.contracts.mesh.ArtifactStore
import ai.symbiotic.core.contracts.mesh.EmbedText
import ai.symbiotic.core.contracts.mesh.EmbedTextInput
import ai.symbiotic.core.contracts.mesh.EmbedTextOutput
import ai.symbiotic.core.contracts.mesh.GenerateText
import ai.symbiotic.core.contracts.mesh.GenerateTextInput
import ai.symbiotic.core.contracts.mesh.GenerateTextOutput
import ai.symbiotic.core.contracts.mesh.JsonSchemas
import ai.symbiotic.core.contracts.mesh.MeshClient
import ai.symbiotic.core.contracts.mesh.Operation
import ai.symbiotic.core.contracts.mesh.RequestOptions
import ai.symbiotic.core.contracts.mesh.Synthesize
import ai.symbiotic.core.contracts.mesh.SynthesizeInput
import ai.symbiotic.core.contracts.mesh.SynthesizeOutput
import ai.symbiotic.core.contracts.mesh.Transcribe
import ai.symbiotic.core.contracts.mesh.TranscribeInput
import ai.symbiotic.core.contracts.mesh.TranscribeOutput
import ai.symbiotic.core.contracts.mesh.WavAudio
import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.PcmChunk
import ai.symbiotic.core.host.DeviceProfiles
import ai.symbiotic.core.host.FileArtifactStore
import ai.symbiotic.core.host.InferenceHost
import ai.symbiotic.core.host.SqlJobJournal
import ai.symbiotic.core.spi.ArtifactAccess
import ai.symbiotic.core.spi.BundleOrigin
import ai.symbiotic.core.spi.CancelSignal
import ai.symbiotic.core.spi.InventorySource
import ai.symbiotic.core.spi.LoadConfig
import ai.symbiotic.core.spi.LoadedModel
import ai.symbiotic.core.spi.PluginResult
import ai.symbiotic.core.spi.ProbeLevel
import ai.symbiotic.core.spi.ProbeVerdict
import ai.symbiotic.core.spi.RuntimePlugin
import ai.symbiotic.core.spi.VerifiedBundle
import ai.symbiotic.core.spi.read
import ai.symbiotic.core.spi.write
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Speech and text that work on made-up formats: audio bytes are the words themselves. */
class LocalStubs(
  var reply: suspend (GenerateTextInput, suspend (String) -> Unit, CancelSignal) -> String = { input, _, _ ->
    "You said: ${input.messages.last().text}"
  },
) : RuntimePlugin, InventorySource {
  override val pluginId = "stub"
  override val sourceId = "stub"
  override val supportedOperations = setOf(Transcribe.id, Synthesize.id, GenerateText.id, EmbedText.id)
  private val bundle = VerifiedBundle(
    Digest.of("stub"), "stub", BundleOrigin.BUILT_IN, setOf(pluginId), supportedOperations, 0, 0,
  )

  override suspend fun bundles() = listOf(bundle)

  override suspend fun probe(bundle: VerifiedBundle, level: ProbeLevel) = ProbeVerdict.Pass

  override suspend fun load(bundle: VerifiedBundle, config: LoadConfig): LoadedModel = object : LoadedModel {
    override val bundleDigest = bundle.digest
    override val actualBackend = "stub"
    override val estimatedFootprintBytes = 0L

    override suspend fun unload() = Unit

    @Suppress("UNCHECKED_CAST")
    override suspend fun <I : Any, D : Any, O : Any> execute(
      operation: Operation<I, D, O>,
      input: I,
      artifacts: ArtifactAccess,
      emitDelta: suspend (D) -> Unit,
      cancelSignal: CancelSignal,
    ): PluginResult<O> = when (input) {
      is TranscribeInput -> {
        val text = WavAudio.decode(artifacts.read(input.audio))!!.pcm16.decodeToString().trim()
        PluginResult.Completed(TranscribeOutput(text, transcript = artifacts.write("text/plain", text.encodeToByteArray())))
      }
      is SynthesizeInput -> {
        val pcm = input.text.padEnd(input.text.length + input.text.length % 2).encodeToByteArray()
        emitDelta(PcmChunk(16_000, pcm) as D)
        PluginResult.Completed(SynthesizeOutput(artifacts.write("audio/wav", WavAudio(16_000, pcm).encode()), 1, 16_000))
      }
      is GenerateTextInput -> {
        val text = reply(input, { emitDelta(it as D) }, cancelSignal)
        PluginResult.Completed(GenerateTextOutput(text, input.schema?.let { JsonSchemas.parseModelOutput(text) }))
      }
      is EmbedTextInput -> PluginResult.Completed(EmbedTextOutput(input.texts.map(::letterCounts)))
      else -> error("unexpected")
    } as PluginResult<O>
  }
}

private fun letterCounts(text: String): List<Float> =
  ('a'..'z').map { letter -> text.count { it.lowercaseChar() == letter }.toFloat() }

fun withHost(
  plugins: List<RuntimePlugin>,
  inventories: List<InventorySource>,
  pipelines: (MeshClient, ArtifactStore) -> List<RuntimePlugin> = { _, _ -> emptyList() },
  block: suspend CoroutineScope.(InferenceHost, FileArtifactStore) -> Unit,
) = runBlocking {
  val dir = createTempDirectory("providers").toFile()
  val store = FileArtifactStore(dir)
  val host = InferenceHost(
    store, SqlJobJournal(JdbcDatabase()), plugins, inventories, DeviceProfiles(null, "test"),
    pipelines = { pipelines(it, store) },
  )
  try {
    withTimeout(20_000) { block(host, store) }
  } finally {
    host.stop()
    dir.deleteRecursively()
  }
}

fun options(key: String) = RequestOptions(callerId = "test", idempotencyKey = key)

