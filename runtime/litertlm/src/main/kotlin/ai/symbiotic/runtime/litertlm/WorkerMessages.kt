package ai.symbiotic.runtime.litertlm

import ai.symbiotic.core.contracts.mesh.GenerateTextInput
import kotlinx.serialization.Serializable

@Serializable
internal data class LoadRequest(val modelId: String, val modelPath: String, val cacheDir: String, val contextTokens: Int)

@Serializable
internal data class LoadReply(val backend: String)

@Serializable
internal data class GenerateRequest(
  val requestId: String,
  val modelId: String,
  val input: GenerateTextInput,
)

@Serializable
internal data class GenerateReply(val reachedLimit: Boolean)
