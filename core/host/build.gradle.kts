plugins {
  `java-test-fixtures`
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.kotlin.serialization)
}

kotlin {
  jvmToolchain(21)
}

dependencies {
  api(project(":core:contracts"))
  api(project(":core:spi"))
  implementation(libs.okhttp)
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testFixturesImplementation(libs.sqlite.jdbc)
}
