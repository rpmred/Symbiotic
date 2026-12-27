plugins {
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.kotlin.serialization)
}

kotlin {
  jvmToolchain(21)
}

dependencies {
  api(project(":core:contracts"))
  api(project(":core:spi"))
  implementation(libs.okhttp.tls)
  testImplementation(project(":core:host"))
  testImplementation(libs.junit)
  testImplementation(libs.sqlite.jdbc)
}
