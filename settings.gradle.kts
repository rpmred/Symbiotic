pluginManagement {
  repositories {
    google {
      content {
        includeGroupByRegex("androidx.*")
        includeGroupByRegex("com\\.android.*")
        includeGroupByRegex("com\\.google.*")
      }
    }
    mavenCentral()
    gradlePluginPortal()
  }
}

dependencyResolutionManagement {
  repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
  repositories {
    google {
      content {
        includeGroupByRegex("androidx.*")
        includeGroupByRegex("com\\.android.*")
        includeGroupByRegex("com\\.google.*")
      }
    }
    mavenCentral()
  }
}

plugins {
  id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "Symbiotic"

include(":app")
include(":core:contracts")
include(":core:spi")
include(":core:host")
include(":core:peer")
include(":core:providers")
include(":core:workflow")
include(":core:domain")
include(":core:transport")
include(":core:registry")
include(":engine:media3")
include(":feature:notebook")
include(":feature:companion")
include(":runtime:llamacpp-engine")
include(":runtime:llamacpp")
include(":runtime:litertlm")
include(":runtime:scenes")
include(":adapter:voicebox")
include(":adapter:opennotebook")
include(":adapter:comfyui")
include(":adapter:airi")
include(":adapter:xybrid")
include(":adapter:frontier")
include(":tools:mac-peer")
