package ai.symbiotic.core.host

import ai.symbiotic.core.contracts.mesh.ArtifactId
import ai.symbiotic.core.contracts.mesh.ArtifactQuotaException
import ai.symbiotic.core.contracts.mesh.ArtifactRef
import ai.symbiotic.core.contracts.mesh.ArtifactStore
import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.PrivacyScope
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Payloads live once per digest under `blobs/`. The index maps each handle to its scope and owners.
 * The same bytes stored under two scopes get two handles, so a looser copy never loosens a stricter one.
 */
class FileArtifactStore(
  private val root: File,
  private val maxTotalBytes: Long = 4L shl 30,
) : ArtifactStore {
  @Serializable
  private data class Entry(val ref: ArtifactRef, val owners: Set<String>)

  @Serializable
  private data class Index(val entries: List<Entry> = emptyList())

  private val mutex = Mutex()
  private val blobs = root.resolve("blobs")
  private val staging = root.resolve("staging")
  private val indexFile = root.resolve("index.json")
  private val entries = LinkedHashMap<ArtifactId, Entry>()

  init {
    staging.deleteRecursively()
    check(blobs.isDirectory || blobs.mkdirs()) { "Cannot create $blobs" }
    check(staging.mkdirs()) { "Cannot create $staging" }
    if (indexFile.exists()) {
      Json.decodeFromString(Index.serializer(), indexFile.readText()).entries
        .filter { blob(it.ref.digest).length() == it.ref.byteSize }
        .forEach { entries[it.ref.id] = it }
    }
  }

  override suspend fun put(
    mimeType: String,
    privacyScope: PrivacyScope,
    owner: String,
    source: InputStream,
  ): ArtifactRef = withContext(Dispatchers.IO) {
    val temp = File.createTempFile("put", ".part", staging)
    try {
      val md = MessageDigest.getInstance("SHA-256")
      val budget = maxTotalBytes - mutex.withLock { storedBytes() }
      var size = 0L
      temp.outputStream().use { out ->
        val buffer = ByteArray(1 shl 16)
        while (true) {
          val n = source.read(buffer)
          if (n < 0) break
          size += n
          if (size > budget) throw ArtifactQuotaException("The artifact store is limited to $maxTotalBytes bytes")
          md.update(buffer, 0, n)
          out.write(buffer, 0, n)
        }
        out.fd.sync()
      }
      val digest = Digest.fromRaw(md.digest())
      val id = ArtifactId(Digest.ofParts(digest.sha256Hex, mimeType, privacyScope.name).sha256Hex)
      val ref = ArtifactRef(id, digest, mimeType, size, privacyScope)
      mutex.withLock {
        val target = blob(digest)
        if (!target.exists()) {
          target.parentFile.mkdirs()
          moveInto(temp, target)
        }
        entries[id] = Entry(ref, entries[id]?.owners.orEmpty() + owner)
        persist()
      }
      ref
    } finally {
      temp.delete()
    }
  }

  override suspend fun putDerived(
    mimeType: String,
    parents: List<ArtifactRef>,
    owner: String,
    source: InputStream,
    atMost: PrivacyScope,
  ): ArtifactRef {
    val scopes = parents.map { parent ->
      val known = verify(parent) ?: throw FileNotFoundException("Unknown parent artifact ${parent.id.value}")
      known.privacyScope
    }
    return put(mimeType, PrivacyScope.strictest(scopes + atMost), owner, source)
  }

  override suspend fun verify(ref: ArtifactRef): ArtifactRef? =
    mutex.withLock { entries[ref.id]?.ref?.takeIf { it == ref } }

  override suspend fun open(ref: ArtifactRef): InputStream {
    val known = verify(ref) ?: throw FileNotFoundException("Unknown artifact ${ref.id.value}")
    return withContext(Dispatchers.IO) { blob(known.digest).inputStream() }
  }

  /** For handing a payload to another process through a file descriptor. */
  suspend fun file(ref: ArtifactRef): File {
    val known = verify(ref) ?: throw FileNotFoundException("Unknown artifact ${ref.id.value}")
    return blob(known.digest)
  }

  override suspend fun retain(ref: ArtifactRef, owner: String) = mutex.withLock {
    val entry = entries[ref.id]?.takeIf { it.ref == ref }
      ?: throw FileNotFoundException("Unknown artifact ${ref.id.value}")
    if (owner !in entry.owners) {
      entries[ref.id] = entry.copy(owners = entry.owners + owner)
      persist()
    }
  }

  override suspend fun release(owner: String) = mutex.withLock {
    var changed = false
    for ((id, entry) in entries.toMap()) {
      if (owner in entry.owners) {
        entries[id] = entry.copy(owners = entry.owners - owner)
        changed = true
      }
    }
    if (changed) persist()
  }

  override suspend fun sweep(): Long = withContext(Dispatchers.IO) {
    mutex.withLock {
      if (entries.values.removeAll { it.owners.isEmpty() }) persist()
      val live = entries.values.mapTo(HashSet()) { it.ref.digest.sha256Hex }
      var freed = 0L
      blobs.walkBottomUp().filter { it.isFile && it.name !in live }.forEach {
        val size = it.length()
        if (it.delete()) freed += size
      }
      freed
    }
  }

  private fun storedBytes(): Long = entries.values.distinctBy { it.ref.digest }.sumOf { it.ref.byteSize }

  private fun blob(digest: Digest): File = blobs.resolve(digest.sha256Hex.take(2)).resolve(digest.sha256Hex)

  private fun persist() = writeAtomically(indexFile, Json.encodeToString(Index.serializer(), Index(entries.values.toList())))
}
