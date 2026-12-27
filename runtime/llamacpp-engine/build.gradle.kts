plugins {
  alias(libs.plugins.kotlin.jvm)
}

kotlin {
  jvmToolchain(21)
}

dependencies {
  api(project(":core:spi"))
  implementation(libs.kotlinx.serialization.json)
  testImplementation(testFixtures(project(":core:host")))
  testImplementation(libs.junit)
}

// Builds the same C++ for this machine, so the JNI layer is tested without a phone.
val buildHostLibrary = tasks.register<Exec>("buildHostLibrary") {
  val output = layout.buildDirectory.dir("host-native")
  inputs.dir("src/main/cpp")
  outputs.dir(output)
  commandLine("sh", "src/main/cpp/build-host.sh", output.get().asFile.path)
}

tasks.test {
  dependsOn(buildHostLibrary)
  systemProperty("java.library.path", layout.buildDirectory.dir("host-native").get().asFile.path)
}
