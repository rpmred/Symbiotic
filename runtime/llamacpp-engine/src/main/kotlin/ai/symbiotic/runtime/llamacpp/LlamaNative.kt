package ai.symbiotic.runtime.llamacpp

import java.nio.ByteBuffer

/**
 * The JNI surface. Text crosses as UTF-8 bytes because a token can end in the middle of a character.
 * Handles are plain pointers, so only [LlamaCppPlugin] may call this, in order and never after a free.
 */
internal object LlamaNative {
  const val LIBRARY = "symbiotic_llama"

  external fun loadModel(path: ByteArray): Long

  external fun freeModel(model: Long)

  external fun startGeneration(
    model: Long,
    roles: Array<ByteArray>,
    texts: Array<ByteArray>,
    contextTokens: Int,
    maxOutputTokens: Int,
    temperature: Float,
    topK: Int,
    topP: Float,
    seed: Int,
    grammar: ByteArray?,
    threads: Int,
    cancel: ByteBuffer,
  ): Long

  external fun nextToken(generation: Long): ByteArray?

  external fun generationStats(generation: Long): IntArray

  external fun endGeneration(generation: Long)

  external fun embed(model: Long, text: ByteArray, maxTokens: Int, threads: Int, cancel: ByteBuffer): FloatArray
}
