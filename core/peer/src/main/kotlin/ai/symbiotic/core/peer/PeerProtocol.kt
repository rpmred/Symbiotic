package ai.symbiotic.core.peer

import ai.symbiotic.core.contracts.mesh.ArtifactRef
import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.FailureCode
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class PeerModel(
  val digest: Digest,
  val pluginId: String,
  val displayName: String,
  val operations: Set<String>,
)

/** One request per connection. Payload bytes follow the message that lists them, in order. */
@Serializable
internal sealed interface PeerMessage {
  @Serializable
  @SerialName("pair")
  data class Pair(val token: String, val deviceName: String) : PeerMessage

  @Serializable
  @SerialName("pairing-status")
  data object PairingStatus : PeerMessage

  @Serializable
  @SerialName("pairing-ready")
  data class Ready(val name: String) : PeerMessage

  @Serializable
  @SerialName("pair-with-pin")
  data class PairWithPin(val deviceName: String) : PeerMessage

  @Serializable
  @SerialName("jpake")
  data class Round(val values: List<String>) : PeerMessage

  @Serializable
  @SerialName("describe")
  data object Describe : PeerMessage

  @Serializable
  @SerialName("description")
  data class Description(val peerName: String, val models: List<PeerModel>) : PeerMessage

  @Serializable
  @SerialName("run")
  data class Run(
    val attemptId: String,
    val operationId: String,
    val inputJson: String,
    val modelDigest: Digest,
    val payloads: List<ArtifactRef>,
  ) : PeerMessage

  @Serializable
  @SerialName("cancel")
  data object Cancel : PeerMessage

  @Serializable
  @SerialName("delta")
  data class Delta(val json: String) : PeerMessage

  @Serializable
  @SerialName("result")
  data class Result(
    val attemptId: String,
    val outputJson: String,
    val outputDigest: Digest,
    val modelDigest: Digest,
    val backend: String,
    val payloads: List<ArtifactRef>,
  ) : PeerMessage

  @Serializable
  @SerialName("failure")
  data class Failure(val code: FailureCode, val message: String, val transient: Boolean) : PeerMessage
}

/** Length-prefixed messages over a mutually authenticated TLS socket. */
internal class PeerConnection(private val socket: Socket) : Closeable {
  private val input = DataInputStream(socket.getInputStream().buffered())
  private val output = DataOutputStream(socket.getOutputStream().buffered())

  @Synchronized
  fun send(message: PeerMessage) {
    val bytes = Json.encodeToString(PeerMessage.serializer(), message).encodeToByteArray()
    if (bytes.size > MAX_MESSAGE) throw IOException("The message is too large for the peer channel")
    output.writeInt(bytes.size)
    output.write(bytes)
    output.flush()
  }

  @Synchronized
  fun sendPayload(ref: ArtifactRef, source: InputStream) {
    val copied = source.copyTo(output)
    if (copied != ref.byteSize) throw IOException("Artifact ${ref.digest.short} changed size while it was sent")
    output.flush()
  }

  fun receive(limit: Int = MAX_MESSAGE): PeerMessage {
    val size = input.readInt()
    if (size !in 1..limit) throw IOException("Implausible message size $size")
    val bytes = ByteArray(size)
    input.readFully(bytes)
    return try {
      Json.decodeFromString(PeerMessage.serializer(), bytes.decodeToString())
    } catch (e: IllegalArgumentException) {
      throw IOException("Unreadable message from the peer", e)
    }
  }

  /** A view of the next [size] bytes. The caller must read all of it before the next message. */
  fun payload(size: Long): InputStream = object : InputStream() {
    private var left = size

    override fun read(): Int {
      if (left == 0L) return -1
      return input.readUnsignedByte().also { left-- }
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
      if (len == 0) return 0
      if (left == 0L) return -1
      val n = input.read(b, off, minOf(len.toLong(), left).toInt())
      if (n < 0) throw EOFException("The peer closed the connection during a transfer")
      left -= n
      return n
    }
  }

  override fun close() = socket.close()

  companion object {
    const val MAX_MESSAGE = 8 shl 20
    const val MAX_PAYLOADS = 4_096
  }
}
