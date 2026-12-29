package ai.symbiotic.core.host

import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.GenerateText
import ai.symbiotic.core.host.install.InstallException
import ai.symbiotic.core.host.install.InstallPhase
import ai.symbiotic.core.host.install.ManagedBundleInstaller
import ai.symbiotic.core.host.install.StarterCatalog
import ai.symbiotic.core.spi.BundleConstraints
import ai.symbiotic.core.spi.BundleFile
import ai.symbiotic.core.spi.BundleManifest
import ai.symbiotic.core.spi.DeviceInfo
import ai.symbiotic.core.spi.FileRole
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.random.Random
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Uses a real HTTP server, because resuming depends on real range and validator headers. */
class ManagedBundleInstallerTest {
  private val dir = tempDir()
  private val pool = Executors.newCachedThreadPool()
  private val requests = CopyOnWriteArrayList<String?>()
  private var content = Random(1).nextBytes(300_000)
  private var etag: String? = "\"v1\""
  private var cutAfter: Int? = null
  private var ignoreRange = false
  private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
    executor = pool
    createContext("/model.bin") { exchange ->
      val range = exchange.requestHeaders.getFirst("Range")
      requests += range
      etag?.let { exchange.responseHeaders.add("ETag", it) }
      val matches = exchange.requestHeaders.getFirst("If-Range") == etag
      val from = if (range != null && matches && !ignoreRange) range.removePrefix("bytes=").removeSuffix("-").toInt() else 0
      if (from > 0) exchange.responseHeaders.add("Content-Range", "bytes $from-${content.size - 1}/${content.size}")
      exchange.sendResponseHeaders(if (from > 0) 206 else 200, (content.size - from).toLong())
      val end = cutAfter ?: content.size
      runCatching {
        exchange.responseBody.write(content, from, end - from)
        exchange.responseBody.flush()
      }
      exchange.close()
    }
    start()
  }
  private val manifest = manifestFor(content)
  private val device = DeviceInfo("fp", "Pixel", "Tensor", listOf("arm64-v8a"), 36, 12L shl 30)

  @After
  fun tearDown() {
    server.stop(0)
    pool.shutdownNow()
    dir.deleteRecursively()
  }

  private fun manifestFor(bytes: ByteArray) = BundleManifest(
    id = "test", version = "1", family = "test", operations = setOf(GenerateText.id), pluginIds = setOf("p"),
    files = listOf(
      BundleFile(
        FileRole.WEIGHTS, "model.bin", Digest.of(bytes), bytes.size.toLong(),
        "http://127.0.0.1:${server.address.port}/model.bin",
      ),
    ),
    license = "test", sourceRevision = "1", quantization = "none", maxContextTokens = 10, estimatedFootprintBytes = 1,
  )

  private fun installer(free: Long = Long.MAX_VALUE, policy: (Long) -> String? = { null }) =
    ManagedBundleInstaller(dir, listOf(manifest), device, OkHttpClient(), { free }, policy)

  private fun failure(installer: ManagedBundleInstaller): Throwable =
    runCatching { runBlocking { installer.ensureInstalled(manifest.digest) } }.exceptionOrNull()!!

  @Test
  fun aReviewedNewRuntimeCanUseAlreadyVerifiedWeightsWithoutDownloadingAgain() = runBlocking {
    installer().ensureInstalled(manifest.digest)
    val updated = manifest.copy(pluginIds = setOf("p", "gpu"))
    assertEquals(manifest.digest, updated.digest)
    val restarted = ManagedBundleInstaller(dir, listOf(updated), device, OkHttpClient(), { Long.MAX_VALUE }, { null })
    restarted.ensureInstalled(updated.digest)
    assertEquals(updated.pluginIds, restarted.bundles().single().pluginIds)
    assertEquals(1, requests.size)
  }

  @Test
  fun anInterruptedDownloadResumesInANewProcess() = runBlocking {
    cutAfter = 100_000
    failure(installer())
    assertTrue(installer().bundles().isEmpty())
    cutAfter = null
    val restarted = installer()
    assertEquals(InstallPhase.FAILED, restarted.status.value[manifest.digest]!!.phase)
    restarted.ensureInstalled(manifest.digest)
    assertEquals("bytes=100000-", requests.last())
    val bundle = restarted.bundles().single()
    assertEquals(Digest.of(content), bundle.file(FileRole.WEIGHTS)!!.inputStream().use { Digest.of(it) })
    assertEquals(InstallPhase.INSTALLED, restarted.status.value[manifest.digest]!!.phase)
  }

  @Test
  fun aChangedRemoteFileRestartsAndNeverBecomesActive() = runBlocking {
    cutAfter = 100_000
    failure(installer())
    cutAfter = null
    content = Random(2).nextBytes(content.size)
    etag = "\"v2\""
    val error = failure(installer())
    assertTrue(error.message!!, error.message!!.contains("SHA-256"))
    assertTrue(installer().bundles().isEmpty())
  }

  @Test
  fun aServerThatIgnoresRangesStillInstallsCorrectly() = runBlocking {
    cutAfter = 50_000
    failure(installer())
    cutAfter = null
    ignoreRange = true
    val installer = installer()
    installer.ensureInstalled(manifest.digest)
    assertEquals(1, installer.bundles().size)
  }

  @Test
  fun withoutAValidatorTheDownloadStartsOver() = runBlocking {
    etag = null
    cutAfter = 50_000
    failure(installer())
    cutAfter = null
    installer().ensureInstalled(manifest.digest)
    assertNull(requests.last())
  }

  @Test
  fun corruptPartialBytesAreRejectedThenRecovered() = runBlocking {
    cutAfter = 100_000
    failure(installer())
    cutAfter = null
    val part = dir.walk().single { it.name == "model.bin.part" }
    part.writeBytes(part.readBytes().also { it[5] = (it[5] + 1).toByte() })
    assertTrue(failure(installer()).message!!.contains("SHA-256"))
    assertTrue(installer().bundles().isEmpty())
    val installer = installer()
    installer.ensureInstalled(manifest.digest)
    assertEquals(1, installer.bundles().size)
  }

  @Test
  fun lowSpaceAndPolicyStopTheDownloadBeforeAnyRequest() {
    val space = failure(installer(free = 1_000)) as InstallException
    assertTrue(space.message!!.contains("free"))
    val metered = installer(policy = { "Waiting for Wi-Fi" })
    failure(metered)
    assertEquals(InstallPhase.WAITING, metered.status.value[manifest.digest]!!.phase)
    assertTrue(requests.isEmpty())
  }

  @Test
  fun concurrentRequestsShareOneDownload() = runBlocking {
    val installer = installer()
    (1..8).map { async { installer.ensureInstalled(manifest.digest) } }.awaitAll()
    assertEquals(1, requests.size)
  }

  @Test
  fun localImportsPassTheSameChecks() = runBlocking {
    val installer = installer()
    val wrong = runCatching { installer.importLocal(manifest) { ByteArray(content.size).inputStream() } }
    assertTrue(wrong.isFailure)
    assertTrue(installer.bundles().isEmpty())
    installer.importLocal(manifest) { content.inputStream() }
    assertEquals(1, installer.bundles().size)
    assertTrue(requests.isEmpty())
    installer.remove(manifest.digest)
    assertTrue(installer.bundles().isEmpty())
  }

  @Test
  fun theCatalogOnlyOffersWhatTheDeviceCanRun() = runBlocking {
    fun installer(device: DeviceInfo) = ManagedBundleInstaller(dir, StarterCatalog.all, device, OkHttpClient())
    assertEquals(StarterCatalog.qwen25Gguf, installer(device).installableFor(GenerateText.id, null))
    val small = device.copy(totalRamBytes = 5_000_000_000)
    assertEquals(StarterCatalog.qwen25Gguf, installer(small).installableFor(GenerateText.id, null))
    assertNull(installer(device.copy(abis = listOf("armeabi-v7a"))).installableFor(GenerateText.id, null))
    assertEquals("Needs arm64-v8a, device has x86", device.copy(abis = listOf("x86")).problemWith(BundleConstraints()))
  }
}
