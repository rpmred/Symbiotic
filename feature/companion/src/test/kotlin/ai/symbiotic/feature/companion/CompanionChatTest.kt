package ai.symbiotic.feature.companion

import ai.symbiotic.core.contracts.mesh.ChatRole
import ai.symbiotic.core.contracts.mesh.GenerateTextInput
import ai.symbiotic.core.host.testing.TestDatabase
import ai.symbiotic.core.host.testing.LocalStubs
import ai.symbiotic.core.host.testing.withHost
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionChatTest {
  private val seen = ConcurrentLinkedQueue<GenerateTextInput>()

  /** Answers a question about the name from whatever history the request carried. */
  private val stub = LocalStubs(reply = { input, _, _ ->
    seen += input
    delay(5)
    val name = Regex("My name is (\\w+)").findAll(input.messages.joinToString("\n") { it.text }).lastOrNull()?.groupValues?.get(1)
    if (input.messages.last().text.startsWith("What")) "You are ${name ?: "unknown"}" else "Noted"
  })

  @Test
  fun concurrentSessionsRememberOnlyTheirOwnTurns() = withHost(listOf(stub), listOf(stub)) { host, _ ->
    val store = CompanionStore(TestDatabase())
    val chat = CompanionChat(store, host)
    val names = listOf("Ada", "Grace")
    val sessions = names.map { store.create(it, "You talk to visitor $it") }
    sessions.zip(names).map { (session, name) ->
      async {
        chat.send(session, "My name is $name")
        repeat(5) { chat.send(session, "Tell me something about the weather") }
        assertEquals("You are $name", chat.send(session, "What is my name?").text)
      }
    }.awaitAll()
    for (input in seen) {
      val text = input.messages.joinToString { it.text }
      assertTrue("A request mixed two sessions", ("Ada" in text) != ("Grace" in text))
      assertEquals(ChatRole.USER, input.messages[1].role)
    }
  }

  @Test
  fun cancellingKeepsThePartialReplyAndTheNextTurnWorks() {
    val started = CompletableDeferred<Unit>()
    val slow = LocalStubs(reply = { input, emit, signal ->
      if (input.messages.last().text == "long story") {
        emit("Once upon")
        started.complete(Unit)
        while (!signal.isCancelled) delay(5)
      }
      "Done"
    })
    withHost(listOf(slow), listOf(slow)) { host, _ ->
      val store = CompanionStore(TestDatabase())
      val chat = CompanionChat(store, host)
      val session = store.create("s", "p")
      val shown = CompletableDeferred<Unit>()
      val sending = launch { chat.send(session, "long story") { shown.complete(Unit) } }
      started.await()
      shown.await()
      sending.cancelAndJoin()
      val partial = store.turns(session.id).last()
      assertEquals("Once upon", partial.text)
      assertTrue(partial.interrupted)
      assertEquals("Done", chat.send(session, "ok").text)
    }
  }

  @Test
  fun anUnansweredMessageIsAnsweredAfterARestart() = withHost(listOf(stub), listOf(stub)) { host, _ ->
    val dir = createTempDirectory("companion").toFile()
    try {
      val file = dir.resolve("chat.db")
      val session = TestDatabase(file).use { db ->
        CompanionStore(db).run { create("s", "p").also { append(it.id, Speaker.USER, "My name is Lin") } }
      }
      TestDatabase(file).use { db ->
        val store = CompanionStore(db)
        assertEquals(listOf(session), store.sessions())
        val chat = CompanionChat(store, host)
        assertEquals("Noted", chat.resume(session)!!.text)
        assertEquals(null, chat.resume(session))
        assertTrue(chat.speak(store.turns(session.id).last()).byteSize > 0)
      }
    } finally {
      dir.deleteRecursively()
    }
  }
}
