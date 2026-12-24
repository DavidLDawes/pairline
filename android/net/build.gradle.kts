// SPDX-License-Identifier: MPL-2.0
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "io.github.davidldawes.pairline.net"
    compileSdk = 37

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        // android.util.Log does nothing in unit tests.
        unitTests.isReturnDefaultValues = true
        unitTests.all {
            // Unit tests run against the real core: the host build that
            // :core-bindings makes for UniFFI.
            it.systemProperty("jna.library.path", rootDir.resolve("../core/target/debug").canonicalPath)
            // HostPeer, a manual test against a real phone, runs only when given a directory.
            for (name in listOf("hostPeer", "hostPeerMode", "hostPeerSeconds", "hostPeerAddress", "internetTest")) {
                providers.gradleProperty(name).orNull?.let { value -> it.systemProperty("pairline.$name", value) }
            }
        }
    }
}

dependencies {
    implementation(project(":core-bindings"))
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    // The desktop jar: the Android AAR has no native code for the host.
    testImplementation(libs.jna)
    // Only for HostPeer: DNS-SD on the computer, standing in for a phone.
    testImplementation(libs.jmdns)
}
