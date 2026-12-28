package ai.symbiotic.core.peer

import ai.symbiotic.core.contracts.mesh.ArtifactStore
import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.FailureCode
import ai.symbiotic.core.contracts.mesh.MeshClient
import ai.symbiotic.core.contracts.mesh.ModelPin
import ai.symbiotic.core.contracts.mesh.Operation
import ai.symbiotic.core.contracts.mesh.Outcome
import ai.symbiotic.core.contracts.mesh.PersistenceClass
import ai.symbiotic.core.contracts.mesh.PrivacyScope
import ai.symbiotic.core.contracts.mesh.RequestOptions
import ai.symbiotic.core.contracts.mesh.StandardOperations
import ai.symbiotic.core.contracts.mesh.orThrow
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.SocketException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.Semaphore
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/** The paired machine's side. It runs one stage per connection on its own host and keeps nothing after. */
class PeerServer(
  private val name: String,
  private val identity: PeerIdentity,
  private val client: MeshClient,
  private val artifacts: ArtifactStore,
  private val models: suspend () -> List<PeerModel>,
  private val pairedFile: File,
  private val maxConnections: Int = 8,
  private val now: () -> Long = System::currentTimeMillis,
) : Closeable {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val slots = Semaphore(maxConnections)
  // Older pairing files only contain the fingerprint.
  private var paired = pairedFile.takeIf { it.exists() }?.readLines().orEmpty().filter { it.isNotBlank() }
    .associate { Digest(it.substringBefore(' ')) to it.substringAfter(' ', "Phone") }
  private var invitation: Invitation? = null
  private var pin: Pin? = null
  private var lastDevice: PairedDevice? = null
  private val random = SecureRandom()
  private lateinit var socket: SSLServerSocket

  private class Invitation(val token: String, val expiresAtMs: Long, var triesLeft: Int = 5)

  class Pin internal constructor(val digits: String, val expiresAtMs: Long) {
    internal var attempts = 0
    internal var inFlight = 0
  }

  data class PairedDevice(val name: String, val fingerprint: Digest)

  /** Only the desktop can open or renew the pairing window. */
  @Synchronized
  fun openPairing(): Pin {
    val digits = random.nextInt(10_000).toString().padStart(4, '0')
    lastDevice = null
    return Pin(digits, now() + 300_000).also { pin = it }
  }

  @Synchronized
  fun closePairing() {
    pin = null
  }

  @Synchronized
  fun currentPin(): Pin? = pin?.takeIf { now() < it.expiresAtMs && it.attempts < 5 }

  /** Renew only while the desktop panel is open. Exhausted attempts require user action. */
  @Synchronized
  fun refreshPin(): Pin? {
    val current = pin ?: return null
    if (current.attempts >= 5) return current.takeIf { it.inFlight > 0 }
    return if (now() >= current.expiresAtMs) openPairing() else current
  }

  @Synchronized
  fun pairedDevice(): PairedDevice? = lastDevice

  @Synchronized
  fun pairedDevices(): List<PairedDevice> = paired.map { (id, name) -> PairedDevice(name, id) }

  @Synchronized
  private fun reserveAttempt(): Pin? = currentPin()?.also {
    it.attempts++
    it.inFlight++
  }

  @Synchronized
  private fun finishPairing(attempt: Pin, device: Digest, deviceName: String): Boolean {
    if (pin !== attempt || now() >= attempt.expiresAtMs) return false
    pin = null
    saveDevices(paired + (device to deviceName))
    lastDevice = PairedDevice(deviceName, device)
    return true
  }

  /** Starts listening and returns the port. */
  fun start(port: Int = 0, bind: String = "0.0.0.0"): Int {
    // Any certificate may connect, because pairing starts with an unknown one. serve() then
    // refuses everything except a pairing request from a device that is not in the list.
    socket = (identity.sslContext { true }.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
      needClientAuth = true
      reuseAddress = true
      bind(InetSocketAddress(bind, port))
    }
    scope.launch { accept() }
    return socket.localPort
  }

  /** Creates a one-time code that is valid for ten minutes. */
  @Synchronized
  fun invite(host: String): PairingCode {
    val token = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { b -> "%02x".format(b) }
    invitation = Invitation(token, System.currentTimeMillis() + 600_000)
    return PairingCode(host, socket.localPort, identity.fingerprint, token)
  }

  @Synchronized
  fun isPaired(fingerprint: Digest): Boolean = fingerprint in paired

  @Synchronized
  fun unpair(fingerprint: Digest) {
    saveDevices(paired - fingerprint)
    if (lastDevice?.fingerprint == fingerprint) lastDevice = null
  }

  override fun close() {
    closePairing()
    if (::socket.isInitialized) socket.close()
    scope.cancel()
  }

  private fun accept() {
    while (true) {
      val connection = try {
        socket.accept() as SSLSocket
      } catch (_: SocketException) {
        return
      }
      if (!slots.tryAcquire()) {
        connection.close()
        continue
      }
      scope.launch {
        try {
          connection.use { serve(it) }
        } catch (_: IOException) {
          // The device went away. serve() has already cancelled its work.
        } finally {
          slots.release()
        }
      }
    }
  }

  private suspend fun serve(socket: SSLSocket) {
    socket.soTimeout = HANDSHAKE_TIMEOUT_MS
    socket.startHandshake()
    val device = PeerIdentity.peerFingerprint(socket)
    val connection = PeerConnection(socket)
    val message = connection.receive()
    if (message is PeerMessage.Pair) {
      connection.send(if (redeem(message, device)) description() else refusal("The pairing code is wrong or has expired"))
      return
    }
    if (message is PeerMessage.PairingStatus) {
      connection.send(if (currentPin() != null) PeerMessage.Ready(name) else refusal(PAIRING_CLOSED))
      return
    }
    if (message is PeerMessage.PairWithPin) {
      val attempt = reserveAttempt()
      if (attempt == null) {
        connection.send(refusal(PAIRING_CLOSED))
        return
      }
      try {
        connection.confirmPin(attempt.digits, device, identity.fingerprint, onMac = true)
        val label = deviceLabel(message.deviceName)
        connection.send(if (finishPairing(attempt, device, label)) description() else refusal(PAIRING_CLOSED))
      } finally {
        synchronized(this) { attempt.inFlight-- }
      }
      return
    }
    if (!isPaired(device)) {
      connection.send(refusal("This device is not paired"))
      return
    }
    when (message) {
      PeerMessage.Describe -> connection.send(description())
      is PeerMessage.Run -> {
        val operation = StandardOperations.byId(message.operationId)
        if (operation == null) connection.send(refusal("Unknown operation ${message.operationId}")) else run(socket, connection, operation, message, device)
      }
      else -> connection.send(refusal("Unexpected message"))
    }
  }

  private suspend fun <I : Any, D : Any, O : Any> run(
    socket: SSLSocket,
    connection: PeerConnection,
    operation: Operation<I, D, O>,
    request: PeerMessage.Run,
    device: Digest,
  ) {
    val owner = "peer:${UUID.randomUUID()}"
    try {
      if (request.payloads.size > PeerConnection.MAX_PAYLOADS) throw IOException("Too many payloads")
      request.payloads.firstOrNull { it.privacyScope != PrivacyScope.PAIRED_PEER_ALLOWED }?.let {
        connection.send(refusal("Artifact ${it.digest.short} is limited to its own device"))
        return
      }
      for (ref in request.payloads) {
        val stored = artifacts.put(ref.mimeType, ref.privacyScope, owner, connection.payload(ref.byteSize))
        if (stored != ref) throw IOException("Artifact ${ref.digest.short} arrived damaged")
      }
      val input = try {
        Json.decodeFromString(operation.inputSerializer, request.inputJson)
      } catch (e: IllegalArgumentException) {
        connection.send(refusal("The input does not match ${operation.id}"))
        return
      }
      val options = RequestOptions(
        callerId = "peer:${device.short}",
        idempotencyKey = request.attemptId,
        persistence = PersistenceClass.PROCESS_BOUND,
        inlineScope = PrivacyScope.PAIRED_PEER_ALLOWED,
        modelPin = ModelPin(request.modelDigest),
      )
      val job = try {
        client.submit(operation, input, options).orThrow()
      } catch (e: IllegalStateException) {
        connection.send(PeerMessage.Failure(FailureCode.EXECUTION_FAILED, e.message ?: "Refused", transient = true))
        return
      }
      socket.soTimeout = 0
      coroutineScope {
        // A cancel message and a lost connection mean the same thing: stop the native work.
        val watcher = scope.launch {
          try {
            connection.receive()
          } catch (_: IOException) {
            // Falls through to cancel.
          }
          job.cancel()
        }
        val deltas = launch {
          job.deltas().collect { connection.send(PeerMessage.Delta(Json.encodeToString(operation.deltaSerializer, it))) }
        }
        try {
          val outcome = job.await()
          deltas.join()
          reply(connection, operation, request, outcome)
        } finally {
          withContext(NonCancellable) { job.cancel() }
          watcher.cancel()
        }
      }
    } finally {
      withContext(NonCancellable) { artifacts.release(owner) }
    }
  }

  private suspend fun <O : Any> reply(
    connection: PeerConnection,
    operation: Operation<*, *, O>,
    request: PeerMessage.Run,
    outcome: Outcome<O>,
  ) = when (outcome) {
    is Outcome.Success -> {
      val json = Json.encodeToString(operation.outputSerializer, outcome.value)
      val refs = operation.outputRefs(outcome.value)
      connection.send(
        PeerMessage.Result(
          request.attemptId, json, Digest.of(json), outcome.receipt.bundleDigest, outcome.receipt.actualBackend, refs,
        ),
      )
      for (ref in refs) artifacts.open(ref).use { connection.sendPayload(ref, it) }
    }
    is Outcome.Failed -> connection.send(PeerMessage.Failure(outcome.code, outcome.message, outcome.transient))
    is Outcome.Cancelled -> connection.send(PeerMessage.Failure(FailureCode.INTERRUPTED, "Cancelled", transient = false))
    Outcome.Expired -> connection.send(PeerMessage.Failure(FailureCode.INTERRUPTED, "Expired", transient = false))
  }

  private suspend fun description() = PeerMessage.Description(name, models())

  private fun refusal(reason: String) = PeerMessage.Failure(FailureCode.EXECUTION_FAILED, reason, transient = false)

  @Synchronized
  private fun redeem(request: PeerMessage.Pair, device: Digest): Boolean {
    val current = invitation ?: return false
    if (System.currentTimeMillis() > current.expiresAtMs || current.triesLeft-- <= 0) {
      invitation = null
      return false
    }
    if (!MessageDigest.isEqual(current.token.encodeToByteArray(), request.token.encodeToByteArray())) return false
    invitation = null
    saveDevices(paired + (device to deviceLabel(request.deviceName)))
    return true
  }

  private fun deviceLabel(name: String) = name.take(64).filterNot { it.isISOControl() }.ifBlank { "Phone" }

  private fun saveDevices(devices: Map<Digest, String>) {
    pairedFile.parentFile?.mkdirs()
    val tmp = File(pairedFile.parentFile, "${pairedFile.name}.tmp")
    tmp.writeText(devices.entries.joinToString("\n") { "${it.key.sha256Hex} ${it.value}" })
    if (!tmp.renameTo(pairedFile)) throw IOException("Could not save paired phones")
    paired = devices
  }

  private companion object {
    const val PAIRING_CLOSED = "Pairing is closed. Start pairing again on your Mac."
    const val HANDSHAKE_TIMEOUT_MS = 15_000
  }
}
