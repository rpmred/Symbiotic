package ai.symbiotic.core.providers

import ai.symbiotic.core.contracts.DuplexEvent
import ai.symbiotic.core.contracts.DuplexSession
import ai.symbiotic.core.contracts.RealtimeDuplexCapability
import ai.symbiotic.core.contracts.ServiceHealth
import ai.symbiotic.core.contracts.ServiceKind
import ai.symbiotic.core.contracts.ServiceNodeConfig
import ai.symbiotic.core.contracts.ServiceReachability
import ai.symbiotic.core.contracts.mesh.AnimatePortrait
import ai.symbiotic.core.contracts.mesh.ConversationConfig
import ai.symbiotic.core.contracts.mesh.ConversationInput
import ai.symbiotic.core.contracts.mesh.ConversationOutput
import ai.symbiotic.core.contracts.mesh.ExecutionLocation
import ai.symbiotic.core.contracts.mesh.Packet
import ai.symbiotic.core.contracts.mesh.PrivacyScope
import ai.symbiotic.core.contracts.mesh.RenderAvatar
import ai.symbiotic.core.contracts.mesh.SessionAdmission
import ai.symbiotic.core.contracts.mesh.SessionOptions
import ai.symbiotic.core.contracts.mesh.VoiceConversation
import ai.symbiotic.core.host.testing.withHost
import ai.symbiotic.core.spi.ProbeLevel
import ai.symbiotic.core.spi.ProbeVerdict
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteDuplexTest {
  private val config = ServiceNodeConfig(ServiceKind.SOPHON_REALTIME, "http://host:1")
  private val options = SessionOptions(
    "test", allowedLocations = listOf(ExecutionLocation.CONFIGURED_SERVICE), inlineScope = PrivacyScope.PAIRED_PEER_ALLOWED,
  )

  private class FakeSophon : RealtimeDuplexCapability, DuplexSession {
    override val kind = ServiceKind.SOPHON_REALTIME
    val server = Channel<DuplexEvent>(Channel.UNLIMITED)
    val calls = Channel<String>(Channel.UNLIMITED)
    override val events = server.receiveAsFlow()

    override suspend fun probe(config: ServiceNodeConfig) = ServiceHealth(kind, ServiceReachability.ONLINE)

    override suspend fun openSession(config: ServiceNodeConfig, sessionPath: String?): DuplexSession = this

    override suspend fun sendText(text: String) = calls.send("text:$text")

    override suspend fun sendAudioPcm(pcmBytes: ByteArray) = calls.send("audio:${pcmBytes.size}")

    override suspend fun interrupt() = calls.send("interrupt")

    override suspend fun close() = calls.send("close")

    suspend fun say(text: String) = server.send(DuplexEvent.TextChunk(text))

    suspend fun event(type: String) = server.send(DuplexEvent.ProtocolFrame(type, "{}"))
  }

  @Test
  fun outputOfAnInterruptedResponseIsDroppedUntilTheServerConfirms() = repeat(50) {
    val sophon = FakeSophon()
    withHost(
      listOf(RemoteDuplexPlugin(sophon) { config }),
      listOf(ServiceInventory { mapOf(ServiceKind.SOPHON_REALTIME to config) }),
    ) { host, _ ->
      val session = (host.openSession(VoiceConversation, ConversationConfig(), options) as SessionAdmission.Opened).session
      val seen = Channel<Packet<ConversationOutput>>(Channel.UNLIMITED)
      val reader = launch { session.output.collect { seen.send(it) } }

      session.send(ConversationInput.Text("one"), 0)
      assertEquals("text:one", sophon.calls.receive())
      sophon.say("old")
      assertEquals("old", (seen.receive().value as ConversationOutput.Token).text)

      val epoch = session.interrupt()
      assertEquals("interrupt", sophon.calls.receive())
      sophon.say("late")
      sophon.event("response.cancelled")
      sophon.say("new")
      sophon.event("response.done")
      val token = seen.receive()
      assertEquals(epoch to "new", token.epoch to (token.value as ConversationOutput.Token).text)
      assertEquals(ConversationOutput.TurnDone("new"), seen.receive().value)

      // A server that was quiet has nothing to confirm, so the next answer must still arrive.
      val quiet = session.interrupt()
      session.send(ConversationInput.Text("two"), 1)
      assertEquals("interrupt", sophon.calls.receive())
      assertEquals("text:two", sophon.calls.receive())
      sophon.say("answer")
      assertEquals(quiet, seen.receive().epoch)

      session.close()
      while (sophon.calls.receive() != "close") Unit
      reader.join()
    }
  }

  @Test
  fun privateSpeechNeverOpensAServiceSession() {
    val sophon = FakeSophon()
    withHost(
      listOf(RemoteDuplexPlugin(sophon) { config }),
      listOf(ServiceInventory { mapOf(ServiceKind.SOPHON_REALTIME to config) }),
    ) { host, _ ->
      val refused = host.openSession(VoiceConversation, ConversationConfig(), options.copy(inlineScope = PrivacyScope.DEVICE_ONLY))
      assertTrue(refused is SessionAdmission.Rejected)
      assertTrue(sophon.calls.tryReceive().isFailure)
    }
  }

  @Test
  fun aBlockedServiceSaysWhyEvenWhenItIsReachable() = runBlocking {
    val plugin = BlockedServicePlugin(FakeSophon(), { config }, setOf(AnimatePortrait.id), setOf(RenderAvatar.id), "It needs WebRTC")
    val bundle = ServiceInventory { mapOf(ServiceKind.SOPHON_REALTIME to config) }.bundles().first()
    assertEquals(ProbeVerdict.Fail("It needs WebRTC"), plugin.probe(bundle, ProbeLevel.REACHABILITY))
  }
}
