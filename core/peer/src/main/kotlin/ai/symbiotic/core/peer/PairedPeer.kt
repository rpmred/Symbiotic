package ai.symbiotic.core.peer

import ai.symbiotic.core.contracts.mesh.CancelDisposition
import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.ExecutionLocation
import ai.symbiotic.core.contracts.mesh.FailureCode
import ai.symbiotic.core.contracts.mesh.Operation
import ai.symbiotic.core.contracts.mesh.PrivacyScope
import ai.symbiotic.core.contracts.mesh.StandardOperations
import ai.symbiotic.core.spi.ArtifactAccess
import ai.symbiotic.core.spi.BundleOrigin
import ai.symbiotic.core.spi.CancelSignal
import ai.symbiotic.core.spi.InventorySource
import ai.symbiotic.core.spi.LoadConfig
import ai.symbiotic.core.spi.LoadedModel
import ai.symbiotic.core.spi.PluginResult
import ai.symbiotic.core.spi.ProbeLevel
import ai.symbiotic.core.spi.ProbeVerdict
import ai.symbiotic.core.spi.RemoteProvenance
import ai.symbiotic.core.spi.RuntimePlugin
import ai.symbiotic.core.spi.VerifiedBundle
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.util.UUID
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Everything the phone needs to reach and recognise the Mac, shown there and entered here once. */
data class PairingCode(val host: String, val port: Int, val fingerprint: Digest, val token: String) {
  override fun toString() = "$PREFIX|$host|$port|${fingerprint.sha256Hex}|$token"

  companion object {
    private const val PREFIX = "symbiotic-peer-1"

    fun parse(text: String): PairingCode? {
      val parts = text.trim().split('|')
      if (parts.size != 5 || parts[0] != PREFIX) return null
      return runCatching { PairingCode(parts[1], parts[2].toInt(), Digest(parts[3]), parts[4]) }.getOrNull()
    }
  }
}

/**
 * The phone's side of one paired Mac. The host decides whether a stage may go there. This class
 * checks the privacy scope again before any byte leaves.
 */
