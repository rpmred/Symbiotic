package ai.symbiotic.core.contracts.mesh

import java.io.InputStream
import java.security.MessageDigest
import kotlinx.serialization.Serializable

@Serializable
@JvmInline
value class Digest(val sha256Hex: String) {
  init {
    require(sha256Hex.length == 64 && sha256Hex.all { it in '0'..'9' || it in 'a'..'f' }) {
      "A digest is 64 lowercase hex characters"
    }
  }

  val short: String get() = sha256Hex.take(12)

  override fun toString(): String = sha256Hex

  companion object {
    fun of(bytes: ByteArray): Digest = fromRaw(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun of(text: String): Digest = of(text.encodeToByteArray())

    fun of(input: InputStream): Digest {
      val md = MessageDigest.getInstance("SHA-256")
      val buffer = ByteArray(1 shl 16)
      while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        md.update(buffer, 0, n)
      }
      return fromRaw(md.digest())
    }

    /** Hashes a list so that no two different lists collide by moving a boundary between parts. */
    fun ofParts(vararg parts: String): Digest =
      of(parts.joinToString("") { "${it.encodeToByteArray().size}:$it" })

    fun fromRaw(sha256: ByteArray): Digest =
      Digest(sha256.joinToString("") { b -> (b.toInt() and 0xff).toString(16).padStart(2, '0') })
  }
}

@Serializable
@JvmInline
value class ArtifactId(val value: String)

/** Ordered from strictest to loosest. */
@Serializable
enum class PrivacyScope {
  /** Default. Inherited by everything derived from it. */
  DEVICE_ONLY,

  /** The user allowed this data to reach a paired peer or a service endpoint they configured. */
  PAIRED_PEER_ALLOWED;

  companion object {
    fun strictest(scopes: Iterable<PrivacyScope>): PrivacyScope = scopes.minOrNull() ?: DEVICE_ONLY
  }
}

/**
 * Handle to a content-addressed payload. The scope recorded by the [ArtifactStore] is authoritative:
 * a handle whose fields were altered is refused rather than trusted.
 */
@Serializable
data class ArtifactRef(
  val id: ArtifactId,
  val digest: Digest,
  val mimeType: String,
  val byteSize: Long,
  val privacyScope: PrivacyScope,
)

class ArtifactQuotaException(message: String) : IllegalStateException(message)

interface ArtifactStore {
  /** Stores a payload the caller owns. [owner] keeps it alive until [release]. */
  suspend fun put(
    mimeType: String,
    privacyScope: PrivacyScope,
    owner: String,
    source: InputStream,
  ): ArtifactRef

  /** Stores a payload computed from [parents]. The scope is the strictest of [parents] and [atMost]. */
  suspend fun putDerived(
    mimeType: String,
    parents: List<ArtifactRef>,
    owner: String,
    source: InputStream,
    atMost: PrivacyScope = PrivacyScope.PAIRED_PEER_ALLOWED,
  ): ArtifactRef

  /** Returns the stored record, or null if the handle is unknown, reclaimed or altered. */
  suspend fun verify(ref: ArtifactRef): ArtifactRef?

  suspend fun open(ref: ArtifactRef): InputStream

  suspend fun retain(ref: ArtifactRef, owner: String)

  /** Drops every reference held by [owner]. Payloads with no owner left are reclaimed by [sweep]. */
  suspend fun release(owner: String)

  suspend fun sweep(): Long
}

suspend fun ArtifactStore.putBytes(
  bytes: ByteArray,
  mimeType: String,
  privacyScope: PrivacyScope,
  owner: String,
): ArtifactRef = put(mimeType, privacyScope, owner, bytes.inputStream())

suspend fun ArtifactStore.readBytes(ref: ArtifactRef): ByteArray = open(ref).use { it.readBytes() }
