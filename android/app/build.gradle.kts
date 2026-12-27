plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.pideck"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.pideck"
        minSdk = 24          // Galaxy Tab S2 tops out at Android 7.0 (API 24)
        targetSdk = 35
        versionCode = 5
        versionName = "0.5.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Sideload-only for now: sign release with the debug key so it installs easily.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    testOptions {
        unitTests.isIncludeAndroidResources = true      // for the Robolectric screen tests
        unitTests.all {
            it.maxParallelForks = 2
            it.maxHeapSize = "2g"
            // Optional: ./gradlew testDebugUnitTest -PqemuBuildDir=/path/to/espressif/qemu/build
            val qemu = (project.findProperty("qemuBuildDir") as String?) ?: System.getenv("QEMU_BUILD_DIR") ?: ""
            it.inputs.property("qemuBuildDir", qemu)
            it.systemProperty("qemu.build.dir", qemu)
            val fw = (project.findProperty("e2eFirmwareDir") as String?) ?: ""
            it.inputs.property("e2eFirmwareDir", fw)
            it.systemProperty("e2e.firmware.dir", fw)
            // e.g. -ProbolectricSdks=24 to run the screen tests on one Android version only
            (project.findProperty("robolectricSdks") as String?)?.let { v -> it.inputs.property("sdks", v); it.systemProperty("robolectric.enabledSdks", v) }
            for ((prop, sys) in listOf("agentUrl" to "agent.url", "agentToken" to "agent.token",
                    "vncUser" to "vnc.user", "vncPassword" to "vnc.password", "vncCertSha256" to "vnc.cert.sha256",
                    "otaFirmwareDir" to "ota.firmware.dir", "otaTap" to "ota.tap", "screenshotDir" to "screenshot.dir",
                    "vncScreenshot" to "vnc.screenshot", "vncTigerPassword" to "vnc.tiger.password")) {
                val v = (project.findProperty(prop) as String?) ?: ""
                it.inputs.property(prop, v)
                it.systemProperty(sys, v)
            }
        }
    }
    packaging {
        resources.excludes += setOf(
            "META-INF/versions/*/OSGI-INF/MANIFEST.MF",
            "META-INF/{AL2.0,LGPL2.1}",
        )
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.04.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.1")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")        // agent REST + WebSocket
    implementation("com.github.mwiede:jsch:0.2.26")             // SSH (maintained JSch fork)
    implementation("org.bouncycastle:bcprov-jdk18on:1.80")      // ed25519/curve25519 for SSH on old Android
    implementation("com.github.mik3y:usb-serial-for-android:3.9.0")  // CP210x, CH340, FTDI, CDC-ACM over USB OTG

    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.15.1")          // runs the real screens on the JVM
    testImplementation(platform("androidx.compose:compose-bom:2025.04.01"))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("org.json:json:20240303")   // real org.json for JVM tests (Android's is a stub)
}
