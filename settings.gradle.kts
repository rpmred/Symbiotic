import java.security.MessageDigest
pluginManagement {
  repositories {
    google {
      content {
        includeGroupByRegex("androidx.*")
        includeGroupByRegex("com\\.android.*")
        includeGroupByRegex("com\\.google.*")
        includeGroupByRegex("org\\.chromium.*")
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
        includeGroupByRegex("org\\.chromium.*")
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
include(":core:domain")
include(":core:transport")
include(":core:registry")
include(":engine:media3")
include(":adapter:voicebox")
include(":adapter:opennotebook")
include(":adapter:comfyui")
include(":adapter:airi")
include(":adapter:xybrid")
include(":adapter:frontier")

// Consume Cutchemist's pinned headless graph without configuring its desktop or UI projects.
val graphScripts = file("gradle/cutchemist")
val graphKey = MessageDigest.getInstance("SHA-256").apply {
  graphScripts.listFiles()!!.sortedBy { it.name }.filter { it.isFile }.forEach { update(it.readBytes()) }
}.digest().joinToString("") { "%02x".format(it) }.take(16)
val graphCache = file(".gradle/cutchemist")
val graphBuild = graphCache.resolve(graphKey)
if (!graphBuild.isDirectory) {
  val checkout = providers.gradleProperty("cutchemistDir").orElse("${System.getProperty("user.home")}/cutchemist")
  providers.exec {
    commandLine("sh", graphScripts.resolve("prepare.sh"), checkout.get(), graphCache, graphKey)
  }.result.get().assertNormalExitValue()
}
includeBuild(graphBuild) {
  name = "cutchemist"
  dependencySubstitution {
    substitute(module("ai.cut.chemist:graph")).using(project(":shared"))
  }
}
