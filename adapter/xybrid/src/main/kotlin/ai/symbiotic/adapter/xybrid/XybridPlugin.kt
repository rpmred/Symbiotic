package ai.symbiotic.adapter.xybrid

import ai.symbiotic.core.contracts.mesh.CancelDisposition
import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.FailureCode
import ai.symbiotic.core.contracts.mesh.Operation
import ai.symbiotic.core.contracts.mesh.Synthesize
import ai.symbiotic.core.contracts.mesh.SynthesizeInput
import ai.symbiotic.core.contracts.mesh.SynthesizeOutput
import ai.symbiotic.core.contracts.mesh.Transcribe
import ai.symbiotic.core.contracts.mesh.TranscribeInput
import ai.symbiotic.core.contracts.mesh.TranscribeOutput
import ai.symbiotic.core.contracts.mesh.WavAudio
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
import ai.xybrid.Envelope
import ai.xybrid.Xybrid
import ai.xybrid.XybridCancellationToken
import ai.xybrid.XybridEnvelope
import ai.xybrid.XybridEnvelopeKind
import ai.xybrid.XybridError
import ai.xybrid.XybridExecutionTarget
import ai.xybrid.XybridModel
import ai.xybrid.runOptions
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Speech models that the Xybrid SDK downloaded and verified, run only on this device. */
class XybridPlugin(private val runtime: XybridOnDeviceAdapter) : RuntimePlugin, InventorySource {
  private data class Known(val stamp: String, val digest: Digest, val operations: Set<String>)

  private val known = ConcurrentHashMap<String, Known>()

  override val pluginId = "xybrid"
  override val sourceId = "xybrid"
  override val supportedOperations = setOf(Transcribe.id, Synthesize.id)

  override suspend fun bundles(): List<VerifiedBundle> = withContext(Dispatchers.IO) {
    runtime.ensureInitialized()
    Xybrid.extractedModelIds().mapNotNull { id ->
      val directory = Xybrid.cachedModelPath(id)?.let(::File)?.let { if (it.isDirectory) it else it.parentFile }
        ?: return@mapNotNull null
      val files = directory.walkTopDown().filter { it.isFile }.sortedBy { it.path }.toList()
      val stamp = files.joinToString("|") { "${it.path}:${it.length()}:${it.lastModified()}" }
      // Hashing is slow, so it repeats only when a file changed.
      val model = known[id]?.takeIf { it.stamp == stamp } ?: Known(stamp, digest(id, directory, files), operations(directory))
        .also { known[id] = it }
      if (model.operations.isEmpty()) return@mapNotNull null
      val bytes = files.sumOf { it.length() }
      VerifiedBundle(
        digest = model.digest,
        displayName = "Xybrid $id",
        origin = BundleOrigin.SDK_MANAGED,
        pluginIds = setOf(pluginId),
        operations = model.operations,
        footprintBytes = bytes,
        diskBytes = bytes,
        assetId = id,
      )
    }
  }

  private fun digest(id: String, directory: File, files: List<File>): Digest = Digest.ofParts(
    id, *files.flatMap { file -> listOf(file.relativeTo(directory).path, file.inputStream().use { Digest.of(it).sha256Hex }) }.toTypedArray(),
  )

  /** The SDK reports a model's purpose only after loading it, so this reads the steps in its metadata. */
  private fun operations(directory: File): Set<String> {
    val metadata = directory.resolve("model_metadata.json").takeIf { it.isFile }?.readText() ?: return emptySet()
    return when {
      "TTSAudioEncode" in metadata -> setOf(Synthesize.id)
      "CTCDecode" in metadata || "WhisperDecode" in metadata -> setOf(Transcribe.id)
      else -> emptySet()
    }
  }

