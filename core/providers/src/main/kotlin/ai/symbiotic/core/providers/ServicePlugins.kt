package ai.symbiotic.core.providers

import ai.symbiotic.core.contracts.ServiceKind
import ai.symbiotic.core.contracts.ServiceNodeConfig
import ai.symbiotic.core.contracts.SpeechRecognitionCapability
import ai.symbiotic.core.contracts.SpeechSynthesisCapability
import ai.symbiotic.core.contracts.SpeechSynthesisRequest
import ai.symbiotic.core.contracts.SymbioticServiceAdapter
import ai.symbiotic.core.contracts.mesh.AnimatePortrait
import ai.symbiotic.core.contracts.mesh.CancelDisposition
import ai.symbiotic.core.contracts.mesh.ExecutionLocation
import ai.symbiotic.core.contracts.mesh.FailureCode
import ai.symbiotic.core.contracts.mesh.GenerateImage
import ai.symbiotic.core.contracts.mesh.GenerateVideo
import ai.symbiotic.core.contracts.mesh.Operation
import ai.symbiotic.core.contracts.mesh.RenderAvatar
import ai.symbiotic.core.contracts.mesh.SpeechSegment
import ai.symbiotic.core.contracts.mesh.Synthesize
import ai.symbiotic.core.contracts.mesh.SynthesizeInput
import ai.symbiotic.core.contracts.mesh.SynthesizeOutput
import ai.symbiotic.core.contracts.mesh.Transcribe
import ai.symbiotic.core.contracts.mesh.TranscribeInput
import ai.symbiotic.core.contracts.mesh.TranscribeOutput
import ai.symbiotic.core.contracts.mesh.TransformFrames
import ai.symbiotic.core.contracts.mesh.VoiceConversation
import ai.symbiotic.core.contracts.mesh.WavAudio
import ai.symbiotic.core.spi.ArtifactAccess
import ai.symbiotic.core.spi.CancelSignal
import ai.symbiotic.core.spi.LoadConfig
import ai.symbiotic.core.spi.LoadedModel
import ai.symbiotic.core.spi.PluginResult
import ai.symbiotic.core.spi.ProbeLevel
import ai.symbiotic.core.spi.ProbeVerdict
import ai.symbiotic.core.spi.RuntimePlugin
import ai.symbiotic.core.spi.VerifiedBundle
import ai.symbiotic.core.spi.read
import ai.symbiotic.core.spi.write
import java.io.IOException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

object ServicePlugins {
  /** What each endpoint is for. AIRI and Open Notebook are consumers, so they provide nothing here. */
  val operations: Map<ServiceKind, Set<String>> = mapOf(
    ServiceKind.VOICEBOX to setOf(Transcribe.id, Synthesize.id),
    ServiceKind.COMFY_UI to setOf(GenerateImage.id, GenerateVideo.id),
    ServiceKind.SOPHON_REALTIME to setOf(VoiceConversation.id),
    ServiceKind.LOCAVATAR to setOf(AnimatePortrait.id, RenderAvatar.id),
    ServiceKind.STREAMING_SWAP to setOf(TransformFrames.id),
  )
}

/** Runs a suspending call that stops when [signal] fires, for network work that can always be abandoned. */
internal suspend fun <T : Any> cancellable(signal: CancelSignal, block: suspend () -> PluginResult<T>): PluginResult<T> =
  coroutineScope {
    val work = async {
      try {
        block()
      } catch (e: IOException) {
        PluginResult.Failed(FailureCode.EXECUTION_FAILED, e.message ?: "Connection lost", transient = true)
      }
    }
    signal.onCancel { work.cancel() }.use {
      work.join()
      if (work.isCancelled && signal.isCancelled) {
        PluginResult.Cancelled(CancelDisposition.STOPPED_CLEANLY)
      } else {
        work.await()
      }
    }
  }

