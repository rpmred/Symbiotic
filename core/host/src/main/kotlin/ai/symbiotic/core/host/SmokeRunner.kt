package ai.symbiotic.core.host

import ai.symbiotic.core.contracts.mesh.ArtifactRef
import ai.symbiotic.core.contracts.mesh.ChatMessage
import ai.symbiotic.core.contracts.mesh.ChatRole
import ai.symbiotic.core.contracts.mesh.GenerateText
import ai.symbiotic.core.contracts.mesh.GenerateTextInput
import ai.symbiotic.core.contracts.mesh.Sampling
import ai.symbiotic.core.spi.ArtifactAccess
import ai.symbiotic.core.spi.CancelSignal
import ai.symbiotic.core.spi.LoadedModel
import ai.symbiotic.core.spi.PluginResult
import ai.symbiotic.core.spi.SmokeCheck
import java.io.InputStream

internal object SmokeRunner {
  /** Runs [check] with greedy sampling and explains a wrong answer, or returns null on success. */
  suspend fun problemWith(model: LoadedModel, check: SmokeCheck): String? {
    val input = GenerateTextInput(
      messages = listOf(ChatMessage(ChatRole.USER, check.prompt)),
      maxOutputTokens = check.maxOutputTokens,
      sampling = Sampling.GREEDY,
    )
    return when (val result = model.execute(GenerateText, input, NoArtifacts, {}, CancelSignal())) {
      is PluginResult.Completed ->
        if (Regex(check.expectedPattern).containsMatchIn(result.output.text)) {
          null
        } else {
          "The smoke check answered '${result.output.text.take(80)}'"
        }
      is PluginResult.Failed -> "The smoke check failed: ${result.message}"
      is PluginResult.Cancelled -> "The smoke check was cancelled"
    }
  }

  private object NoArtifacts : ArtifactAccess {
    override suspend fun open(ref: ArtifactRef): InputStream = error("A smoke check has no artifacts")

    override suspend fun write(mimeType: String, source: InputStream): ArtifactRef = error("A smoke check has no artifacts")
  }
}
