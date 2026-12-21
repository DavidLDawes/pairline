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
        unitTests.all {
            // Unit tests run against the real core: the host build that
            // :core-bindings makes for UniFFI.
            it.systemProperty("jna.library.path", rootDir.resolve("../core/target/debug").canonicalPath)
        }
    }
}

dependencies {
    implementation(project(":core-bindings"))
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    // The desktop jar: the Android AAR has no native code for the host.
    testImplementation(libs.jna)
}
