package ai.symbiotic.runtime.llamacpp

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random

/** Writes a valid qwen2 model with random weights and one token per byte, small enough for a test. */
internal object TinyGguf {
  private const val EMBED = 32
  private const val HEADS = 2
  private const val FEED_FORWARD = 64
  private const val U32 = 4
  private const val F32 = 6
  private const val STRING = 8
  private const val ARRAY = 9
  private const val I32 = 5
  private const val NORMAL = 1

  /** Also given to bytes above ASCII, because random weights would join them into invalid UTF-8. */
  private const val CONTROL = 3

  fun write(file: File) {
    val tokens = byteTokens() + listOf("<|endoftext|>", "<|im_start|>", "<|im_end|>")
    val meta = Sink()
    var entries = 0
    fun entry(key: String, type: Int, value: Sink.() -> Unit) {
      meta.string(key).int(type).value()
      entries++
    }
    entry("general.architecture", STRING) { string("qwen2") }
    entry("qwen2.context_length", U32) { int(4_096) }
    entry("qwen2.embedding_length", U32) { int(EMBED) }
    entry("qwen2.block_count", U32) { int(1) }
    entry("qwen2.feed_forward_length", U32) { int(FEED_FORWARD) }
    entry("qwen2.attention.head_count", U32) { int(HEADS) }
    entry("qwen2.attention.head_count_kv", U32) { int(HEADS) }
    entry("qwen2.attention.layer_norm_rms_epsilon", F32) { float(1e-6f) }
    entry("qwen2.rope.freq_base", F32) { float(10_000f) }
    entry("tokenizer.ggml.model", STRING) { string("gpt2") }
    entry("tokenizer.ggml.pre", STRING) { string("qwen2") }
    entry("tokenizer.ggml.tokens", ARRAY) { int(STRING).long(tokens.size.toLong()).also { tokens.forEach { t -> string(t) } } }
    entry("tokenizer.ggml.token_type", ARRAY) {
      int(I32).long(tokens.size.toLong()).also { repeat(tokens.size) { i -> int(if (i < 128) NORMAL else CONTROL) } }
    }
    entry("tokenizer.ggml.merges", ARRAY) { int(STRING).long(1).string("a b") }
    entry("tokenizer.ggml.eos_token_id", U32) { int(258) }
    entry("tokenizer.ggml.bos_token_id", U32) { int(256) }
    entry("tokenizer.chat_template", STRING) {
      string("{% for m in messages %}<|im_start|>{{m.role}}\n{{m.content}}<|im_end|>\n{% endfor %}<|im_start|>assistant\n")
    }

    val shapes = linkedMapOf("token_embd.weight" to listOf(EMBED, tokens.size), "output_norm.weight" to listOf(EMBED))
    shapes["blk.0.attn_norm.weight"] = listOf(EMBED)
    shapes["blk.0.ffn_norm.weight"] = listOf(EMBED)
    for (part in listOf("attn_q", "attn_k", "attn_v")) {
      shapes["blk.0.$part.weight"] = listOf(EMBED, EMBED)
      shapes["blk.0.$part.bias"] = listOf(EMBED)
    }
    shapes["blk.0.attn_output.weight"] = listOf(EMBED, EMBED)
    shapes["blk.0.ffn_gate.weight"] = listOf(EMBED, FEED_FORWARD)
    shapes["blk.0.ffn_up.weight"] = listOf(EMBED, FEED_FORWARD)
    shapes["blk.0.ffn_down.weight"] = listOf(FEED_FORWARD, EMBED)

    val random = Random(7)
    val header = Sink()
    val data = Sink()
    for ((name, shape) in shapes) {
      header.string(name).int(shape.size)
      shape.forEach { header.long(it.toLong()) }
      header.int(0).long(data.size.toLong())
      repeat(shape.reduce(Int::times)) { data.float(if ("norm" in name) 1f else random.nextGaussian().toFloat() * 0.5f) }
      data.align()
    }
    file.outputStream().use { out ->
      val head = Sink().int(0x46554747).int(3).long(shapes.size.toLong()).long(entries.toLong())
      head.bytes(meta.toByteArray()).bytes(header.toByteArray()).align()
      out.write(head.toByteArray())
      out.write(data.toByteArray())
    }
  }

  /** GPT-2 tokenizers name each byte with a printable character. */
  private fun byteTokens(): List<String> {
    val printable = ('!'.code..'~'.code) + ('¡'.code..'¬'.code) + ('®'.code..'ÿ'.code)
    var next = 256
    return (0..255).map { b -> (if (b in printable) b else next++).toChar().toString() }
  }

  private class Sink {
    private val out = ByteArrayOutputStream()
    val size get() = out.size()

    private fun put(bytes: Int, write: ByteBuffer.() -> Unit): Sink {
      out.write(ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN).apply(write).array())
      return this
    }

    fun int(value: Int) = put(4) { putInt(value) }

    fun long(value: Long) = put(8) { putLong(value) }

    fun float(value: Float) = put(4) { putFloat(value) }

    fun bytes(value: ByteArray) = apply { out.write(value) }

    fun string(value: String) = value.encodeToByteArray().let { long(it.size.toLong()).bytes(it) }

    fun align() = apply { while (out.size() % 32 != 0) out.write(0) }

    fun toByteArray(): ByteArray = out.toByteArray()
  }
}