  override suspend fun probe(bundle: VerifiedBundle, level: ProbeLevel): ProbeVerdict = withContext(Dispatchers.IO) {
    runtime.ensureInitialized()
    when {
      Xybrid.isSpeculativeCloudEnabled -> ProbeVerdict.Fail("Xybrid's cloud fallback is on")
      bundle.assetId?.let { Xybrid.hasCachedModelData(it) } != true -> ProbeVerdict.Fail("The model is no longer on this device")
      else -> ProbeVerdict.Pass
    }
  }

  override suspend fun load(bundle: VerifiedBundle, config: LoadConfig): LoadedModel = withContext(Dispatchers.IO) {
    runtime.ensureInitialized()
    val model = Xybrid.model(requireNotNull(bundle.assetId)).load()
    if (model.isCloudServing()) {
      model.close()
      error("Xybrid would run this model in the cloud")
    }
    Loaded(bundle, model)
  }

  private class Loaded(bundle: VerifiedBundle, private val model: XybridModel) : LoadedModel {
    override val bundleDigest = bundle.digest
    override val actualBackend = "Xybrid on device"
    override val estimatedFootprintBytes = bundle.footprintBytes

    override suspend fun unload() = withContext(Dispatchers.IO) {
      model.unload()
      model.close()
    }

    @Suppress("UNCHECKED_CAST")
    override suspend fun <I : Any, D : Any, O : Any> execute(
      operation: Operation<I, D, O>,
      input: I,
      artifacts: ArtifactAccess,
      emitDelta: suspend (D) -> Unit,
      cancelSignal: CancelSignal,
    ): PluginResult<O> = when (input) {
      is TranscribeInput -> run(Envelope.audio(artifacts.read(input.audio), 16_000u, 1u), cancelSignal) { output ->
        val text = (output.kind as? XybridEnvelopeKind.Text)?.text ?: return@run null
        TranscribeOutput(text, language = input.languageHint, transcript = artifacts.write("text/plain", text.encodeToByteArray()))
      }
      is SynthesizeInput -> {
        val voice = input.voiceId
        val request = if (voice == null) Envelope.text(input.text) else Envelope.text(input.text, voice, input.speed.toDouble())
        run(request, cancelSignal) { output ->
          val pcm = (output.kind as? XybridEnvelopeKind.Audio)?.bytes ?: return@run null
          val rate = output.metadata.firstOrNull { it.key == "sample_rate" }?.value?.toIntOrNull() ?: DEFAULT_SAMPLE_RATE
          val wav = WavAudio.decode(pcm) ?: WavAudio(rate, pcm)
          SynthesizeOutput(artifacts.write(WavAudio.MIME_TYPE, wav.encode()), wav.durationMs, wav.sampleRateHz)
        }
      }
      else -> error("Unsupported operation ${operation.id}")
    } as PluginResult<O>

    private suspend fun <T : Any> run(
      request: XybridEnvelope,
      signal: CancelSignal,
      read: suspend (XybridEnvelope) -> T?,
    ): PluginResult<T> = withContext(Dispatchers.IO) {
      XybridCancellationToken().use { token ->
        signal.onCancel { token.cancel() }.use {
          try {
            val result = model.run(request, runOptions(fallbackToCloud = false), token)
            when {
              signal.isCancelled -> PluginResult.Cancelled(CancelDisposition.STOPPED_CLEANLY)
              result.executionTarget != XybridExecutionTarget.LOCAL ->
                PluginResult.Failed(FailureCode.EXECUTION_FAILED, "Xybrid ran the request in the cloud", transient = false)
              else -> read(result.envelope)?.let { PluginResult.Completed(it) }
                ?: PluginResult.Failed(FailureCode.INVALID_OUTPUT, "Xybrid returned ${result.outputType}", transient = false)
            }
          } catch (e: XybridError) {
            if (signal.isCancelled) {
              PluginResult.Cancelled(CancelDisposition.STOPPED_CLEANLY)
            } else {
              PluginResult.Failed(FailureCode.EXECUTION_FAILED, e.message ?: "Xybrid failed", transient = false)
            }
          }
        }
      }
    }
  }

  private companion object {
    const val DEFAULT_SAMPLE_RATE = 24_000
  }
}
