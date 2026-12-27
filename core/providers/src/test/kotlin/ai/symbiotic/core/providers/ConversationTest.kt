package ai.symbiotic.core.providers

import ai.symbiotic.core.contracts.mesh.ChatRole
import ai.symbiotic.core.contracts.mesh.ConversationConfig
import ai.symbiotic.core.contracts.mesh.ConversationInput
import ai.symbiotic.core.contracts.mesh.ConversationOutput
import ai.symbiotic.core.contracts.mesh.LiveSession
import ai.symbiotic.core.contracts.mesh.Packet
import ai.symbiotic.core.contracts.mesh.SessionAdmission
import ai.symbiotic.core.contracts.mesh.SessionOptions
import ai.symbiotic.core.contracts.mesh.VoiceConversation
import ai.symbiotic.core.host.testing.LocalStubs
import ai.symbiotic.core.host.testing.withHost
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationTest {
  private val contexts = CopyOnWriteArrayList<List<String>>()

  private suspend fun open(
    host: ai.symbiotic.core.host.InferenceHost,
    owner: Job? = null,
  ): LiveSession<ConversationInput, ConversationOutput> {
    val admission = host.openSession(VoiceConversation, ConversationConfig(), SessionOptions("test", owner = owner))
    return (admission as SessionAdmission.Opened).session
  }

  private fun run(stub: LocalStubs, block: suspend kotlinx.coroutines.CoroutineScope.(ai.symbiotic.core.host.InferenceHost) -> Unit) =
    withHost(
      listOf(stub), listOf(stub, ConversationPipelinePlugin.inventory),
      pipelines = { client, store -> listOf(ConversationPipelinePlugin(client, store)) },
    ) { host, _ -> block(host) }

  @Test
  fun aSpokenTurnIsHeardAnsweredAndSpokenAndLaterTurnsRememberIt() {
    val stub = LocalStubs(reply = { input, emit, _ ->
      contexts += input.messages.filter { it.role != ChatRole.SYSTEM }.map { it.text }
      emit("tok")
      "One. Two."
    })
    run(stub) { host ->
      val session = open(host)
      val seen = CopyOnWriteArrayList<ConversationOutput>()
      val reader = launch { session.output.collect { seen += it.value } }
      session.send(ConversationInput.Audio("hel".encodeToByteArray()), 0)
      session.send(ConversationInput.Audio("lo".encodeToByteArray() + ' '.code.toByte()), 1)
      session.send(ConversationInput.EndOfSpeech, 2)
      while (seen.none { it is ConversationOutput.TurnDone }) delay(5)
      assertEquals("hello", (seen.first() as ConversationOutput.Heard).text)
      assertEquals(listOf("One.", "Two."), seen.filterIsInstance<ConversationOutput.Speech>().map { it.pcm16.decodeToString().trim() })
      session.send(ConversationInput.Text("again"), 3)
      while (seen.count { it is ConversationOutput.TurnDone } < 2) delay(5)
      assertEquals(listOf("hello", "One. Two.", "again"), contexts.last())
      val receipt = session.close()
      reader.join()
      assertEquals("symbiotic.conversation", receipt.pluginId)
      assertEquals(4, receipt.telemetry.received)
    }
  }

  @Test
  fun bargeInStopsTheTurnAndNothingStaleReachesTheNext() {
    val streaming = CompletableDeferred<Unit>()
    val engineStopped = CompletableDeferred<Unit>()
    val stub = LocalStubs(reply = { input, emit, signal ->
      if (input.messages.last().text == "long") {
        while (!signal.isCancelled) {
          emit("OLD")
          streaming.complete(Unit)
          delay(1)
        }
        engineStopped.complete(Unit)
        error("stopped")
      }
      contexts += input.messages.filter { it.role != ChatRole.SYSTEM }.map { it.text }
      emit("NEW")
      "Fresh."
    })
    run(stub) { host ->
      val session = open(host)
      val seen = CopyOnWriteArrayList<Packet<ConversationOutput>>()
      val reader = launch { session.output.collect { seen += it } }
      session.send(ConversationInput.Text("long"), 0)
      streaming.await()
      val epoch = session.interrupt()
      delay(20)
      val before = seen.size
      session.send(ConversationInput.Text("short"), 1)
      while (seen.none { it.value is ConversationOutput.TurnDone }) delay(5)
      engineStopped.await()
      assertTrue(seen.drop(before).all { it.epoch == epoch })
      assertFalse(seen.drop(before).any { (it.value as? ConversationOutput.Token)?.text == "OLD" })
      assertEquals("The interrupted turn leaves no context", listOf("short"), contexts.single())
      assertTrue(session.telemetry.lastStopLatencyMs!! < 1_000)
      session.close()
      reader.join()
    }
  }

  @Test
  fun losingTheOwnerEndsTheSession() = run(LocalStubs()) { host ->
    val owner = Job()
    val session = open(host, owner)
    owner.cancel()
    assertEquals("the owner ended", session.awaitEnd().endReason)
    assertFalse(session.send(ConversationInput.Text("x"), 0))
  }
}
