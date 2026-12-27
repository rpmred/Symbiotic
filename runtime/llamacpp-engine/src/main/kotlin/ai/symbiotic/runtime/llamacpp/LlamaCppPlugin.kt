package ai.symbiotic.runtime.llamacpp

import ai.symbiotic.core.contracts.mesh.CancelDisposition
import ai.symbiotic.core.contracts.mesh.EmbedText
import ai.symbiotic.core.contracts.mesh.EmbedTextInput
import ai.symbiotic.core.contracts.mesh.EmbedTextOutput
import ai.symbiotic.core.contracts.mesh.FailureCode
import ai.symbiotic.core.contracts.mesh.FinishReason
import ai.symbiotic.core.contracts.mesh.GenerateText
import ai.symbiotic.core.contracts.mesh.GenerateTextInput
import ai.symbiotic.core.contracts.mesh.GenerateTextOutput
import ai.symbiotic.core.contracts.mesh.JsonSchemas
import ai.symbiotic.core.contracts.mesh.Operation
import ai.symbiotic.core.contracts.mesh.ReasoningFilter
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
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** GGUF models on the CPU. Generation stops between graph nodes, so it can run in the main process. */
class LlamaCppPlugin(
  private val device: DeviceInfo,
  private val threads: Int,
  /** Explains why this CPU cannot run the library, which would otherwise crash the process. */
  private val cpuProblem: () -> String? = { null },
) : RuntimePlugin {
  private val library = lazy { System.loadLibrary(LlamaNative.LIBRARY) }

  override val pluginId = "llama.cpp"
  override val supportedOperations = setOf(GenerateText.id, EmbedText.id)

  override suspend fun probe(bundle: VerifiedBundle, level: ProbeLevel): ProbeVerdict {
    val manifest = bundle.manifest ?: return ProbeVerdict.Fail("The bundle has no manifest")
    val file = bundle.file(FileRole.WEIGHTS) ?: return ProbeVerdict.Fail("The bundle has no weights")
    val problem = cpuProblem() ?: device.problemWith(manifest.constraints) ?: withContext(Dispatchers.IO) { fileProblem(file) }
    return if (problem == null) ProbeVerdict.Pass else ProbeVerdict.Fail(problem)
  }

  private fun fileProblem(file: File): String? {
    if (!file.isFile) return "${file.name} is missing"
    val magic = file.inputStream().use { input -> ByteArray(4).also { input.read(it) } }
    return if (magic.decodeToString() == "GGUF") null else "${file.name} is not a GGUF file"
  }

  override suspend fun load(bundle: VerifiedBundle, config: LoadConfig): LoadedModel {
    val file = requireNotNull(bundle.file(FileRole.WEIGHTS)) { "The bundle has no weights" }
    val handle = withContext(Dispatchers.IO + NonCancellable) {
      library.value
      LlamaNative.loadModel(file.path.encodeToByteArray())
    }
    return Model(bundle, handle, bundle.manifest?.maxContextTokens ?: 2_048)
  }

  private inner class Model(bundle: VerifiedBundle, private var handle: Long, private val contextLimit: Int) : LoadedModel {
    override val bundleDigest = bundle.digest
    override val actualBackend = "CPU ($threads threads)"
    override val estimatedFootprintBytes = bundle.footprintBytes
    private val lock = Mutex()

    override suspend fun unload() = lock.withLock {
      if (handle != 0L) LlamaNative.freeModel(handle)
      handle = 0L
    }

    @Suppress("UNCHECKED_CAST")
    override suspend fun <I : Any, D : Any, O : Any> execute(
      operation: Operation<I, D, O>,
      input: I,
      artifacts: ArtifactAccess,
      emitDelta: suspend (D) -> Unit,
      cancelSignal: CancelSignal,
    ): PluginResult<O> = lock.withLock {
      check(handle != 0L) { "The model is unloaded" }
      // Native code reads this on every graph node.
      val flag = ByteBuffer.allocateDirect(Int.SIZE_BYTES).order(ByteOrder.nativeOrder())
      withContext(Dispatchers.IO) {
        cancelSignal.onCancel { flag.putInt(0, 1) }.use {
          try {
            when (input) {
              is GenerateTextInput -> generate(input, flag) { emitDelta(it as D) }
              is EmbedTextInput -> embed(input, flag) { emitDelta(it as D) }
              else -> error("Unsupported operation ${operation.id}")
            } as PluginResult<O>
          } catch (e: CancellationException) {
            if (!cancelSignal.isCancelled) throw e
            PluginResult.Cancelled(CancelDisposition.STOPPED_CLEANLY)
          } catch (e: OutOfMemoryError) {
            PluginResult.Failed(FailureCode.OUT_OF_MEMORY, e.message ?: "Out of memory", transient = true)
          } catch (e: IllegalStateException) {
            PluginResult.Failed(FailureCode.EXECUTION_FAILED, e.message ?: "llama.cpp failed", transient = false)
          }
        }
      }
    }

    private suspend fun generate(
      input: GenerateTextInput,
      flag: ByteBuffer,
      emit: suspend (String) -> Unit,
    ): PluginResult<GenerateTextOutput> {
      val generation = LlamaNative.startGeneration(
        handle,
        Array(input.messages.size) { input.messages[it].role.name.lowercase().encodeToByteArray() },
        Array(input.messages.size) { input.messages[it].text.encodeToByteArray() },
        minOf(input.contextTokens, contextLimit),
        input.maxOutputTokens,
        input.sampling.temperature,
        input.sampling.topK,
        input.sampling.topP,
        input.sampling.seed,
        input.schema?.let { JsonGrammar.of(it).encodeToByteArray() },
        threads,
        flag,
      )
      try {
        val text = StringBuilder()
        val decoder = Utf8Stream()
        val filter = ReasoningFilter()
        while (true) {
          val bytes = LlamaNative.nextToken(generation)
          val piece = if (bytes == null) filter.append(decoder.finish()) + filter.finish() else filter.append(decoder.append(bytes))
          if (piece.isNotEmpty()) {
            text.append(piece)
            emit(piece)
          }
          if (bytes == null) break
        }
        val (promptTokens, outputTokens, ended) = LlamaNative.generationStats(generation)
        val clean = text.toString().trim()
        return PluginResult.Completed(
          GenerateTextOutput(
            clean,
            structured = input.schema?.let { JsonSchemas.parseModelOutput(clean) },
            finishReason = if (ended == 1) FinishReason.STOP else FinishReason.LENGTH,
            promptTokens = promptTokens,
            outputTokens = outputTokens,
          ),
        )
      } finally {
        LlamaNative.endGeneration(generation)
      }
    }

    private suspend fun embed(
      input: EmbedTextInput,
      flag: ByteBuffer,
      emit: suspend (Int) -> Unit,
    ): PluginResult<EmbedTextOutput> {
      val vectors = input.texts.mapIndexed { i, text ->
        LlamaNative.embed(handle, text.encodeToByteArray(), minOf(MAX_EMBED_TOKENS, contextLimit), threads, flag)
          .toList().also { emit(i + 1) }
      }
      return PluginResult.Completed(EmbedTextOutput(vectors))
    }
  }

  private companion object {
    const val MAX_EMBED_TOKENS = 1_024
  }
}

/** Decodes UTF-8 that arrives in pieces cut at arbitrary bytes. */
internal class Utf8Stream {
  private val decoder = Charsets.UTF_8.newDecoder()
    .onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE)
  private var pending = ByteBuffer.allocate(0)

  fun append(bytes: ByteArray): String = decode(bytes, last = false)

  fun finish(): String = decode(ByteArray(0), last = true)

  private fun decode(bytes: ByteArray, last: Boolean): String {
    val input = ByteBuffer.allocate(pending.remaining() + bytes.size).put(pending).put(bytes)
    input.flip()
    val output = CharBuffer.allocate(input.remaining() + 1)
    decoder.decode(input, output, last)
    if (last) decoder.flush(output)
    pending = input
    output.flip()
    return output.toString()
  }
}
