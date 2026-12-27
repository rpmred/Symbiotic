package ai.symbiotic.core.host

import ai.symbiotic.core.contracts.mesh.ChatMessage
import ai.symbiotic.core.contracts.mesh.ChatRole
import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.ExecutionLocation
import ai.symbiotic.core.contracts.mesh.GenerateText
import ai.symbiotic.core.contracts.mesh.GenerateTextInput
import ai.symbiotic.core.contracts.mesh.GenerateTextOutput
import ai.symbiotic.core.contracts.mesh.Operation
import ai.symbiotic.core.contracts.mesh.RequestOptions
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
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory

typealias TextHandler = suspend (prompt: String, emit: suspend (String) -> Unit, signal: CancelSignal) -> PluginResult<GenerateTextOutput>

/** An engine whose behaviour each test scripts. Loads and unloads are counted. */
open class ScriptedPlugin(
  override val pluginId: String,
  override val location: ExecutionLocation = ExecutionLocation.ON_DEVICE,
  override val supportedOperations: Set<String> = setOf(GenerateText.id),
  var probe: ProbeVerdict = ProbeVerdict.Pass,
  var handler: TextHandler = { prompt, _, _ -> text("$pluginId:$prompt") },
) : RuntimePlugin {
  val loads = AtomicInteger()
  val unloads = AtomicInteger()
  val runs = AtomicInteger()
  val concurrent = AtomicInteger()
  var maxConcurrent = 0

  override suspend fun probe(bundle: VerifiedBundle, level: ProbeLevel) = probe

  override suspend fun load(bundle: VerifiedBundle, config: LoadConfig): LoadedModel {
    loads.incrementAndGet()
    return Model(bundle)
  }

  private inner class Model(bundle: VerifiedBundle) : LoadedModel {
    override val bundleDigest = bundle.digest
    override val actualBackend = "scripted"
    override val estimatedFootprintBytes = bundle.footprintBytes

    @Suppress("UNCHECKED_CAST")
    override suspend fun <I : Any, D : Any, O : Any> execute(
      operation: Operation<I, D, O>,
      input: I,
      artifacts: ArtifactAccess,
      emitDelta: suspend (D) -> Unit,
      cancelSignal: CancelSignal,
    ): PluginResult<O> {
      runs.incrementAndGet()
      synchronized(this@ScriptedPlugin) { maxConcurrent = maxOf(maxConcurrent, concurrent.incrementAndGet()) }
      try {
        val prompt = (input as GenerateTextInput).messages.last().text
        return handler(prompt, { emitDelta(it as D) }, cancelSignal) as PluginResult<O>
      } finally {
        concurrent.decrementAndGet()
      }
    }

    override suspend fun unload() {
      unloads.incrementAndGet()
    }
  }
}

fun text(value: String): PluginResult<GenerateTextOutput> = PluginResult.Completed(GenerateTextOutput(value))

fun bundleFor(pluginId: String, operations: Set<String> = setOf(GenerateText.id), footprint: Long = 100, name: String = pluginId) =
  VerifiedBundle(
    digest = Digest.of("bundle-$name"),
    displayName = name,
    origin = BundleOrigin.MANAGED,
    pluginIds = setOf(pluginId),
    operations = operations,
    footprintBytes = footprint,
    diskBytes = footprint,
  )

class ListInventory(vararg bundles: VerifiedBundle) : InventorySource {
  override val sourceId = "test"
  val items = bundles.toMutableList()

  override suspend fun bundles() = items.toList()
}

fun prompt(text: String) = GenerateTextInput(listOf(ChatMessage(ChatRole.USER, text)))

fun options(key: String, caller: String = "test") = RequestOptions(callerId = caller, idempotencyKey = key)

fun tempDir(): File = createTempDirectory("symbiotic").toFile().apply { deleteOnExit() }
