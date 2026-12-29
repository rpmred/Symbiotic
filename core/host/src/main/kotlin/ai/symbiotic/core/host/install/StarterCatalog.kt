package ai.symbiotic.core.host.install

import ai.symbiotic.core.contracts.mesh.DetectScenes
import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.contracts.mesh.EmbedText
import ai.symbiotic.core.contracts.mesh.GenerateText
import ai.symbiotic.core.spi.BundleConstraints
import ai.symbiotic.core.spi.BundleFile
import ai.symbiotic.core.spi.BundleManifest
import ai.symbiotic.core.spi.FileRole
import ai.symbiotic.core.spi.SmokeCheck

/** Reviewed bundles. Each URL names an immutable revision, and each digest was read from that revision. */
object StarterCatalog {
  const val LITERT_LM_PLUGIN = "litert-lm"
  const val LITERT_LM_GPU_PLUGIN = "litert-lm.gpu"
  const val LLAMA_CPP_PLUGIN = "llama.cpp"
  const val SCENES_PLUGIN = "litert.scenes"

  private val smoke = SmokeCheck("What is the capital of France?", "(?i)paris")

  /**
   * Engine A. The 8-bit file, because the smaller 4-bit one named the wrong capital in this smoke
   * check, and its own model card reports the same kind of mistake.
   */
  val qwen3LiteRt = BundleManifest(
    id = "qwen3-0.6b-litertlm",
    version = "8d42ab5f",
    family = "qwen3",
    operations = setOf(GenerateText.id),
    pluginIds = setOf(LITERT_LM_PLUGIN, LITERT_LM_GPU_PLUGIN),
    files = listOf(
      BundleFile(
        role = FileRole.WEIGHTS,
        name = "Qwen3-0.6B.litertlm",
        sha256 = Digest("c5f39b4191926786c3e6668b62af4d6eb15248dfc7a5348252a9b406f33f2108"),
        byteSize = 613_722_264,
        url = "https://huggingface.co/litert-community/Qwen3-0.6B/resolve/" +
          "8d42ab5f1db14cad987fac57aeb17d070f9e180d/Qwen3-0.6B.litertlm",
      ),
    ),
    license = "Apache-2.0",
    sourceRevision = "litert-community/Qwen3-0.6B@8d42ab5f1db14cad987fac57aeb17d070f9e180d",
    quantization = "dynamic int8 weights",
    maxContextTokens = 4_096,
    // Peak private memory that the model card reports for the CPU.
    estimatedFootprintBytes = 2_697L shl 20,
    constraints = BundleConstraints(abis = listOf("arm64-v8a", "x86_64"), minTotalRamBytes = 7_000_000_000),
    smokeCheck = smoke,
  )

  /** Engine B, on a separate C++ runtime. The smaller file, so a clean installation starts with it. */
  val qwen25Gguf = BundleManifest(
    id = "qwen2.5-0.5b-instruct-gguf",
    version = "9217f5db",
    family = "qwen2",
    operations = setOf(GenerateText.id, EmbedText.id),
    pluginIds = setOf(LLAMA_CPP_PLUGIN),
    files = listOf(
      BundleFile(
        role = FileRole.WEIGHTS,
        name = "qwen2.5-0.5b-instruct-q4_k_m.gguf",
        sha256 = Digest("74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db"),
        byteSize = 491_400_032,
        url = "https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/" +
          "9217f5db79a29953eb74d5343926648285ec7e67/qwen2.5-0.5b-instruct-q4_k_m.gguf",
      ),
    ),
    license = "Apache-2.0",
    sourceRevision = "Qwen/Qwen2.5-0.5B-Instruct-GGUF@9217f5db79a29953eb74d5343926648285ec7e67",
    quantization = "Q4_K_M",
    maxContextTokens = 8_192,
    estimatedFootprintBytes = 750L shl 20,
    constraints = BundleConstraints(abis = listOf("arm64-v8a", "x86_64"), minTotalRamBytes = 4_000_000_000),
    smokeCheck = smoke,
  )

  /** Describes pictures as vectors, for finding cuts in a clip. The plugin tests it whenever it loads. */
  val sceneModel = BundleManifest(
    id = "mobilenet-v3-small-embedder",
    version = "1",
    family = "mobilenet-v3",
    operations = setOf(DetectScenes.id),
    pluginIds = setOf(SCENES_PLUGIN),
    files = listOf(
      BundleFile(
        role = FileRole.WEIGHTS,
        name = "mobilenet_v3_small.tflite",
        sha256 = Digest("bbbb4c51a55a53905af1daec995ca1aae355046f8839bb8c9f5ce9271394bc40"),
        byteSize = 4_117_670,
        url = "https://storage.googleapis.com/mediapipe-models/image_embedder/mobilenet_v3_small/float32/1/mobilenet_v3_small.tflite",
      ),
    ),
    license = "Apache-2.0",
    sourceRevision = "mediapipe-models/image_embedder/mobilenet_v3_small/float32/1",
    quantization = "none",
    maxContextTokens = 0,
    estimatedFootprintBytes = 30L shl 20,
    constraints = BundleConstraints(abis = listOf("arm64-v8a", "x86_64")),
  )

  val all = listOf(qwen3LiteRt, qwen25Gguf, sceneModel)
}
