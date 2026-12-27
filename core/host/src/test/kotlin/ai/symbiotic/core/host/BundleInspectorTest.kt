package ai.symbiotic.core.host

import ai.symbiotic.core.host.install.BundleInspector
import ai.symbiotic.core.host.install.ModelFile
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BundleInspectorTest {
  @Test
  fun aCompleteGgufHasNoProblems() {
    val report = inspect(
      "model.gguf",
      gguf(
        "general.architecture" to "qwen2", "qwen2.context_length" to 32_768, "tokenizer.ggml.model" to "gpt2",
        "tokenizer.ggml.tokens" to listOf("a", "b"), "tokenizer.chat_template" to "{{ messages }}",
      ),
    )
    assertEquals("qwen2", report.architecture)
    assertEquals(32_768L, report.contextTokens)
    assertEquals(emptyList<String>(), report.problems)
  }

  @Test
  fun eachGgufProblemIsNamed() {
    val problems = inspect("model.gguf", gguf("general.architecture" to "mamba", "split.count" to 3)).problems
    assertEquals(4, problems.size)
    assertTrue("mamba" in problems.first())
  }

  @Test
  fun aTruncatedGgufIsReportedInsteadOfThrown() {
    val whole = gguf("general.architecture" to "qwen2", "tokenizer.ggml.model" to "gpt2")
    assertTrue("damaged" in inspect("model.gguf", whole.copyOf(whole.size - 3)).problems.single())
  }

  @Test
  fun otherFormatsExplainWhatIsMissing() {
    assertEquals(emptyList<String>(), inspect("model.litertlm", "LITERTLM rest".encodeToByteArray()).problems)
    assertTrue("header" in inspect("model.litertlm", ByteArray(40)).problems.single())
    assertTrue("checkpoint" in inspect("model.safetensors", ByteArray(40)).problems.single())
    assertTrue("tokenizer" in inspect("model.tflite", ByteArray(40)).problems.single())
    assertEquals(3, inspect("model.onnx", ByteArray(40)).problems.size)
    assertEquals(1, inspect("photo.jpg", ByteArray(0)).problems.size)
  }

  private fun inspect(name: String, bytes: ByteArray) =
    BundleInspector.inspectFiles(listOf(ModelFile(name, bytes.size.toLong()) { bytes.inputStream() }))

  private fun gguf(vararg metadata: Pair<String, Any>): ByteArray {
    val out = ByteArrayOutputStream()
    fun int(value: Int) = out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array())
    fun long(value: Long) = out.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array())
    fun string(value: String) {
      long(value.length.toLong())
      out.write(value.encodeToByteArray())
    }
    out.write("GGUF".encodeToByteArray())
    int(3)
    long(0)
    long(metadata.size.toLong())
    for ((key, value) in metadata) {
      string(key)
      when (value) {
        is Int -> {
          int(4)
          int(value)
        }
        is String -> {
          int(8)
          string(value)
        }
        is List<*> -> {
          int(9)
          int(8)
          long(value.size.toLong())
          value.forEach { string(it as String) }
        }
      }
    }
    return out.toByteArray()
  }
}
