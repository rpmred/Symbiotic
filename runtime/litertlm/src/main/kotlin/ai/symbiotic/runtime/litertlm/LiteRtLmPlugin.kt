package ai.symbiotic.runtime.litertlm

import ai.symbiotic.core.contracts.mesh.CancelDisposition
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
import ai.symbiotic.core.spi.ReapablePlugin
import ai.symbiotic.core.spi.VerifiedBundle
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json

/** LiteRT-LM behind a worker process that [reap] can kill when the engine does not stop. */
class LiteRtLmPlugin(
  private val context: Context,
  private val device: DeviceInfo,
  private val gpu: Boolean = false,
) : ReapablePlugin {
  private val mutex = Mutex()
  private var worker: Worker? = null

  override val pluginId = if (gpu) "litert-lm.gpu" else "litert-lm"
  override val requiresCalibration = gpu
  override val supportedOperations = setOf(GenerateText.id)

  override suspend fun probe(bundle: VerifiedBundle, level: ProbeLevel): ProbeVerdict {
    if (gpu && "arm64-v8a" !in device.abis) return ProbeVerdict.Fail("No GPU accelerator for this ABI")
    val manifest = bundle.manifest ?: return ProbeVerdict.Fail("The bundle has no manifest")
    val file = bundle.file(FileRole.WEIGHTS) ?: return ProbeVerdict.Fail("The bundle has no weights")
    val problem = device.problemWith(manifest.constraints)
      ?: if (withContext(Dispatchers.IO) { file.isFile }) null else "${file.name} is missing"
    return if (problem == null) ProbeVerdict.Pass else ProbeVerdict.Fail(problem)
  }

  override suspend fun load(bundle: VerifiedBundle, config: LoadConfig): LoadedModel {
    val modelId = bundle.digest.sha256Hex
    val request = LoadRequest(
      modelId = modelId,
      modelPath = requireNotNull(bundle.file(FileRole.WEIGHTS)) { "The bundle has no weights" }.path,
      // Compiled caches are named after the model file, so each bundle gets its own directory.
      cacheDir = File(context.cacheDir, "$pluginId/$modelId").path,
      contextTokens = bundle.manifest?.maxContextTokens ?: 2_048,
    )
    val current = connect()
    val reply = current.call { load(Json.encodeToString(LoadRequest.serializer(), request), it) }
    val backend = Json.decodeFromString(LoadReply.serializer(), reply).backend
    return Model(current, bundle, backend)
  }

  override suspend fun reap() = mutex.withLock {
    val current = worker ?: return@withLock
    worker = null
    Process.killProcess(current.pid)
    // The disconnect notice is the proof that the process is gone.
    check(withTimeoutOrNull(REAP_TIMEOUT_MS) { current.died.await() } != null) { "The inference process did not stop" }
    context.unbindService(current.connection)
  }

  private suspend fun connect(): Worker = mutex.withLock {
    worker?.takeUnless { it.died.isCompleted }?.let { return@withLock it }
    worker?.let { context.unbindService(it.connection) }
    worker = null
    val connected = CompletableDeferred<IBinder>()
    val died = CompletableDeferred<Unit>()
    val connection = object : ServiceConnection {
      override fun onServiceConnected(name: ComponentName, service: IBinder) {
        connected.complete(service)
      }

      override fun onServiceDisconnected(name: ComponentName) {
        died.complete(Unit)
      }

      override fun onBindingDied(name: ComponentName) {
        died.complete(Unit)
      }
    }
    val intent = Intent(context, if (gpu) LiteRtLmGpuWorkerService::class.java else LiteRtLmWorkerService::class.java)
    val bound = context.bindService(intent, connection, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
    val service = if (bound) withTimeoutOrNull(BIND_TIMEOUT_MS) { connected.await() } else null
    if (service == null) {
      context.unbindService(connection)
      throw IOException("The inference process did not start")
    }
    val api = ILiteRtLmWorker.Stub.asInterface(service)
    Worker(api, api.pid(), connection, died).also { worker = it }
  }

  private class Worker(
    val api: ILiteRtLmWorker,
    val pid: Int,
    val connection: ServiceConnection,
    val died: CompletableDeferred<Unit>,
  ) {
    /** Makes a call that answers once. */
    suspend fun call(block: ILiteRtLmWorker.(IWorkerCallback) -> Unit): String {
      val events = Channel<Event>(Channel.UNLIMITED)
      api.block(Events(events))
      return select {
        events.onReceive {
          when (it) {
            is Event.Done -> it.json
            is Event.Failed -> if (it.outOfMemory) throw OutOfMemoryError(it.message) else throw IOException(it.message)
            else -> throw IOException("Unexpected reply from the inference process")
          }
        }
        died.onAwait { throw IOException("The inference process died") }
      }
    }
  }

  private sealed interface Event {
    data class Delta(val text: String) : Event

    data class Done(val json: String) : Event

    data object Cancelled : Event

    data object CancelRequested : Event

    data object CancelTimedOut : Event

    data object Died : Event

    data class Failed(val message: String, val outOfMemory: Boolean) : Event
  }

  private class Events(private val channel: Channel<Event>) : IWorkerCallback.Stub() {
    override fun onDelta(text: String) {
      channel.trySend(Event.Delta(text))
    }

    override fun onDone(resultJson: String) {
      channel.trySend(Event.Done(resultJson))
    }

    override fun onCancelled() {
      channel.trySend(Event.Cancelled)
    }

    override fun onError(message: String, outOfMemory: Boolean) {
      channel.trySend(Event.Failed(message, outOfMemory))
    }
  }

  private inner class Model(private val worker: Worker, private val bundle: VerifiedBundle, backend: String) : LoadedModel {
    override val bundleDigest = bundle.digest
    override val actualBackend = "LiteRT $backend"
    override val estimatedFootprintBytes = bundle.footprintBytes

    override suspend fun unload() {
      if (!worker.died.isCompleted) worker.call { unload(bundleDigest.sha256Hex, it) }
    }

    @Suppress("UNCHECKED_CAST")
    override suspend fun <I : Any, D : Any, O : Any> execute(
      operation: Operation<I, D, O>,
      input: I,
      artifacts: ArtifactAccess,
      emitDelta: suspend (D) -> Unit,
      cancelSignal: CancelSignal,
    ): PluginResult<O> = generate(input as GenerateTextInput, { emitDelta(it as D) }, cancelSignal) as PluginResult<O>

    private suspend fun generate(
      input: GenerateTextInput,
      emit: suspend (String) -> Unit,
      signal: CancelSignal,
    ): PluginResult<GenerateTextOutput> {
      val request = GenerateRequest(UUID.randomUUID().toString(), bundleDigest.sha256Hex, input)
      val json = Json.encodeToString(GenerateRequest.serializer(), request)
      if (json.length > MAX_REQUEST_CHARS) {
        return PluginResult.Failed(FailureCode.EXECUTION_FAILED, "The prompt is too long", transient = false)
      }
      val cancelRequested = CompletableDeferred<Unit>()
      val registration = signal.onCancel { cancelRequested.complete(Unit) }
      try {
        val events = Channel<Event>(Channel.UNLIMITED)
        worker.api.generate(json, Events(events))
        return follow(events, request, cancelRequested, emit)
      } catch (_: DeadObjectException) {
        return died()
      } finally {
        registration.close()
      }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun follow(
      events: Channel<Event>,
      request: GenerateRequest,
      cancelRequested: CompletableDeferred<Unit>,
      emit: suspend (String) -> Unit,
    ): PluginResult<GenerateTextOutput> {
      val filter = ReasoningFilter()
      val text = StringBuilder()
      var cancelSentAt: Long? = null
      while (true) {
        val sentAt = cancelSentAt
        val event = select<Event> {
          events.onReceive { it }
          worker.died.onAwait { Event.Died }
          if (sentAt == null) {
            cancelRequested.onAwait { Event.CancelRequested }
          } else {
            onTimeout((CANCEL_TIMEOUT_MS - (SystemClock.elapsedRealtime() - sentAt)).coerceAtLeast(0)) { Event.CancelTimedOut }
          }
        }
        when (event) {
          is Event.Delta -> if (sentAt == null) {
            val visible = filter.append(event.text)
            if (visible.isNotEmpty()) {
              text.append(visible)
              emit(visible)
            }
          }
          is Event.Done -> {
            val rest = filter.finish()
            if (rest.isNotEmpty()) emit(rest)
            val clean = text.append(rest).toString().trim()
            val reply = Json.decodeFromString(GenerateReply.serializer(), event.json)
            return PluginResult.Completed(
              GenerateTextOutput(
                clean,
                structured = request.input.schema?.let { JsonSchemas.parseModelOutput(clean) },
                finishReason = if (reply.reachedLimit) FinishReason.LENGTH else FinishReason.STOP,
              ),
            )
          }
          is Event.Failed -> {
            val code = if (event.outOfMemory) FailureCode.OUT_OF_MEMORY else FailureCode.EXECUTION_FAILED
            return PluginResult.Failed(code, event.message, transient = false)
          }
          Event.CancelRequested -> {
            worker.api.cancel(request.requestId)
            cancelSentAt = SystemClock.elapsedRealtime()
          }
          Event.Cancelled -> return PluginResult.Cancelled(CancelDisposition.STOPPED_CLEANLY)
          Event.CancelTimedOut -> return PluginResult.Cancelled(CancelDisposition.UNACKNOWLEDGED_NEEDS_REAP)
          Event.Died -> return died()
        }
      }
    }

    private fun died() = PluginResult.Failed(FailureCode.WORKER_DIED, "The inference process died", transient = true)
  }

  private companion object {
    const val BIND_TIMEOUT_MS = 10_000L
    const val REAP_TIMEOUT_MS = 5_000L
    const val CANCEL_TIMEOUT_MS = 2_000L

    /** Binder shares one megabyte between all calls in flight, and a character takes two bytes. */
    const val MAX_REQUEST_CHARS = 200_000
  }
}
