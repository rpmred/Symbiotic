package ai.symbiotic.runtime.litertlm

import ai.symbiotic.core.contracts.mesh.ChatRole
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.Process
import android.os.RemoteException
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.ResponseFormat
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.Json

/** Owns LiteRT-LM in its own process. It runs one request at a time and keeps no conversation. */
open class LiteRtLmWorkerService : Service() {
  protected open val gpu = false
  private val executor = Executors.newSingleThreadExecutor()
  private val engines = HashMap<String, Engine>()
  private val lock = Any()
  private var running: Pair<String, Conversation>? = null
  private val cancelled = HashSet<String>()

  override fun onBind(intent: Intent): IBinder = binder

  override fun onDestroy() {
    executor.execute { engines.values.forEach { it.close() } }
    executor.shutdown()
    super.onDestroy()
  }

  private val binder = object : ILiteRtLmWorker.Stub() {
    override fun pid() = Process.myPid()

    override fun load(requestJson: String, callback: IWorkerCallback) = run(callback) {
      val request = Json.decodeFromString(LoadRequest.serializer(), requestJson)
      if (request.modelId !in engines) {
        File(request.cacheDir).mkdirs()
        val engine = Engine(
          EngineConfig(
            modelPath = request.modelPath,
            backend = if (gpu) Backend.GPU() else Backend.CPU(),
            maxNumTokens = request.contextTokens,
            cacheDir = request.cacheDir,
          ),
        )
        try {
          engine.initialize()
        } catch (e: Throwable) {
          runCatching { engine.close() }.exceptionOrNull()?.let { e.addSuppressed(it) }
          throw e
        }
        engines[request.modelId] = engine
      }
      callback.onDone(Json.encodeToString(LoadReply.serializer(), LoadReply(if (gpu) "GPU" else "CPU")))
    }

    override fun generate(requestJson: String, callback: IWorkerCallback) = run(callback) {
      val request = Json.decodeFromString(GenerateRequest.serializer(), requestJson)
      val engine = checkNotNull(engines[request.modelId]) { "The model is not loaded" }
      try {
        generate(engine, request, callback)
      } finally {
        synchronized(lock) {
          running = null
          cancelled -= request.requestId
        }
      }
    }

    override fun cancel(requestId: String) = synchronized(lock) {
      cancelled += requestId
      running?.takeIf { it.first == requestId }?.second?.cancelProcess()
      Unit
    }

    override fun unload(modelId: String, callback: IWorkerCallback) = run(callback) {
      engines.remove(modelId)?.close()
      callback.onDone("{}")
    }
  }

  private fun run(callback: IWorkerCallback, block: () -> Unit) = executor.execute {
    try {
      block()
    } catch (_: RemoteException) {
      // The application is gone, and this process goes with it.
    } catch (_: CancellationException) {
      callback.onCancelled()
    } catch (e: OutOfMemoryError) {
      callback.onError(e.message ?: "Out of memory", true)
    } catch (e: Exception) {
      callback.onError(e.message ?: e.javaClass.simpleName, false)
    }
  }

  private fun generate(engine: Engine, request: GenerateRequest, callback: IWorkerCallback) {
    val input = request.input
    val last = input.messages.last()
    require(last.role == ChatRole.USER) { "The last message must come from the user" }
    val config = ConversationConfig(
      systemInstruction = input.messages.filter { it.role == ChatRole.SYSTEM }
        .takeIf { it.isNotEmpty() }?.let { Contents.of(it.joinToString("\n\n") { m -> m.text }) },
      initialMessages = input.messages.dropLast(1).filter { it.role != ChatRole.SYSTEM }
        .map { if (it.role == ChatRole.USER) Message.user(it.text) else Message.model(it.text) },
      samplerConfig = SamplerConfig(
        topK = input.sampling.topK,
        topP = input.sampling.topP.toDouble(),
        temperature = input.sampling.temperature.toDouble(),
        seed = input.sampling.seed,
      ),
      maxOutputToken = input.maxOutputTokens,
      enableResponseFormat = input.schema != null,
      // Reasoning would use up the short replies that the workflows ask for.
      thinkingConfig = ThinkingConfig(enableThinking = false, thinkingTokenBudget = 0),
    )
    engine.createConversation(config).use { conversation ->
      synchronized(lock) {
        if (request.requestId in cancelled) throw CancellationException()
        running = request.requestId to conversation
      }
      val finished = CountDownLatch(1)
      val failure = AtomicReference<Throwable>()
      // The engine reports each token as one message.
      val pieces = AtomicInteger()
      conversation.sendMessageStream(
        text = last.text,
        callback = object : MessageCallback {
          override fun onMessage(message: Message) {
            pieces.incrementAndGet()
            val text = message.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }
            if (text.isEmpty()) return
            try {
              callback.onDelta(text)
            } catch (_: RemoteException) {
              conversation.cancelProcess()
            }
          }

          override fun onDone() = finished.countDown()

          override fun onError(throwable: Throwable) {
            failure.set(throwable)
            finished.countDown()
          }
        },
        responseFormat = input.schema?.let { ResponseFormat.json(it.toString()) },
      )
      finished.await()
      synchronized(lock) { running = null }
      failure.get()?.let { throw it }
      callback.onDone(Json.encodeToString(GenerateReply.serializer(), GenerateReply(pieces.get() >= input.maxOutputTokens)))
    }
  }
}

/** A failed driver must not take the CPU worker or its resident models down. */
class LiteRtLmGpuWorkerService : LiteRtLmWorkerService() {
  override val gpu = true
}
