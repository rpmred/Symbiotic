plugins {
  alias(libs.plugins.android.library)
  alias(libs.plugins.kotlin.serialization)
}

android {
  namespace = "ai.symbiotic.runtime.litertlm"
  compileSdk {
    version = release(37) {
      minorApiLevel = 2
    }
  }

  defaultConfig {
    minSdk = 29
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
  }

  buildFeatures {
    aidl = true
  }
}

kotlin {
  jvmToolchain(21)
}

dependencies {
  api(project(":core:spi"))
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.serialization.json)
  implementation(libs.litertlm.android) {
    // Use the accelerator below without pulling in a second copy of the LiteRT Java classes.
    exclude(group = "com.google.ai.edge.litert", module = "litert-gpu")
  }
  implementation(libs.litert.gpu) { isTransitive = false }
}
