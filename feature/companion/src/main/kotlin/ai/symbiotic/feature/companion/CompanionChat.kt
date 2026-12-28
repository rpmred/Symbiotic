package ai.symbiotic.feature.companion

import ai.symbiotic.core.contracts.mesh.ArtifactRef
import ai.symbiotic.core.contracts.mesh.ChatMessage
import ai.symbiotic.core.contracts.mesh.ChatRole
import ai.symbiotic.core.contracts.mesh.DeltaOverrunException
import ai.symbiotic.core.contracts.mesh.GenerateText
import ai.symbiotic.core.contracts.mesh.GenerateTextInput
import ai.symbiotic.core.contracts.mesh.JobPriority
import ai.symbiotic.core.contracts.mesh.JsonSchemas
import ai.symbiotic.core.contracts.mesh.MeshClient
import ai.symbiotic.core.contracts.mesh.RequestOptions
import ai.symbiotic.core.contracts.mesh.Synthesize
import ai.symbiotic.core.contracts.mesh.SynthesizeInput
import ai.symbiotic.core.contracts.mesh.orThrow
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * AIRI-style conversations. This module owns the history, and each request carries only the history
 * of its own session, because the engines keep nothing between calls.
 */
class CompanionChat(private val store: CompanionStore, private val client: MeshClient) {
  private val locks = ConcurrentHashMap<String, Mutex>()

  /**
   * Sends [text] and returns the reply. Cancelling the caller stops the generation and keeps what was
   * said so far, marked as interrupted.
   */
  suspend fun send(session: CompanionSession, text: String, onDelta: suspend (String) -> Unit = {}): Turn {
    require(text.isNotBlank()) { "The message is empty" }
    return locks.computeIfAbsent(session.id) { Mutex() }.withLock {
      io { store.append(session.id, Speaker.USER, text.trim()) }
      reply(session, onDelta)
    }
  }

  /** Answers a message that the application did not finish answering before it stopped. */
  suspend fun resume(session: CompanionSession, onDelta: suspend (String) -> Unit = {}): Turn? =
    locks.computeIfAbsent(session.id) { Mutex() }.withLock {
      if (io { store.turns(session.id) }.lastOrNull()?.speaker == Speaker.USER) reply(session, onDelta) else null
    }

  suspend fun speak(turn: Turn): ArtifactRef = client.submit(
    Synthesize, SynthesizeInput(turn.text),
    RequestOptions(CALLER, "speak/${turn.sessionId}/${turn.seq}", priority = JobPriority.INTERACTIVE),
  ).orThrow().await().orThrow().value.audio

  private suspend fun reply(session: CompanionSession, onDelta: suspend (String) -> Unit): Turn {
    val history = io { store.turns(session.id) }
    val job = client.submit(
      GenerateText,
      GenerateTextInput(
        messages = listOf(ChatMessage(ChatRole.SYSTEM, session.persona)) + recent(history),
        maxOutputTokens = REPLY_TOKENS,
        contextTokens = CONTEXT_TOKENS,
      ),
      // One key per user message, so resuming attaches to the same job instead of starting a second.
      RequestOptions(CALLER, "reply/${session.id}/${history.last().seq}", priority = JobPriority.INTERACTIVE),
    ).orThrow()
    val partial = StringBuilder()
    try {
      val done = coroutineScope {
        val stream = launch {
          try {
            job.deltas().collect {
              partial.append(it)
              onDelta(it)
            }
          } catch (_: DeltaOverrunException) {
            // The display fell behind. The complete reply still arrives below.
          }
        }
        job.await().orThrow().also { stream.join() }
      }
      return io { store.append(session.id, Speaker.COMPANION, done.value.text) }
    } catch (e: CancellationException) {
      withContext(NonCancellable) {
        job.cancel()
        val said = JsonSchemas.stripReasoning(partial.toString()).trim()
        io { store.append(session.id, Speaker.COMPANION, said, interrupted = true) }
      }
      throw e
    }
  }

  /** The newest turns that fit, always starting with a user message. */
  private fun recent(history: List<Turn>): List<ChatMessage> {
    var budget = HISTORY_CHARS
    return history.filter { it.text.isNotEmpty() }
      .takeLastWhile { turn -> (budget - turn.text.length).also { budget = it } >= 0 }
      .ifEmpty { listOf(history.last()) }
      .dropWhile { it.speaker != Speaker.USER }
      .map { ChatMessage(if (it.speaker == Speaker.USER) ChatRole.USER else ChatRole.ASSISTANT, it.text) }
  }

  private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

  private companion object {
    const val CALLER = "companion"
    const val REPLY_TOKENS = 384
    const val CONTEXT_TOKENS = 2_048

    /** About three characters a token leaves room for the persona and the reply. */
    const val HISTORY_CHARS = 4_000
  }
}
