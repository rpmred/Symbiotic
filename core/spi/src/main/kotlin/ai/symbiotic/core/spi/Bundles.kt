package ai.symbiotic.core.spi

import ai.symbiotic.core.contracts.mesh.Digest
import java.io.File
import kotlinx.serialization.Serializable

@Serializable
enum class FileRole { WEIGHTS, TOKENIZER, PROCESSOR, CONFIG, LICENSE }

@Serializable
data class BundleFile(
  val role: FileRole,
  /** Relative to the bundle directory, with no directory part. */
  val name: String,
  val sha256: Digest,
  val byteSize: Long,
  /** Null for a bundle that is only imported from local files. */
  val url: String? = null,
) {
  init {
    require(name.isNotBlank() && name != "." && name != ".." && name.none { it == '/' || it == '\\' }) {
      "Unsafe bundle file name '$name'"
    }
    require(byteSize > 0) { "$name has no size" }
  }
}

/** A deterministic check that a freshly loaded model answers sensibly. */
@Serializable
data class SmokeCheck(val prompt: String, val expectedPattern: String, val maxOutputTokens: Int = 32)

@Serializable
data class BundleConstraints(
  val abis: List<String> = listOf("arm64-v8a"),
  val minApi: Int = 29,
  val minTotalRamBytes: Long = 0,
  /** Empty means any SoC. Otherwise the device's SoC model must match one of these. */
  val socModels: List<String> = emptyList(),
)

@Serializable
data class BundleManifest(
  val id: String,
  val version: String,
  val family: String,
  val operations: Set<String>,
  /** Plugins whose current version was reviewed against this bundle. */
  val pluginIds: Set<String>,
  val files: List<BundleFile>,
  val license: String,
  val sourceRevision: String,
  val quantization: String,
  val maxContextTokens: Int,
  val estimatedFootprintBytes: Long,
  val constraints: BundleConstraints = BundleConstraints(),
  val smokeCheck: SmokeCheck? = null,
  /** Engine settings such as a prompt suffix, read by the plugin. */
  val runtime: Map<String, String> = emptyMap(),
) {
  init {
    require(files.isNotEmpty()) { "Bundle $id lists no files" }
    require(files.distinctBy { it.name }.size == files.size) { "Bundle $id lists a file twice" }
  }

  val downloadBytes: Long get() = files.sumOf { it.byteSize }

  /** Identity of the bundle: every file, its role and the settings that change its output. */
  val digest: Digest
    get() = Digest.ofParts(
      id,
      version,
      *files.sortedBy { it.name }.flatMap { listOf(it.role.name, it.name, it.sha256.sha256Hex) }.toTypedArray(),
      *runtime.toSortedMap().flatMap { listOf(it.key, it.value) }.toTypedArray(),
    )
}

@Serializable
enum class BundleOrigin {
  /** Downloaded or imported and hashed by Symbiotic. */
  MANAGED,

  /** Held by a vendor SDK, which owns its download and verification. */
  SDK_MANAGED,

  /** Part of Android. */
  SYSTEM,

  /** Code compiled into the application, with no weights. */
  BUILT_IN,

  /** Weights live on another machine. */
  REMOTE,
}

/** Something a plugin can load. Only an [InventorySource] or the installer may produce one. */
data class VerifiedBundle(
  val digest: Digest,
  val displayName: String,
  val origin: BundleOrigin,
  val pluginIds: Set<String>,
  val operations: Set<String>,
  val footprintBytes: Long,
  val diskBytes: Long,
  val directory: File? = null,
  val manifest: BundleManifest? = null,
  /** The SDK's or system's own name and version for the asset. */
  val assetId: String? = null,
) {
  fun file(role: FileRole): File? {
    val entry = manifest?.files?.firstOrNull { it.role == role } ?: return null
    return directory?.resolve(entry.name)
  }
}

interface InventorySource {
  val sourceId: String

  /** Lists only complete, verified assets. Reading it never downloads or loads anything. */
  suspend fun bundles(): List<VerifiedBundle>
}
