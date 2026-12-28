plugins {
  application
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.kotlin.serialization)
}

kotlin {
  jvmToolchain(21)
}

application {
  mainClass = "ai.symbiotic.tools.macpeer.MainKt"
  applicationName = "symbiotic-mac-peer"
}

dependencies {
  implementation(project(":core:host"))
  implementation(project(":core:peer"))
  implementation(libs.okhttp)
  implementation(libs.sqlite.jdbc)
  testImplementation(testFixtures(project(":core:host")))
  testImplementation(libs.junit)
}
