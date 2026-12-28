plugins {
  alias(libs.plugins.android.library)
}

// Packages the native half of :runtime:llamacpp-engine. The Kotlin half stays testable on the JVM.
android {
  namespace = "ai.symbiotic.runtime.llamacpp.packaging"
  compileSdk {
    version = release(37) {
      minorApiLevel = 2
    }
  }

  defaultConfig {
    minSdk = 29
    ndk {
      abiFilters += listOf("arm64-v8a", "x86_64")
    }
    externalNativeBuild {
      cmake {
        // Unoptimised kernels are too slow to use, so debug builds are optimised as well.
        arguments += listOf("-DANDROID_STL=c++_static", "-DCMAKE_BUILD_TYPE=Release")
        targets += "symbiotic_llama"
      }
    }
  }

  externalNativeBuild {
    cmake {
      path = file("../llamacpp-engine/src/main/cpp/CMakeLists.txt")
    }
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
  }
}

dependencies {
  api(project(":runtime:llamacpp-engine"))
}
