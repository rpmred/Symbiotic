plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
  alias(libs.plugins.kotlin.serialization)
}

// Recorded with every receipt, so a measurement can be traced to the code that produced it.
val gitCommit = providers.exec { commandLine("git", "rev-parse", "--short=12", "HEAD") }.standardOutput.asText.map { it.trim() }

android {
  namespace = "ai.symbiotic.app"
  compileSdk {
    version = release(37) {
      minorApiLevel = 2
    }
  }

  defaultConfig {
    applicationId = "ai.symbiotic.app"
    minSdk = 29
    targetSdk = 37
    versionCode = 1
    versionName = "0.1.0-alpha01"
    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    // The inference engines exist only for these two.
    ndk.abiFilters += listOf("arm64-v8a", "x86_64")
    buildConfigField("String", "GIT_COMMIT", "\"${gitCommit.get()}\"")
  }

  buildTypes {
    debug {
      if (providers.gradleProperty("symbioticProof").orNull == "true") applicationIdSuffix = ".proof"
    }
    release {
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      // Debug builds keep every ABI so they still run on x86_64 cloud devices.
      ndk {
        //noinspection ChromeOsAbiSupport
        abiFilters += "arm64-v8a"
      }
    }
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
  }

  buildFeatures {
    compose = true
    aidl = false
    buildConfig = true
    shaders = false
  }

  // The logic tests of the other modules run on a server in every build. Compiling them here as well
  // lets a device run the same tests, with Android's own SQLite, TLS and core library.
  sourceSets.named("androidTest") {
    listOf(
      "core/contracts", "core/domain", "core/host", "core/providers", "core/registry", "core/workflow",
      "adapter/airi", "adapter/comfyui", "adapter/frontier", "adapter/opennotebook", "adapter/voicebox", "adapter/xybrid",
      "feature/companion", "feature/notebook", "runtime/llamacpp-engine", "tools/mac-peer",
    ).forEach { kotlin.srcDir("../$it/src/test/kotlin") }
    kotlin.srcDir("../core/host/src/testFixtures/kotlin")
  }

  packaging {
    jniLibs.useLegacyPackaging = true
    resources {
      excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
  }
}

kotlin {
  jvmToolchain(21)
}

// Xybrid ships ORT 1.23.2 inside its AAR. The Java bindings in Cutchemist require
// ORT 1.26.0. Keep exactly one provider for the native ABI, independent of dependency order.
if (providers.gradleProperty("symbioticCutchemist").orNull == "true") {
  val xybridBundle by configurations.creating { isTransitive = false }
  dependencies { xybridBundle(libs.xybrid.kotlin) }
  val xybridContents = zipTree(xybridBundle.singleFile)
  val xybridWithSharedOrt by tasks.registering(Zip::class) {
    from(xybridContents)
    exclude("jni/*/libonnxruntime.so")
    archiveFileName.set("xybrid-shared-ort.aar")
    destinationDirectory.set(layout.buildDirectory.dir("shared-runtime"))
  }

  dependencies {
    implementation(files(xybridWithSharedOrt))
    implementation("net.java.dev.jna:jna:${libs.versions.jna.get()}@aar")
    implementation("ai.cut.chemist:graph:88f0b1b")
  }
}

dependencies {
  // Symbiotic Core, Engine & Adapters
  implementation(project(":core:contracts"))
  implementation(project(":core:domain"))
  implementation(project(":core:host"))
  implementation(project(":core:peer"))
  implementation(project(":core:providers"))
  implementation(project(":core:workflow"))
  implementation(project(":core:transport"))
  implementation(project(":core:registry"))
  implementation(project(":engine:media3"))
  implementation(project(":adapter:voicebox"))
  implementation(project(":adapter:opennotebook"))
  implementation(project(":adapter:comfyui"))
  implementation(project(":adapter:airi"))
  implementation(project(":adapter:xybrid"))
  implementation(project(":adapter:frontier"))
  implementation(project(":engine:media3"))
  implementation(project(":feature:companion"))
  implementation(project(":feature:notebook"))
  implementation(project(":runtime:litertlm"))
  implementation(project(":runtime:llamacpp"))
  implementation(project(":runtime:scenes"))

  // Compose BOM (2026.12.00)
  val composeBom = platform(libs.androidx.compose.bom)
  implementation(composeBom)
  androidTestImplementation(composeBom)

  // Core Android & Lifecycle
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.activity.compose)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  implementation(libs.androidx.datastore.preferences)
  implementation(libs.androidx.work.runtime.ktx)
  implementation(libs.okhttp)
  implementation(libs.kotlinx.coroutines.android)

  // Jetpack Compose & Material 3
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.material.icons.extended)
  debugImplementation(libs.androidx.compose.ui.tooling)

  // Jetpack Navigation 3
  implementation(libs.androidx.navigation3.ui)
  implementation(libs.androidx.navigation3.runtime)
  implementation(libs.androidx.lifecycle.viewmodel.navigation3)

  // Media rendering (ComfyUI generated images / portraits)
  implementation(libs.webrtc)
  implementation(libs.coil.compose)
  implementation(libs.coil.network.okhttp)

  // Unit & Instrumented Tests
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.ktor.client.mock)
  androidTestImplementation(project(":tools:mac-peer")) { exclude(group = "org.xerial") }
  androidTestImplementation(libs.kotlinx.coroutines.test)
  androidTestImplementation(libs.ktor.client.mock)
  androidTestImplementation(libs.okhttp.mockwebserver)
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  debugImplementation(libs.androidx.compose.ui.test.manifest)
  androidTestImplementation(libs.androidx.test.core)
  androidTestImplementation(libs.androidx.test.ext.junit)
  androidTestImplementation(libs.androidx.test.runner)
  androidTestImplementation(libs.androidx.test.espresso.core)
}
