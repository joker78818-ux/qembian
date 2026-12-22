// qembian-9210: the Nokia 9210 Communicator (RAE-3, Series 80, EKA1) on Android
// (android-9210/README.md): QEMU 11.1.3 with our nokia9210 board (src/qemu-ngage) inside
// libqemu-ngage.so, built by android-9210/native/build.sh into
// ../../build/android-9210/jniLibs and picked up here.
plugins {
    id("com.android.application")
}

// stamp the source commit into the APK: the error screen shows it, so a screenshot names the
// exact build (a stale artifact once cost a diagnosis cycle, 2026-12-22)
val gitHash = try {
    providers.exec { commandLine("git", "rev-parse", "--short", "HEAD") }
        .standardOutput.asText.get().trim()
} catch (e: Exception) {
    "unknown"
}

android {
    // a call above minSdk without a version check fails the release build (the hosted app's
    // WindowInsets bug, 2026-12-03); back is eaten on purpose (the phone's Esc), not a gesture bug
    lint {
        fatal += "NewApi"
        disable += "GestureBackNavigation"
    }
    namespace = "org.qembian.phone9210"
    compileSdk = 36
    buildFeatures { buildConfig = true }
    ndkVersion = "28.2.13676358"
    defaultConfig {
        applicationId = "org.qembian.phone9210"
        minSdk = 30        // the native build's API level (android-9210/native/build.sh)
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
        buildConfigField("String", "GIT_HASH", "\"$gitHash\"")
        ndk { abiFilters += "arm64-v8a" }   // libqemu-ngage.so is built for arm64-v8a only
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")   // local installs only
        }
    }
    // the native part is built by android-9210/native/build.sh (QEMU + our board): its output is picked up here
    sourceSets["main"].jniLibs.srcDir("../../build/android-9210/jniLibs")
    packaging { jniLibs { useLegacyPackaging = true } }   // extracted: QEMU's library is large, mmap'ed once
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
