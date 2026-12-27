plugins {
  alias(libs.plugins.kotlin.jvm)
}

kotlin {
  jvmToolchain(21)
}

dependencies {
  api(project(":core:contracts"))
  testImplementation(testFixtures(project(":core:host")))
  testImplementation(libs.junit)
}
