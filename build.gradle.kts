// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
  alias(libs.plugins.android.application) apply false
  alias(libs.plugins.android.library) apply false
  alias(libs.plugins.kotlin.jvm) apply false
  alias(libs.plugins.compose.compiler) apply false
  alias(libs.plugins.kotlin.serialization) apply false
}

tasks.register("jvmTest") {
  group = "verification"
  description = "Runs every test that needs no Android SDK."
  dependsOn(
    listOf(
      "core:contracts", "core:host", "core:domain", "core:providers", "core:registry", "core:workflow",
      "feature:notebook", "feature:companion", "runtime:llamacpp-engine", "tools:mac-peer",
      "adapter:voicebox", "adapter:opennotebook", "adapter:comfyui", "adapter:frontier",
    ).map { ":$it:test" },
  )
}