/** A service has nothing to load or unload on this device. */
internal abstract class ServiceModel(bundle: VerifiedBundle, override val actualBackend: String) : LoadedModel {
  override val bundleDigest = bundle.digest
  override val estimatedFootprintBytes = 0L

  override suspend fun unload() = Unit
}

/** Speech on an endpoint the user configured, such as Voicebox. */
class RemoteSpeechPlugin<A>(
  private val adapter: A,
  private val config: () -> ServiceNodeConfig,
) : RuntimePlugin where A : SpeechSynthesisCapability, A : SpeechRecognitionCapability {
  override val pluginId = adapter.kind.id
  override val supportedOperations = setOf(Transcribe.id, Synthesize.id)
  override val location = ExecutionLocation.CONFIGURED_SERVICE

  override suspend fun probe(bundle: VerifiedBundle, level: ProbeLevel) = adapter.verdict(config())

  override suspend fun load(bundle: VerifiedBundle, config: LoadConfig): LoadedModel =
    object : ServiceModel(bundle, "remote ${adapter.kind.displayName}") {
      @Suppress("UNCHECKED_CAST")
      override suspend fun <I : Any, D : Any, O : Any> execute(
        operation: Operation<I, D, O>,
        input: I,
        artifacts: ArtifactAccess,
        emitDelta: suspend (D) -> Unit,
        cancelSignal: CancelSignal,
      ): PluginResult<O> = cancellable(cancelSignal) {
        when (operation) {
          Transcribe -> transcribe(input as TranscribeInput, artifacts)
          Synthesize -> synthesize(input as SynthesizeInput, artifacts)
          else -> error("Unsupported operation ${operation.id}")
        }
      } as PluginResult<O>
    }

  private suspend fun transcribe(input: TranscribeInput, artifacts: ArtifactAccess): PluginResult<TranscribeOutput> {
    val extension = input.audio.mimeType.substringAfter('/').substringBefore(';')
    val result = adapter.transcribe(
      config(), artifacts.read(input.audio), "audio.$extension", input.audio.mimeType, input.languageHint,
    )
    return PluginResult.Completed(
      TranscribeOutput(
        text = result.text,
        segments = result.segments.map {
          SpeechSegment((it.startSeconds * 1_000).toLong(), (it.endSeconds * 1_000).toLong(), it.text)
        },
        language = result.language,
        transcript = artifacts.write("text/plain", result.text.encodeToByteArray()),
      ),
    )
  }

  private suspend fun synthesize(input: SynthesizeInput, artifacts: ArtifactAccess): PluginResult<SynthesizeOutput> {
    val audio = adapter.synthesize(
      config(),
      SpeechSynthesisRequest(
        text = input.text, voiceId = input.voiceId, speed = input.speed, instructions = input.instructions,
      ),
    )
    val wav = WavAudio.decode(audio.bytes)
    return PluginResult.Completed(
      SynthesizeOutput(
        artifacts.write(audio.mimeType, audio.bytes), wav?.durationMs, wav?.sampleRateHz ?: audio.sampleRateHz,
      ),
    )
  }
}

/**
 * A named integration whose media path does not exist in this build. It is registered so that
 * diagnostics can say exactly why it is blocked, and its probe never passes.
 */
class BlockedServicePlugin(
  private val adapter: SymbioticServiceAdapter,
  private val config: () -> ServiceNodeConfig,
  override val supportedOperations: Set<String>,
  override val supportedSessions: Set<String>,
  private val blocker: String,
) : RuntimePlugin {
  override val pluginId = adapter.kind.id
  override val location = ExecutionLocation.CONFIGURED_SERVICE

  override suspend fun probe(bundle: VerifiedBundle, level: ProbeLevel): ProbeVerdict {
    val reachable = adapter.verdict(config())
    return if (reachable is ProbeVerdict.Fail) reachable else ProbeVerdict.Fail(blocker)
  }

  override suspend fun load(bundle: VerifiedBundle, config: LoadConfig): LoadedModel = error(blocker)
}
