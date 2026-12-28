package ai.symbiotic.app.runtime

import ai.symbiotic.core.contracts.mesh.CancelDisposition
import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.FailureCode
import ai.symbiotic.core.contracts.mesh.Operation
import ai.symbiotic.core.contracts.mesh.Synthesize
import ai.symbiotic.core.contracts.mesh.SynthesizeInput
import ai.symbiotic.core.contracts.mesh.SynthesizeOutput
import ai.symbiotic.core.contracts.mesh.WavAudio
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
import ai.symbiotic.core.spi.write
import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Android's own speech engine, limited to voices that are installed and never use the network. */
class SystemSpeechPlugin(private val context: Context) : RuntimePlugin, InventorySource {
  private enum class End { DONE, STOPPED, FAILED }

  private val mutex = Mutex()
  private var engine: TextToSpeech? = null
  private val waiting = ConcurrentHashMap<String, CompletableDeferred<End>>()

  override val pluginId = "android-tts"
  override val sourceId = "android-tts"
  override val supportedOperations = setOf(Synthesize.id)

  private suspend fun engine(): TextToSpeech? = mutex.withLock {
    engine?.let { return@withLock it }
    val ready = CompletableDeferred<Boolean>()
    val created = withContext(Dispatchers.Main) { TextToSpeech(context) { ready.complete(it == TextToSpeech.SUCCESS) } }
    if (withTimeoutOrNull(START_TIMEOUT_MS) { ready.await() } != true) {
      created.shutdown()
      return@withLock null
    }
    created.setOnUtteranceProgressListener(
      object : UtteranceProgressListener() {
        override fun onStart(id: String) = Unit

        override fun onDone(id: String) = finish(id, End.DONE)

        override fun onStop(id: String, interrupted: Boolean) = finish(id, End.STOPPED)

        @Deprecated("Replaced by the version with an error code")
        override fun onError(id: String) = finish(id, End.FAILED)

        override fun onError(id: String, code: Int) = finish(id, End.FAILED)
      },
    )
    created.also { engine = it }
  }

  private fun finish(id: String, end: End) {
    waiting.remove(id)?.complete(end)
  }

  private fun offlineVoices(speech: TextToSpeech): List<Voice> = speech.voices.orEmpty().filter {
    !it.isNetworkConnectionRequired && TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty()
  }

  private fun defaultVoice(speech: TextToSpeech): Voice? {
    val voices = offlineVoices(speech)
    val preferred = speech.defaultVoice
    return voices.firstOrNull { it == preferred }
      ?: voices.filter { it.locale.language == preferred?.locale?.language }.maxByOrNull { it.quality }
      ?: voices.maxByOrNull { it.quality }
  }

  override suspend fun bundles(): List<VerifiedBundle> {
    val speech = engine() ?: return emptyList()
    val voice = defaultVoice(speech) ?: return emptyList()
    val packageName = speech.defaultEngine.orEmpty()
    val version = runCatching { context.packageManager.getPackageInfo(packageName, 0).longVersionCode }.getOrDefault(0)
    return listOf(
      VerifiedBundle(
        digest = Digest.ofParts(pluginId, packageName, version.toString(), voice.name),
        displayName = "Android voice ${voice.name}",
        origin = BundleOrigin.SYSTEM,
        pluginIds = setOf(pluginId),
        operations = supportedOperations,
        footprintBytes = 0,
        diskBytes = 0,
        assetId = voice.name,
      ),
    )
  }

  override suspend fun probe(bundle: VerifiedBundle, level: ProbeLevel): ProbeVerdict {
    val speech = engine() ?: return ProbeVerdict.Fail("Android's speech engine did not start")
    return if (offlineVoices(speech).any { it.name == bundle.assetId }) {
      ProbeVerdict.Pass
    } else {
      ProbeVerdict.Fail("The offline voice ${bundle.assetId} is not installed")
    }
  }

  override suspend fun load(bundle: VerifiedBundle, config: LoadConfig): LoadedModel {
    val speech = checkNotNull(engine()) { "Android's speech engine did not start" }
    return Model(bundle, speech)
  }

  private inner class Model(private val bundle: VerifiedBundle, private val speech: TextToSpeech) : LoadedModel {
    override val bundleDigest = bundle.digest
    override val actualBackend = "Android text-to-speech"
    override val estimatedFootprintBytes = 0L

    override suspend fun unload() = Unit

    @Suppress("UNCHECKED_CAST")
    override suspend fun <I : Any, D : Any, O : Any> execute(
      operation: Operation<I, D, O>,
      input: I,
      artifacts: ArtifactAccess,
      emitDelta: suspend (D) -> Unit,
      cancelSignal: CancelSignal,
    ): PluginResult<O> = mutex.withLock { synthesize(input as SynthesizeInput, artifacts, cancelSignal) } as PluginResult<O>

    private suspend fun synthesize(
      input: SynthesizeInput,
      artifacts: ArtifactAccess,
      signal: CancelSignal,
    ): PluginResult<SynthesizeOutput> = withContext(Dispatchers.IO) {
      if (input.text.length > TextToSpeech.getMaxSpeechInputLength()) {
        return@withContext failed("The text is too long for Android's voice")
      }
      val voices = offlineVoices(speech)
      val voice = voices.firstOrNull { it.name == input.voiceId } ?: voices.firstOrNull { it.name == bundle.assetId }
        ?: return@withContext failed("The offline voice was removed")
      speech.voice = voice
      speech.setSpeechRate(input.speed)
      val id = UUID.randomUUID().toString()
      val end = CompletableDeferred<End>().also { waiting[id] = it }
      val file = File.createTempFile("speech", ".wav", context.cacheDir)
      try {
        signal.onCancel { speech.stop() }.use {
          if (speech.synthesizeToFile(input.text, Bundle(), file, id) != TextToSpeech.SUCCESS) {
            return@withContext failed("Android's speech engine refused the text")
          }
          when (end.await()) {
            End.STOPPED -> PluginResult.Cancelled(CancelDisposition.STOPPED_CLEANLY)
            End.FAILED -> failed("Android's speech engine failed")
            End.DONE -> {
              val bytes = file.readBytes()
              val wav = WavAudio.decode(bytes) ?: return@withContext failed("Android's speech engine returned no audio")
              PluginResult.Completed(SynthesizeOutput(artifacts.write(WavAudio.MIME_TYPE, bytes), wav.durationMs, wav.sampleRateHz))
            }
          }
        }
      } finally {
        waiting.remove(id)
        file.delete()
      }
    }

    private fun failed(message: String) = PluginResult.Failed(FailureCode.EXECUTION_FAILED, message, transient = false)
  }

  private companion object {
    const val START_TIMEOUT_MS = 5_000L
  }
}
