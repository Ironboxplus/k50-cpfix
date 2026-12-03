// UI prototype of the cpfix app: replays real data recorded on the phone (design/data), no root,
// separate package, never part of a release. Screenshots: Roborazzi (Robolectric) in CI.
plugins {
    id("com.android.application") version "9.5.2"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21"
    id("io.github.takahirom.roborazzi") version "1.81.0"
}

android {
    namespace = "top.ironbox.cpfix.proto"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "top.ironbox.cpfix.proto"
        minSdk = 34
        targetSdk = 37
        versionCode = 1
        versionName = "proto"
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets["main"].apply {
        // the real app's ui and model sources (see syncShared)
        kotlin.srcDir(layout.buildDirectory.dir("generated/shared").get().asFile)
        assets.srcDir("../data")
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

val syncShared = tasks.register<Sync>("syncShared") {
    // the app's page (ui/), its model and rules, and the test-side loader of the recorded session; only the
    // root shell access (Root, Repository, MainActivity) stays out
    from("../../app/src/main/kotlin/top/ironbox/cpfix") {
        include("*.kt", "ui/**")
        exclude("MainActivity.kt", "Root.kt", "Repository.kt")
    }
    from("../../app/src/test/kotlin/top/ironbox/cpfix") {
        include("SessionJson.kt")
    }
    into(layout.buildDirectory.dir("generated/shared/top/ironbox/cpfix"))
}
tasks.named("preBuild") { dependsOn(syncShared) }

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.11.01")
    implementation(composeBom)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.activity:activity-compose:1.13.0")

    testImplementation(composeBom)
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.81.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.81.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-junit-rule:1.81.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
