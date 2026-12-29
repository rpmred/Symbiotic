package ai.symbiotic.tools.macpeer

import ai.symbiotic.core.contracts.mesh.ChatMessage
import ai.symbiotic.core.contracts.mesh.ChatRole
import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.ExecutionLocation
import ai.symbiotic.core.contracts.mesh.FailureCode
import ai.symbiotic.core.contracts.mesh.GenerateText
import ai.symbiotic.core.contracts.mesh.GenerateTextInput
import ai.symbiotic.core.contracts.mesh.ModelPin
import ai.symbiotic.core.contracts.mesh.Outcome
import ai.symbiotic.core.contracts.mesh.PrivacyScope
import ai.symbiotic.core.contracts.mesh.RequestOptions
import ai.symbiotic.core.contracts.mesh.orThrow
import ai.symbiotic.core.host.DeviceProfiles
import ai.symbiotic.core.host.FileArtifactStore
import ai.symbiotic.core.host.HostConfig
import ai.symbiotic.core.host.InferenceHost
import ai.symbiotic.core.host.SqlJobJournal
import ai.symbiotic.core.host.testing.TestDatabase
import ai.symbiotic.core.peer.MacEndpoint
import ai.symbiotic.core.peer.PairedPeer
import ai.symbiotic.core.peer.PeerDiscovery
import ai.symbiotic.core.peer.PairingCode
import ai.symbiotic.core.peer.PeerIdentity
import ai.symbiotic.core.peer.PeerModel
import ai.symbiotic.core.peer.PeerServer
import ai.symbiotic.core.spi.ProbeLevel
import ai.symbiotic.core.spi.ProbeVerdict
import com.sun.net.httpserver.HttpServer
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phone host to Mac host over real TLS sockets, with a model server behind the Mac. */
class MacPeerTest {
  private val dir = createTempDirectory("mac-peer").toFile()
  private val pool = Executors.newCachedThreadPool()
  private val generations = AtomicInteger()
  private val hangUp = CountDownLatch(1)
  @Volatile private var mode = "answer"
  private val modelServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
    executor = pool
    createContext("/v1/models") {
      val body = """{"data":[{"id":"local:7b"}]}""".encodeToByteArray()
      it.sendResponseHeaders(200, body.size.toLong())
      it.responseBody.use { stream -> stream.write(body) }
    }
    createContext("/v1/chat/completions") { exchange ->
      generations.incrementAndGet()
      val asked = exchange.requestBody.readBytes().decodeToString()
      exchange.sendResponseHeaders(200, 0)
      val out = exchange.responseBody
      fun event(text: String) { out.write("data: $text\n\n".encodeToByteArray()); out.flush() }
      try {
        event("""{"choices":[{"delta":{"content":"big "},"finish_reason":null}]}""")
        while (mode == "hang") {
          Thread.sleep(10)
          event("""{"choices":[{"delta":{"content":"."},"finish_reason":null}]}""")
        }
        event("""{"choices":[{"delta":{"content":"${if ("whale" in asked) "whale" else "?"}"},"finish_reason":"stop"}]}""")
        event("[DONE]")
        exchange.close()
      } catch (_: java.io.IOException) {
        hangUp.countDown()
      }
    }
    start()
  }
  private val model = Digest.of("weights")
  private val plugin = LocalServerPlugin("http://127.0.0.1:${modelServer.address.port}".toHttpUrl(), "big-model", model)
  private val macStore = FileArtifactStore(dir.resolve("mac"))
  private val mac = InferenceHost(macStore, SqlJobJournal(TestDatabase()), listOf(plugin), listOf(plugin), DeviceProfiles(null, "mac"))
  private var now = 0L
  private var server = newServer()
  private var port = server.start(bind = "127.0.0.1")
  private val peer = PairedPeer(PeerIdentity.loadOrCreate(dir.resolve("phone.pem"), "phone"), dir.resolve("pairing.json"), "phone")
  private val phone = InferenceHost(
    FileArtifactStore(dir.resolve("phone")), SqlJobJournal(TestDatabase()), listOf(peer), listOf(peer), DeviceProfiles(null, "phone"),
    config = HostConfig(retryDelayMs = 200),
  )

  private fun newServer() = PeerServer(
    "mac", PeerIdentity.loadOrCreate(dir.resolve("mac.pem"), "mac"), mac, macStore,
    { listOf(PeerModel(model, plugin.pluginId, "big-model", plugin.supportedOperations)) }, dir.resolve("paired.txt"), now = { now },
  )

  @After
  fun tearDown() = runBlocking {
    server.close()
    phone.stop()
    mac.stop()
    modelServer.stop(0)
    pool.shutdownNow()
    dir.deleteRecursively()
    Unit
  }

  private val input = GenerateTextInput(listOf(ChatMessage(ChatRole.USER, "whale")))
  private val allowed = RequestOptions(
    "test", "k", allowedLocations = listOf(ExecutionLocation.ON_DEVICE, ExecutionLocation.PAIRED_MAC),
    inlineScope = PrivacyScope.PAIRED_PEER_ALLOWED,
  )

  private fun test(block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) = runBlocking { withTimeout(30_000, block) }

  private fun endpoint() = MacEndpoint("mac", "127.0.0.1", port)

  @Test
  fun aBeaconLeadsToAuthenticatedPairingAndOnePermittedStage() = test {
    val pin = server.openPairing()
    val address = InetAddress.getByName("127.0.0.1")
    val sender = async(Dispatchers.IO) {
      DatagramSocket().use { socket ->
        repeat(10) {
          PeerDiscovery.advertise(socket, "mac", port, address)
          kotlinx.coroutines.delay(100)
        }
      }
    }
    val hosts = PeerDiscovery.hosts().first { endpoint() in it }
    sender.cancel()
    val challenge = peer.beginPairing(hosts.first { it == endpoint() })
    assertTrue(peer.bundles().isEmpty())
    val wrong = if (pin.digits == "0000") "0001" else "0000"
    assertTrue(runCatching { peer.pair(challenge, wrong) }.isFailure)
    assertTrue(peer.bundles().isEmpty())
    assertEquals(null, server.pairedDevice())
    peer.pair(challenge, pin.digits)
    assertEquals("phone", server.pairedDevice()?.name)
    assertEquals(null, server.currentPin())
    assertTrue(runCatching { peer.pair(challenge, pin.digits) }.isFailure)
    assertEquals("big whale", phone.submit(GenerateText, input, allowed).orThrow().await().orThrow().value.text)
    val device = server.pairedDevices().single()
    server.close()
    server = newServer()
    server.start(port, "127.0.0.1")
    assertEquals(device, server.pairedDevices().single())
    val bundle = peer.bundles().single()
    assertEquals(ProbeVerdict.Pass, peer.probe(bundle, ProbeLevel.REACHABILITY))
    server.unpair(device.fingerprint)
    assertTrue(peer.probe(bundle, ProbeLevel.REACHABILITY) is ProbeVerdict.Fail)
    assertTrue(server.pairedDevices().isEmpty())
  }

  @Test
  fun pinsExpireAndLockAfterFiveAttempts() = test {
    val pin = server.openPairing()
    val challenge = peer.beginPairing(endpoint())
    now = pin.expiresAtMs
    assertTrue(runCatching { peer.pair(challenge, pin.digits) }.isFailure)
    val next = requireNotNull(server.refreshPin())
    assertTrue(next.expiresAtMs > now)
    val wrong = if (next.digits == "0000") "0001" else "0000"
    repeat(5) { assertTrue(runCatching { peer.pair(challenge, wrong) }.isFailure) }
    assertEquals(null, server.currentPin())
    assertTrue(runCatching { peer.pair(challenge, next.digits) }.isFailure)
    assertTrue(peer.bundles().isEmpty())
  }

  @Test
  fun aDifferentMacCannotTakeOverDuringCodeEntry() = test {
    server.openPairing()
    val challenge = peer.beginPairing(endpoint())
    server.close()
    val replacement = PeerServer(
      "mac", PeerIdentity.loadOrCreate(dir.resolve("other.pem"), "mac"), mac, macStore,
      { emptyList() }, dir.resolve("other-paired.txt"),
    )
    replacement.use {
      it.start(port, "127.0.0.1")
      val pin = it.openPairing()
      assertTrue(runCatching { peer.pair(challenge, pin.digits) }.isFailure)
      assertTrue(it.pairedDevices().isEmpty())
      assertTrue(peer.bundles().isEmpty())
    }
  }

  @Test
  fun manualAddressRequiresAnIpv4HostAndUsablePort() {
    assertEquals(endpoint().copy(hostname = "127.0.0.1"), MacEndpoint.manual("127.0.0.1", port.toString()))
    listOf("127.1", "localhost", "1.2.3.256", "00.1.1.1", "255.255.255.255").forEach {
      assertEquals(null, MacEndpoint.manual(it, "8790"))
    }
    assertEquals(null, MacEndpoint.manual("10.0.0.2", "65536"))
  }

  @Test
  fun aPermittedStageRunsOnTheMacWithProvenance() = test {
    peer.pair(server.invite("127.0.0.1"))
    val job = phone.submit(GenerateText, input, allowed).orThrow()
    val done = job.await().orThrow()
    assertEquals("big whale", done.value.text)
    assertEquals(listOf("big ", "whale"), job.deltas().toList())
    assertEquals(ExecutionLocation.PAIRED_MAC, done.receipt.location)
    assertEquals(model, done.receipt.bundleDigest)
    assertEquals("local model server on mac", done.receipt.actualBackend)
    assertTrue(done.receipt.peerId!!.length == 64)
  }

  @Test
  fun pairingAnotherMacWithTheSameWeightsNeverReusesThePreviousConnection() = test {
    val original = server.openPairing()
    peer.pair(peer.beginPairing(endpoint()), original.digits)
    val first = phone.submit(GenerateText, input, allowed).orThrow().await().orThrow()
    peer.forget()
    val other = PeerIdentity.loadOrCreate(dir.resolve("other.pem"), "other")
    PeerServer(
      "other", other, mac, macStore,
      { listOf(PeerModel(model, plugin.pluginId, "big-model", plugin.supportedOperations)) }, dir.resolve("other.txt"),
    ).use { replacement ->
      val otherPort = replacement.start(bind = "127.0.0.1")
      val pin = replacement.openPairing()
      peer.pair(peer.beginPairing(MacEndpoint("other", "127.0.0.1", otherPort)), pin.digits)
      val next = phone.submit(GenerateText, input, allowed.copy(idempotencyKey = "second")).orThrow().await().orThrow()
      assertTrue(first.receipt.peerId != next.receipt.peerId)
      assertEquals(other.fingerprint.sha256Hex, next.receipt.peerId)
      assertEquals("big whale", next.value.text)
    }
  }

  @Test
  fun privateWorkIsRefusedEvenWithAPin() = test {
    peer.pair(server.invite("127.0.0.1"))
    val private = allowed.copy(inlineScope = PrivacyScope.DEVICE_ONLY, modelPin = ModelPin(model))
    val outcome = phone.submit(GenerateText, input, private).orThrow().await() as Outcome.Failed
    assertEquals(FailureCode.PIN_UNAVAILABLE, outcome.code)
    assertEquals(0, generations.get())
  }

  @Test
  fun aBrokenLinkStopsTheMacAndTheRetryCommitsOnce() = test {
    peer.pair(server.invite("127.0.0.1"))
    mode = "hang"
    val job = phone.submit(GenerateText, input, allowed).orThrow()
    job.deltas().first()
    server.close()
    assertTrue("The Mac kept generating after the link broke", hangUp.await(10, TimeUnit.SECONDS))
    mode = "answer"
    server = newServer()
    server.start(port, "127.0.0.1")
    val outcome = job.await()
    // Reconnecting can take longer than the retries. Either way there is one result at most.
    if (outcome is Outcome.Success) {
      assertEquals("big whale", outcome.value.text)
      assertTrue(outcome.receipt.attempt > 1)
    } else {
      assertEquals(FailureCode.PEER_DISCONNECTED, (outcome as Outcome.Failed).code)
    }
    val again = phone.submit(GenerateText, input, allowed).orThrow().await().orThrow()
    assertEquals("big whale", again.value.text)
    assertEquals(again.receipt, phone.submit(GenerateText, input, allowed).orThrow().await().orThrow().receipt)
  }

  @Test
  fun cancellingOnThePhoneStopsTheMac() = test {
    peer.pair(server.invite("127.0.0.1"))
    mode = "hang"
    val job = phone.submit(GenerateText, input, allowed).orThrow()
    job.deltas().first()
    job.cancel()
    assertTrue(job.await() is Outcome.Cancelled)
    assertTrue(hangUp.await(10, TimeUnit.SECONDS))
  }

  @Test
  fun onlyADeviceWithTheCurrentCodeCanPair() = test {
    val code = server.invite("127.0.0.1")
    assertEquals(code, PairingCode.parse(code.toString()))
    assertTrue(runCatching { peer.pair(code.copy(token = "0".repeat(32))) }.isFailure)
    // The phone refuses a server whose certificate is not the one in the code.
    assertTrue(runCatching { peer.pair(code.copy(fingerprint = Digest.of("someone else"))) }.isFailure)
    peer.pair(code)
    val stranger = PairedPeer(PeerIdentity.loadOrCreate(dir.resolve("s.pem"), "s"), dir.resolve("s.json"), "s")
    assertTrue("A code works once", runCatching { stranger.pair(code) }.isFailure)
    assertTrue(stranger.bundles().isEmpty())
  }

  @Test
  fun namedModelMustBeAdvertisedByTheLocalServer() = test {
    fun named(tag: String) = LocalServerPlugin(
      "http://127.0.0.1:${modelServer.address.port}".toHttpUrl(), "weights.gguf", model, servedModelId = tag,
    )
    val present = named("local:7b")
    assertEquals(ProbeVerdict.Pass, present.probe(present.bundle, ProbeLevel.REACHABILITY))
    val absent = named("other:7b")
    assertTrue(absent.probe(absent.bundle, ProbeLevel.REACHABILITY) is ProbeVerdict.Fail)
  }

  @Test
  fun theModelServerMustBeLocal() {
    assertThrows(IllegalArgumentException::class.java) { LocalServerPlugin("http://example.com".toHttpUrl(), "m", model) }
  }
}
