package ai.symbiotic.core.host.install

import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.ModelPin
import ai.symbiotic.core.host.BundleProvisioner
import ai.symbiotic.core.host.moveInto
import ai.symbiotic.core.host.writeAtomically
import ai.symbiotic.core.spi.BundleFile
import ai.symbiotic.core.spi.BundleManifest
import ai.symbiotic.core.spi.BundleOrigin
import ai.symbiotic.core.spi.DeviceInfo
import ai.symbiotic.core.spi.InventorySource
import ai.symbiotic.core.spi.VerifiedBundle
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

@Serializable
enum class InstallPhase { PLANNED, WAITING, DOWNLOADING, VERIFYING, INSTALLED, FAILED }

@Serializable
data class InstallStatus(
  val bundleId: String,
  val phase: InstallPhase,
  val doneBytes: Long,
  val totalBytes: Long,
  val problem: String? = null,
  val attempts: Int = 0,
)

/** The install cannot succeed by retrying the same bytes, so it needs a new manifest or more space. */
class InstallException(message: String, val retryable: Boolean) : IOException(message)

/**
 * Installs only bundles from [catalog]. A bundle becomes visible to routing in one atomic rename,
 * after every file matched its pinned size and SHA-256.
 */
class ManagedBundleInstaller(
  private val root: File,
  private val catalog: List<BundleManifest>,
  private val device: DeviceInfo,
  private val http: OkHttpClient,
  private val freeBytes: () -> Long = { root.usableSpace },
  /** Returns why a download of this size may not start now, or null. */
  private val downloadPolicy: (Long) -> String? = { null },
  private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : InventorySource, BundleProvisioner {
  @Serializable
  private data class PartMeta(val url: String, val validator: String?)

  override val sourceId = "managed"

  private val installed = root.resolve("installed")
  private val staging = root.resolve("staging")
  private val active = HashMap<Digest, Deferred<Unit>>()
  private val _status = MutableStateFlow<Map<Digest, InstallStatus>>(emptyMap())

  /** Progress, retries and failure causes. The last state of each install survives a restart. */
  val status: StateFlow<Map<Digest, InstallStatus>> = _status

  init {
    check(installed.isDirectory || installed.mkdirs()) { "Cannot create $installed" }
    check(staging.isDirectory || staging.mkdirs()) { "Cannot create $staging" }
    _status.value = catalog.mapNotNull { manifest ->
      val file = statusFile(manifest.digest).takeIf { it.exists() } ?: return@mapNotNull null
      runCatching { manifest.digest to Json.decodeFromString(InstallStatus.serializer(), file.readText()) }.getOrNull()
    }.toMap()
  }

  override suspend fun bundles(): List<VerifiedBundle> = withContext(Dispatchers.IO) {
    installed.listFiles().orEmpty().sortedBy { it.name }.mapNotNull { readInstalled(it) }
  }

  /** The smallest reviewed bundle for [operationId] that this device can run. */
  override suspend fun installableFor(operationId: String, pin: ModelPin?): BundleManifest? = catalog
    .filter { operationId in it.operations && device.problemWith(it.constraints) == null }
    .filter { pin == null || (it.digest == pin.bundleDigest && (pin.pluginId == null || pin.pluginId in it.pluginIds)) }
    .filter { !directory(it.digest).exists() }
    .minByOrNull { it.downloadBytes }

  override suspend fun ensureInstalled(digest: Digest) {
    val manifest = catalog.firstOrNull { it.digest == digest }
      ?: throw InstallException("${digest.short} is not in the reviewed catalog", retryable = false)
    install(manifest) { file, target, onBytes -> download(file, target, onBytes) }
  }

  /** Installs from files the user picked, through the same manifest and digest checks. */
  suspend fun importLocal(manifest: BundleManifest, open: (BundleFile) -> InputStream?) {
    require(catalog.any { it.digest == manifest.digest }) { "Only reviewed bundles can be imported" }
    install(manifest) { file, target, onBytes ->
      val source = open(file) ?: throw InstallException("${file.name} was not provided", retryable = false)
      source.use { copy(it, target, file, append = false, onBytes) }
    }
  }

  override suspend fun remove(digest: Digest) = withContext(Dispatchers.IO) {
    synchronized(active) { active[digest] }?.cancel()
    val dir = directory(digest)
    if (dir.exists()) {
      // Renamed first, so a crash halfway through the delete cannot leave a partial bundle visible.
      val trash = staging.resolve("${digest.sha256Hex}.deleted")
      trash.deleteRecursively()
      moveInto(dir, trash)
      trash.deleteRecursively()
    }
    staging.resolve(digest.sha256Hex).deleteRecursively()
    statusFile(digest).delete()
    _status.update { it - digest }
  }

  private suspend fun install(
    manifest: BundleManifest,
    fetch: suspend (BundleFile, File, (Long) -> Unit) -> Unit,
  ) {
    val digest = manifest.digest
    val task = synchronized(active) {
      if (readInstalled(directory(digest)) != null) return
      // The shared task outlives any one caller, so one cancelled request cannot stop the others.
      active[digest] ?: scope.async { installNow(manifest, fetch) }.also { started ->
        active[digest] = started
        started.invokeOnCompletion { synchronized(active) { if (active[digest] === started) active -= digest } }
      }
    }
    task.await()
  }

  private suspend fun installNow(
    manifest: BundleManifest,
    fetch: suspend (BundleFile, File, (Long) -> Unit) -> Unit,
  ) {
    val digest = manifest.digest
    val stage = staging.resolve(digest.sha256Hex)
    val total = manifest.downloadBytes
    val attempts = (_status.value[digest]?.attempts ?: 0) + 1
    fun report(phase: InstallPhase, done: Long, problem: String? = null) {
      val next = InstallStatus(manifest.id, phase, done, total, problem, attempts)
      val previous = _status.value[digest]
      _status.update { it + (digest to next) }
      // Byte counts stay in memory. Only a change of phase or cause is written.
      if (previous?.phase != phase || previous.problem != problem) {
        writeAtomically(statusFile(digest), Json.encodeToString(InstallStatus.serializer(), next))
      }
    }
    try {
      device.problemWith(manifest.constraints)?.let { throw InstallException(it, retryable = false) }
      stage.mkdirs()
      val have = manifest.files.sumOf { stage.resolve(it.name).length() + part(stage, it).length() }
      report(InstallPhase.PLANNED, have)
      val needed = total - have + RESERVE_BYTES
      if (freeBytes() < needed) {
        throw InstallException("Needs ${needed shr 20} MB free, only ${freeBytes() shr 20} MB available", retryable = true)
      }
      downloadPolicy(total - have)?.let {
        report(InstallPhase.WAITING, have, it)
        throw InstallException(it, retryable = true)
      }
      var finished = 0L
      for (file in manifest.files) {
        val target = stage.resolve(file.name)
        if (target.length() != file.byteSize) {
          report(InstallPhase.DOWNLOADING, finished)
          val part = part(stage, file)
          fetch(file, part) { report(InstallPhase.DOWNLOADING, finished + it) }
          report(InstallPhase.VERIFYING, finished + file.byteSize)
          verify(file, part)
          moveInto(part, target)
          meta(part).delete()
        }
        finished += file.byteSize
      }
      stage.resolve(MANIFEST).writeText(Json.encodeToString(BundleManifest.serializer(), manifest))
      moveInto(stage, directory(digest))
      report(InstallPhase.INSTALLED, total)
    } catch (e: IOException) {
      val waiting = _status.value[digest]?.phase == InstallPhase.WAITING
      if (!waiting) report(InstallPhase.FAILED, _status.value[digest]?.doneBytes ?: 0, e.message ?: "I/O error")
      throw e
    }
  }

  private suspend fun verify(file: BundleFile, part: File) {
    val actual = runInterruptible(Dispatchers.IO) { part.inputStream().use { Digest.of(it) } }
    if (part.length() != file.byteSize || actual != file.sha256) {
      part.delete()
      meta(part).delete()
      throw InstallException("${file.name} does not match its reviewed SHA-256", retryable = false)
    }
  }

  private suspend fun download(file: BundleFile, part: File, onBytes: (Long) -> Unit) {
    val url = file.url ?: throw InstallException("${file.name} can only be imported from a local file", retryable = false)
    val saved = meta(part).takeIf { it.exists() }
      ?.let { runCatching { Json.decodeFromString(PartMeta.serializer(), it.readText()) }.getOrNull() }
    // Without a validator there is no proof that the rest belongs to the same revision.
    val offset = if (saved?.url == url && saved.validator != null) part.length() else 0L
    if (offset == file.byteSize) return
    val request = Request.Builder().url(url).header("Accept-Encoding", "identity").apply {
      if (offset > 0) {
        header("Range", "bytes=$offset-")
        header("If-Range", saved!!.validator!!)
      }
    }.build()
    runInterruptible(Dispatchers.IO) { http.newCall(request).execute() }.use { response ->
      when (response.code) {
        206 -> {
          val range = response.header("Content-Range")
          if (range != "bytes $offset-${file.byteSize - 1}/${file.byteSize}" || validator(response) != saved?.validator) {
            part.delete()
            meta(part).delete()
            throw InstallException("${file.name} changed on the server, starting over", retryable = true)
          }
          copy(response.body.byteStream(), part, file, append = true, onBytes)
        }
        200 -> {
          // The server sent the whole file: it ignored the range, or the file changed.
          part.delete()
          writeAtomically(meta(part), Json.encodeToString(PartMeta.serializer(), PartMeta(url, validator(response))))
          copy(response.body.byteStream(), part, file, append = false, onBytes)
        }
        416 -> {
          part.delete()
          meta(part).delete()
          throw InstallException("${file.name} is shorter on the server, starting over", retryable = true)
        }
        else -> throw InstallException("${file.name}: HTTP ${response.code}", retryable = response.code >= 500 || response.code == 429)
      }
    }
  }

  private suspend fun copy(source: InputStream, target: File, file: BundleFile, append: Boolean, onBytes: (Long) -> Unit) {
    var size = if (append) target.length() else 0L
    val context = currentCoroutineContext()
    runInterruptible(Dispatchers.IO) {
      FileOutputStream(target, append).use { out ->
        val buffer = ByteArray(1 shl 16)
        var reported = size
        while (true) {
          context.ensureActive()
          val n = source.read(buffer)
          if (n < 0) break
          size += n
          if (size > file.byteSize) {
            target.delete()
            throw InstallException("${file.name} is larger than its manifest says", retryable = false)
          }
          out.write(buffer, 0, n)
          if (size - reported >= REPORT_STEP) {
            reported = size
            onBytes(size)
          }
        }
        out.fd.sync()
      }
    }
    if (size < file.byteSize) throw InstallException("${file.name} stopped at $size of ${file.byteSize} bytes", retryable = true)
  }

  /** Only a strong ETag or a Last-Modified date proves two responses are the same bytes. */
  private fun validator(response: Response): String? =
    response.header("ETag")?.takeUnless { it.startsWith("W/") } ?: response.header("Last-Modified")

  private fun readInstalled(dir: File): VerifiedBundle? {
    val saved = runCatching {
      Json.decodeFromString(BundleManifest.serializer(), dir.resolve(MANIFEST).readText())
    }.getOrNull() ?: return null
    // A runtime can be added for identical reviewed weights without another download.
    val manifest = catalog.firstOrNull { it.digest == saved.digest } ?: saved
    val digest = manifest.digest
    if (dir.name != digest.sha256Hex || manifest.files.any { dir.resolve(it.name).length() != it.byteSize }) return null
    return VerifiedBundle(
      digest = digest,
      displayName = "${manifest.id} ${manifest.version}",
      origin = BundleOrigin.MANAGED,
      pluginIds = manifest.pluginIds,
      operations = manifest.operations,
      footprintBytes = manifest.estimatedFootprintBytes,
      diskBytes = manifest.downloadBytes,
      directory = dir,
      manifest = manifest,
    )
  }

  private fun directory(digest: Digest) = installed.resolve(digest.sha256Hex)

  private fun part(stage: File, file: BundleFile) = stage.resolve("${file.name}.part")

  private fun meta(part: File) = File(part.parentFile, "${part.name}.meta")

  private fun statusFile(digest: Digest) = staging.resolve("${digest.sha256Hex}.status.json")

  private companion object {
    const val MANIFEST = "manifest.json"
    const val RESERVE_BYTES = 64L shl 20
    const val REPORT_STEP = 1L shl 20
  }
}