class PairedPeer(private val identity: PeerIdentity, private val file: File, private val deviceName: String) :
  RuntimePlugin, InventorySource {
  @Serializable
  private data class Pairing(
    val host: String,
    val port: Int,
    val fingerprint: Digest,
    val peerName: String,
    val models: List<PeerModel>,
  )

  @Volatile
  private var pairing: Pairing? = file.takeIf { it.exists() }
    ?.let { runCatching { Json.decodeFromString(Pairing.serializer(), it.readText()) }.getOrNull() }

  override val pluginId = "paired-mac"
  override val sourceId = "paired-mac"
  override val location = ExecutionLocation.PAIRED_MAC
  override val supportedOperations = StandardOperations.all.mapTo(HashSet()) { it.id }

  val peerName: String? get() = pairing?.peerName

  /** A tentative pin, held only while the user is looking at the code entry screen. */
  class Challenge internal constructor(val endpoint: MacEndpoint, internal val fingerprint: Digest)

  suspend fun beginPairing(endpoint: MacEndpoint): Challenge = io {
    openSocket(endpoint.ip, endpoint.port, null).use { socket ->
      val fingerprint = PeerIdentity.peerFingerprint(socket)
      val connection = PeerConnection(socket)
      connection.send(PeerMessage.PairingStatus)
      when (val reply = connection.receive(4096)) {
        is PeerMessage.Ready -> Challenge(endpoint.copy(hostname = reply.name.take(255)), fingerprint)
        is PeerMessage.Failure -> throw IOException(reply.message)
        else -> throw IOException("This Mac does not support pairing")
      }
    }
  }

  suspend fun pair(challenge: Challenge, pin: String) = io {
    require(pin.length == 4 && pin.all { it in '0'..'9' })
    val endpoint = challenge.endpoint
    val fingerprint = challenge.fingerprint
    val description = openSocket(endpoint.ip, endpoint.port, fingerprint).use { socket ->
      val connection = PeerConnection(socket)
      connection.send(PeerMessage.PairWithPin(deviceName))
      connection.confirmPin(pin, identity.fingerprint, fingerprint, onMac = false)
      connection.receive()
    }
    store(Pairing(endpoint.ip, endpoint.port, fingerprint, "", emptyList()), description)
  }

  suspend fun pair(code: PairingCode) {
    val description = connect(code.host, code.port, code.fingerprint).use { connection ->
      io {
        connection.send(PeerMessage.Pair(code.token, deviceName))
        connection.receive()
      }
    }
    store(Pairing(code.host, code.port, code.fingerprint, "", emptyList()), description)
  }

  @Synchronized
  fun forget() {
    if (file.exists() && !file.delete()) throw IOException("Could not remove the saved pairing")
    pairing = null
  }

  override suspend fun bundles(): List<VerifiedBundle> = pairing?.models.orEmpty().map { model ->
    VerifiedBundle(
      digest = model.digest,
      displayName = "${model.displayName} on ${pairing?.peerName}",
      origin = BundleOrigin.REMOTE,
      pluginIds = setOf(pluginId),
      operations = model.operations,
      footprintBytes = 0,
      diskBytes = 0,
    )
  }

  override suspend fun probe(bundle: VerifiedBundle, level: ProbeLevel): ProbeVerdict {
    val peer = pairing ?: return ProbeVerdict.Fail("No Mac is paired")
    return try {
      val description = connect(peer.host, peer.port, peer.fingerprint).use { connection ->
        io {
          connection.send(PeerMessage.Describe)
          connection.receive()
        }
      }
      synchronized(this) {
        if (pairing !== peer) return ProbeVerdict.Fail("The pairing changed")
        store(peer, description)
      }
      if (pairing?.models.orEmpty().any { it.digest == bundle.digest }) {
        ProbeVerdict.Pass
      } else {
        ProbeVerdict.Fail("${peer.peerName} no longer offers this model")
      }
    } catch (e: IOException) {
      ProbeVerdict.Fail("${peer.peerName} is not reachable: ${e.message}")
    }
  }

  override suspend fun load(bundle: VerifiedBundle, config: LoadConfig): LoadedModel {
    if (pairing == null) throw IOException("No Mac is paired")
    return RemoteModel(bundle.digest)
  }

  @Synchronized
  private fun store(base: Pairing, reply: PeerMessage) {
    when (reply) {
      is PeerMessage.Description -> {
        val next = base.copy(peerName = reply.peerName, models = reply.models)
        if (next == pairing) return
        file.parentFile?.mkdirs()
        file.writeText(Json.encodeToString(Pairing.serializer(), next))
        pairing = next
      }
      is PeerMessage.Failure -> throw IOException(reply.message)
      else -> throw IOException("Unexpected reply from the peer")
    }
  }

  private suspend fun connect(host: String, port: Int, fingerprint: Digest, streaming: Boolean = false): PeerConnection = io {
    val socket = openSocket(host, port, fingerprint)
    if (streaming) socket.soTimeout = 0
    PeerConnection(socket)
  }

  private fun openSocket(host: String, port: Int, fingerprint: Digest?): SSLSocket {
    val socket = identity.sslContext { fingerprint == null || it == fingerprint }.socketFactory.createSocket() as SSLSocket
    try {
      socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
      socket.soTimeout = CONNECT_TIMEOUT_MS
      socket.startHandshake()
      return socket
    } catch (e: IOException) {
      socket.close()
      throw e
    }
  }

  private suspend fun <T> io(block: () -> T): T = runInterruptible(Dispatchers.IO, block)

  // Residency caches by runtime and model digest. Two different Macs may serve identical weights.
  private inner class RemoteModel(override val bundleDigest: Digest) : LoadedModel {
    override val actualBackend = "paired Mac"
    override val estimatedFootprintBytes = 0L

    override suspend fun unload() = Unit

    override suspend fun <I : Any, D : Any, O : Any> execute(
      operation: Operation<I, D, O>,
      input: I,
      artifacts: ArtifactAccess,
      emitDelta: suspend (D) -> Unit,
      cancelSignal: CancelSignal,
    ): PluginResult<O> {
      val refs = operation.inputRefs(input).distinct()
      if (refs.any { it.privacyScope != PrivacyScope.PAIRED_PEER_ALLOWED }) {
        return failed(FailureCode.EXECUTION_FAILED, "An input is limited to this device", transient = false)
      }
      val peer = pairing?.takeIf { current ->
        current.models.any { it.digest == bundleDigest && operation.id in it.operations }
      } ?: return failed(FailureCode.PEER_DISCONNECTED, "The paired model is unavailable", transient = false)
      val attemptId = UUID.randomUUID().toString()
      return try {
        connect(peer.host, peer.port, peer.fingerprint, streaming = true).use { connection ->
          if (peer !== pairing) return failed(FailureCode.PEER_DISCONNECTED, "The pairing changed", transient = false)
          cancelSignal.onCancel {
            // Closing also stops the Mac if the message cannot be delivered.
            Thread { runCatching { connection.use { it.send(PeerMessage.Cancel) } } }.start()
          }.use {
            io {
              connection.send(
                PeerMessage.Run(attemptId, operation.id, Json.encodeToString(operation.inputSerializer, input), bundleDigest, refs),
              )
            }
            for (ref in refs) artifacts.open(ref).use { source -> io { connection.sendPayload(ref, source) } }
            receive(peer, connection, operation, attemptId, artifacts, emitDelta)
          }
        }
      } catch (e: IOException) {
        if (cancelSignal.isCancelled) {
          PluginResult.Cancelled(CancelDisposition.STOPPED_CLEANLY)
        } else {
          failed(FailureCode.PEER_DISCONNECTED, "Lost ${peer.peerName}: ${e.message}", transient = true)
        }
      }
    }

    private suspend fun <D : Any, O : Any> receive(
      peer: Pairing,
      connection: PeerConnection,
      operation: Operation<*, D, O>,
      attemptId: String,
      artifacts: ArtifactAccess,
      emitDelta: suspend (D) -> Unit,
    ): PluginResult<O> {
      while (true) {
        when (val message = io { connection.receive() }) {
          is PeerMessage.Delta -> emitDelta(Json.decodeFromString(operation.deltaSerializer, message.json))
          is PeerMessage.Failure -> return failed(message.code, "${peer.peerName}: ${message.message}", message.transient)
          is PeerMessage.Result -> {
            val problem = when {
              message.attemptId != attemptId -> "answered a different attempt"
              message.modelDigest != bundleDigest -> "used a different model"
              Digest.of(message.outputJson) != message.outputDigest -> "sent a damaged result"
              message.payloads.size > PeerConnection.MAX_PAYLOADS -> "sent too many payloads"
              else -> null
            }
            if (problem != null) return failed(FailureCode.INVALID_OUTPUT, "${peer.peerName} $problem", transient = false)
            for (ref in message.payloads) {
              val stored = withContext(Dispatchers.IO) { artifacts.write(ref.mimeType, connection.payload(ref.byteSize)) }
              // Handles are derived from content, type and scope, so an honest transfer gives the same one.
              if (stored != ref) return failed(FailureCode.INVALID_OUTPUT, "A payload arrived damaged", transient = true)
            }
            return PluginResult.Completed(
              Json.decodeFromString(operation.outputSerializer, message.outputJson),
              RemoteProvenance(peer.fingerprint.sha256Hex, message.modelDigest, "${message.backend} on ${peer.peerName}"),
            )
          }
          else -> throw IOException("Unexpected message from the peer")
        }
      }
    }

    private fun failed(code: FailureCode, message: String, transient: Boolean) = PluginResult.Failed(code, message, transient)
  }

  private companion object {
    const val CONNECT_TIMEOUT_MS = 5_000
  }
}
