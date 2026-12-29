plugins {
    id("com.android.application") version "8.7.3"
    kotlin("android") version "2.1.0"
}

// Emulator-only helper app for TunnelTrafficTest. It exists because
// instrumented tests run in the target app's process/UID, and Badban
// is excluded from its own VPN — so test-process traffic bypasses the
// TUN entirely and proves nothing. This probe is a separate package
// with its own UID, i.e. a genuine "other app" whose DNS/TCP traffic
// must travel through the tunnel. It is never part of the release.
android {
    namespace = "app.windbro.probe"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.windbro.probe"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release { isMinifyEnabled = false }
        debug { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint { abortOnError = true }
}
