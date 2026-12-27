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
  testImplementation(project(":core:providers"))
  testImplementation(testFixtures(project(":core:host")))
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
}
