plugins {
    id("ai.cut.chemist.kmp-library")
}

kotlin {
    android { namespace = "ai.cut.chemist.graph" }
    sourceSets {
        commonMain.dependencies {
            api(project(":core-contract"))
            api(project(":core-capture"))
            api(project(":core-runtime"))
            implementation(project(":lab-experiments"))
        }
        androidMain.dependencies {
            implementation(project(":core-ml"))
            implementation("androidx.work:work-runtime-ktx:2.12.0")
        }
    }
}
