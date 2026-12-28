plugins {
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.kotlin.serialization)
}

kotlin {
  jvmToolchain(21)
}

dependencies {
  api(project(":core:contracts"))
  api(project(":core:transport"))
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.ktor.client.mock)
}

if (providers.gradleProperty("symbioticHostProof").orNull == "true") {
  kotlin.sourceSets.named("test") { kotlin.srcDir("src/integration/kotlin") }
  dependencies {
    testImplementation(project(":core:registry"))
    testImplementation(project(":core:providers"))
    testImplementation(testFixtures(project(":core:host")))
    testImplementation(project(":adapter:opennotebook"))
    testImplementation(project(":adapter:airi"))
    testImplementation(project(":adapter:voicebox"))
  }
  tasks.test {
    workingDir = rootProject.projectDir
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
  }
}
