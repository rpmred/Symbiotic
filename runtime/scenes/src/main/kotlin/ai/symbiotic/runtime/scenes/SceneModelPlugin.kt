package ai.symbiotic.runtime.scenes

import ai.symbiotic.core.contracts.mesh.CancelDisposition
import ai.symbiotic.core.contracts.mesh.DetectScenes
import ai.symbiotic.core.contracts.mesh.DetectScenesInput
import ai.symbiotic.core.contracts.mesh.DetectScenesOutput
import ai.symbiotic.core.contracts.mesh.FrameObservation
import ai.symbiotic.core.contracts.mesh.LumaFrame
import ai.symbiotic.core.contracts.mesh.Operation
import ai.symbiotic.core.contracts.mesh.SceneInterval
import ai.symbiotic.core.spi.ArtifactAccess
import ai.symbiotic.core.spi.CancelSignal
import ai.symbiotic.core.spi.DeviceInfo
import ai.symbiotic.core.spi.FileRole
import ai.symbiotic.core.spi.LoadConfig
import ai.symbiotic.core.spi.LoadedModel
import ai.symbiotic.core.spi.PluginResult
import ai.symbiotic.core.spi.ProbeLevel
import ai.symbiotic.core.spi.ProbeVerdict
import ai.symbiotic.core.spi.RuntimePlugin
import ai.symbiotic.core.spi.VerifiedBundle
import ai.symbiotic.core.spi.read
import ai.symbiotic.core.spi.write
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.tensorflow.lite.Interpreter

/**
 * Finds cuts by what the frames show. A small vision model turns each frame into a vector, and a new
 * scene starts where neighbouring vectors point in different directions. Unlike a comparison of
 * brightness, this ignores flashes and catches a cut between two equally bright shots.
 */
class SceneModelPlugin(private val device: DeviceInfo) : RuntimePlugin {
  override val pluginId = PLUGIN_ID
  override val supportedOperations = setOf(DetectScenes.id)

  override suspend fun probe(bundle: VerifiedBundle, level: ProbeLevel): ProbeVerdict {
    val problem = bundle.manifest?.let { device.problemWith(it.constraints) }
    return when {
      problem != null -> ProbeVerdict.Fail(problem)
      bundle.file(FileRole.WEIGHTS)?.isFile != true -> ProbeVerdict.Fail("The model file is missing")
      else -> ProbeVerdict.Pass
    }
  }

  override suspend fun load(bundle: VerifiedBundle, config: LoadConfig): LoadedModel = withContext(Dispatchers.Default) {
    val file = checkNotNull(bundle.file(FileRole.WEIGHTS)) { "The model file is missing" }
    val embedder = Embedder(Interpreter(file, Interpreter.Options().setNumThreads(THREADS)))
    try {
      embedder.check()
    } catch (e: Throwable) {
      embedder.close()
      throw e
    }
    SceneModel(bundle, embedder)
  }

  private class SceneModel(bundle: VerifiedBundle, private val embedder: Embedder) : LoadedModel {
    override val bundleDigest = bundle.digest
    override val actualBackend = "LiteRT CPU ($THREADS threads)"
    override val estimatedFootprintBytes = bundle.footprintBytes

    @Suppress("UNCHECKED_CAST")
    override suspend fun <I : Any, D : Any, O : Any> execute(
      operation: Operation<I, D, O>,
      input: I,
      artifacts: ArtifactAccess,
      emitDelta: suspend (D) -> Unit,
      cancelSignal: CancelSignal,
    ): PluginResult<O> = withContext(Dispatchers.Default) {
      detect(input as DetectScenesInput, artifacts, { emitDelta(it as D) }, cancelSignal)
    } as PluginResult<O>

    private suspend fun detect(
      input: DetectScenesInput,
      artifacts: ArtifactAccess,
      emit: suspend (FrameObservation) -> Unit,
      signal: CancelSignal,
    ): PluginResult<DetectScenesOutput> {
      val observations = mutableListOf<FrameObservation>()
      var previous: FloatArray? = null
      for (timed in input.frames) {
        if (signal.isCancelled) return PluginResult.Cancelled(CancelDisposition.STOPPED_CLEANLY)
        val vector = embedder.embed(LumaFrame.decode(artifacts.read(timed.frame)))
        val change = previous?.let { difference(it, vector) } ?: 0f
        previous = vector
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

    override suspend fun unload() = embedder.close()
  }

  private class Embedder(private val interpreter: Interpreter) : AutoCloseable {
    private val shape = interpreter.getInputTensor(0).shape()
    private val output = Array(1) { FloatArray(interpreter.getOutputTensor(0).shape().last()) }

    init {
      require(shape.size == 4 && shape[0] == 1 && shape[3] == 3) { "Expected a model that reads one RGB picture" }
    }

    fun embed(frame: LumaFrame): FloatArray {
      val (_, height, width, channels) = shape
      val pixels = ByteBuffer.allocateDirect(height * width * channels * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
      for (y in 0 until height) {
        for (x in 0 until width) {
          val luma = frame.luma[y * frame.height / height * frame.width + x * frame.width / width].toInt() and 0xff
          repeat(channels) { pixels.putFloat(luma / 255f) }
        }
      }
      pixels.rewind()
      interpreter.run(pixels, output)
      return output[0].copyOf()
    }

    /** A damaged model or a broken build of the engine tends to answer the same for everything. */
    fun check() {
      val stripes = LumaFrame(64, 64, ByteArray(64 * 64) { if (it / 8 % 2 == 0) 0 else -1 })
      val gradient = LumaFrame(64, 64, ByteArray(64 * 64) { (it / 64 * 4).toByte() })
      val vector = embed(stripes)
      check(vector.all { it.isFinite() } && vector.any { it != 0f }) { "The vision model returned no usable numbers" }
      check(difference(vector, embed(stripes)) < 0.01f) { "The vision model is not repeatable" }
      check(difference(vector, embed(gradient)) > 0.1f) { "The vision model cannot tell two pictures apart" }
    }

    override fun close() = interpreter.close()
  }

  companion object {
    const val PLUGIN_ID = "litert.scenes"
    private const val THREADS = 2

    /**
     * 0 for the same direction and 1 for unrelated ones. A moving camera alone gives a distance of up
     * to about 0.3 and unrelated shots start near 0.55. The power puts the default threshold of
     * [DetectScenesInput] halfway between them.
     */
    internal fun difference(a: FloatArray, b: FloatArray): Float {
      var dot = 0f
      var lengthA = 0f
      var lengthB = 0f
      for (i in a.indices) {
        dot += a[i] * b[i]
        lengthA += a[i] * a[i]
        lengthB += b[i] * b[i]
      }
      val distance = (1 - dot / sqrt(lengthA * lengthB)).coerceIn(0f, 1f)
      return distance * sqrt(distance)
    }
  }
}
