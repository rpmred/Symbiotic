plugins {
  alias(libs.plugins.android.library)
}

android {
  namespace = "ai.symbiotic.runtime.scenes"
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
}

kotlin {
  jvmToolchain(21)
}

dependencies {
  api(project(":core:spi"))
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.serialization.json)
  // The build of LiteRT that LiteRT-LM already brings. Another one would add the same classes twice.
  implementation(libs.litert.ynnpack)
}
