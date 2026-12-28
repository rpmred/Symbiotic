package ai.symbiotic.core.providers

import ai.symbiotic.core.contracts.mesh.CancelDisposition
import ai.symbiotic.core.contracts.mesh.DetectScenes
import ai.symbiotic.core.contracts.mesh.DetectScenesInput
import ai.symbiotic.core.contracts.mesh.DetectScenesOutput
import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.FrameObservation
import ai.symbiotic.core.contracts.mesh.LumaFrame
import ai.symbiotic.core.contracts.mesh.Operation
import ai.symbiotic.core.contracts.mesh.SceneInterval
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
import kotlin.math.abs
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * Finds cuts from brightness alone: half from the histogram, which ignores motion, and half from
 * the per-pixel difference, which catches cuts between shots of similar brightness.
 */
class SceneDetectorPlugin : RuntimePlugin, InventorySource {
  override val pluginId = "symbiotic.scenes"
  override val sourceId = "built-in"
  override val supportedOperations = setOf(DetectScenes.id)

  private val bundle = VerifiedBundle(
    digest = Digest.ofParts(pluginId, "luma-histogram", "1"),
    displayName = "Scene detector 1",
    origin = BundleOrigin.BUILT_IN,
    pluginIds = setOf(pluginId),
    operations = supportedOperations,
    footprintBytes = 0,
    diskBytes = 0,
  )

  override suspend fun bundles() = listOf(bundle)

  override suspend fun probe(bundle: VerifiedBundle, level: ProbeLevel) = ProbeVerdict.Pass

  override suspend fun load(bundle: VerifiedBundle, config: LoadConfig): LoadedModel = Detector(bundle.digest)

  private class Detector(override val bundleDigest: Digest) : LoadedModel {
    override val actualBackend = "cpu"
    override val estimatedFootprintBytes = 0L

    @Suppress("UNCHECKED_CAST")
    override suspend fun <I : Any, D : Any, O : Any> execute(
      operation: Operation<I, D, O>,
      input: I,
      artifacts: ArtifactAccess,
      emitDelta: suspend (D) -> Unit,
      cancelSignal: CancelSignal,
    ): PluginResult<O> =
      detect(input as DetectScenesInput, artifacts, { emitDelta(it as D) }, cancelSignal) as PluginResult<O>

    private suspend fun detect(
      input: DetectScenesInput,
      artifacts: ArtifactAccess,
      emit: suspend (FrameObservation) -> Unit,
      signal: CancelSignal,
    ): PluginResult<DetectScenesOutput> {
      val observations = mutableListOf<FrameObservation>()
      var previous: LumaFrame? = null
      for (timed in input.frames) {
        if (signal.isCancelled) return PluginResult.Cancelled(CancelDisposition.STOPPED_CLEANLY)
        val frame = LumaFrame.decode(artifacts.read(timed.frame))
        val change = previous?.let { change(it, frame) } ?: 0f
        previous = frame
        FrameObservation(timed.timestampMs, change).also {
          observations += it
          emit(it)
        }
      }
      val cuts = listOf(0L) + observations.drop(1).filter { it.change >= input.threshold }.map { it.timestampMs }
      val scenes = (cuts + input.durationMs).zipWithNext { start, end -> SceneInterval(start, end) }
      val metadata = Json.encodeToString(ListSerializer(FrameObservation.serializer()), observations)
      return PluginResult.Completed(DetectScenesOutput(scenes, artifacts.write("application/json", metadata.encodeToByteArray())))
    }

    override suspend fun unload() = Unit

    private fun change(a: LumaFrame, b: LumaFrame): Float {
      if (a.width != b.width || a.height != b.height) return 1f
      val histogramA = IntArray(BINS)
      val histogramB = IntArray(BINS)
      var difference = 0L
      for (i in a.luma.indices) {
        val x = a.luma[i].toInt() and 0xff
        val y = b.luma[i].toInt() and 0xff
        histogramA[x * BINS / 256]++
        histogramB[y * BINS / 256]++
        difference += abs(x - y)
      }
      val pixels = a.luma.size.toFloat()
      val moved = histogramA.indices.sumOf { abs(histogramA[it] - histogramB[it]) } / (2 * pixels)
      return (moved + difference / (255 * pixels)) / 2
    }
  }

  private companion object {
    const val BINS = 32
  }
}
