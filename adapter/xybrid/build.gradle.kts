plugins {
  alias(libs.plugins.android.library)
  alias(libs.plugins.kotlin.serialization)
}

android {
  namespace = "ai.symbiotic.adapter.xybrid"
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
  api(project(":core:contracts"))
  api(project(":core:spi"))
  if (providers.gradleProperty("symbioticCutchemist").orNull == "true") {
    compileOnly(libs.xybrid.kotlin)
    testImplementation(libs.xybrid.kotlin)
  } else {
    api(libs.xybrid.kotlin)
  }
  constraints {
    // The version that Xybrid asks for cannot load on x86_64 devices with 16 KB pages.
    api(libs.jna)
  }
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.serialization.json)
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
}
