package ai.symbiotic.core.host.install

import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream

/** A file that may still be in another application, such as one picked in the system file chooser. */
class ModelFile(val name: String, val size: Long, val open: () -> InputStream)

data class InspectionReport(
  val format: String,
  val architecture: String? = null,
  val quantization: String? = null,
  val contextTokens: Long? = null,
  /** Exact reasons the files cannot run here. Empty does not prove that they can: only a probe does. */
  val problems: List<String> = emptyList(),
)

/** Explains what a set of model files is and why it cannot run, before anything is loaded. */
object BundleInspector {
  /** Architectures that both the pinned llama.cpp revision supports and this app has a chat path for. */
  private val ggufArchitectures = setOf("llama", "qwen2", "qwen3", "gemma", "gemma2", "gemma3", "phi3", "smollm3")

  private const val HEAD_BYTES = 16

  fun inspect(files: List<File>): InspectionReport = inspectFiles(files.map { ModelFile(it.name, it.length(), it::inputStream) })

  fun inspectFiles(files: List<ModelFile>): InspectionReport {
    val main = files.maxByOrNull { it.size } ?: return InspectionReport("none", problems = listOf("No files were given"))
    val head = main.open().use { input -> ByteArray(HEAD_BYTES).let { it.copyOf(input.read(it).coerceAtLeast(0)) } }
    val name = main.name.lowercase()
    return when {
      head.startsWith("GGUF") -> inspectGguf(main)
      head.startsWith("LITERTLM") -> InspectionReport("litertlm")
      name.endsWith(".litertlm") -> InspectionReport("litertlm", problems = listOf("${main.name} has no LiteRT-LM header"))
      name.endsWith(".safetensors") || name.endsWith(".bin") || name.endsWith(".pt") || name.endsWith(".pth") ->
        InspectionReport("checkpoint", problems = listOf("This is a raw training checkpoint. Convert it to GGUF or LiteRT-LM first"))
      name.endsWith(".onnx") -> InspectionReport("onnx", problems = onnxProblems(files))
      name.endsWith(".tflite") -> InspectionReport(
        "tflite", problems = listOf("A bare LiteRT graph has no tokenizer or prompt settings. A .litertlm bundle is needed"),
      )
      else -> InspectionReport("unknown", problems = listOf("${main.name} is not a model format this app can run"))
    }
  }

  private fun onnxProblems(files: List<ModelFile>): List<String> {
    val names = files.map { it.name }
    return buildList {
      if ("genai_config.json" !in names) add("genai_config.json is missing, so there is no generation loop for this graph")
      if ("tokenizer.json" !in names) add("tokenizer.json is missing")
      add("No ONNX text engine is included in this build")
    }
  }

  private fun inspectGguf(file: ModelFile): InspectionReport {
    val meta = try {
      file.open().buffered(1 shl 16).use { readGguf(it) }
    } catch (e: IOException) {
      return InspectionReport("gguf", problems = listOf("The GGUF header is damaged: ${e.message}"))
    }
    val arch = meta["general.architecture"] as? String
    val problems = buildList {
      if (arch == null) add("The file names no architecture")
      if (arch != null && arch !in ggufArchitectures) add("Architecture '$arch' is not supported")
      if ("tokenizer.ggml.model" !in meta) add("The file has no tokenizer")
      if ("tokenizer.chat_template" !in meta) add("The file has no chat template")
      if ((meta["split.count"] as? Number)?.toInt()?.let { it > 1 } == true) add("The model is split and other parts are needed")
    }
    return InspectionReport(
      "gguf", arch, (meta["general.file_type"] as? Number)?.let { "file type $it" },
      (meta["$arch.context_length"] as? Number)?.toLong(), problems,
    )
  }

  private fun readGguf(input: InputStream): Map<String, Any?> {
    val reader = Little(DataInputStream(input))
    reader.int()
    val version = reader.int()
    if (version !in 2..3) throw IOException("unsupported version $version")
    reader.long()
    val count = reader.long()
    if (count !in 0..100_000) throw IOException("implausible metadata count $count")
    return buildMap { repeat(count.toInt()) { put(reader.string(), reader.value(reader.int())) } }
  }

  private class Little(private val data: DataInputStream) {
    fun int() = Integer.reverseBytes(data.readInt())

    fun long() = java.lang.Long.reverseBytes(data.readLong())

    fun string(): String {
      val size = long()
      if (size !in 0..MAX_STRING) throw IOException("implausible string length $size")
      val bytes = ByteArray(size.toInt())
      data.readFully(bytes)
      return bytes.decodeToString()
    }

    fun value(type: Int): Any? = when (type) {
      0, 1, 7 -> data.readUnsignedByte()
      2, 3 -> java.lang.Short.reverseBytes(data.readShort()).toInt()
      4, 5 -> int()
      6 -> Float.fromBits(int())
      8 -> string()
      9 -> {
        val element = int()
        val size = long()
        if (size < 0) throw IOException("negative array length")
        // Vocabularies are long and not needed, so arrays are skipped rather than kept.
        for (i in 0 until size) value(element)
        null
      }
      10, 11 -> long()
      12 -> Double.fromBits(long())
      else -> throw EOFException("unknown metadata type $type")
    }

    private companion object {
      const val MAX_STRING = 16L shl 20
    }
  }

  private fun ByteArray.startsWith(magic: String) =
    size >= magic.length && magic.indices.all { this[it] == magic[it].code.toByte() }
}
