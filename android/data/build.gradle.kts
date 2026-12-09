// SPDX-License-Identifier: MPL-2.0
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "io.github.davidldawes.pairline.data"
    compileSdk = 37

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":core-bindings"))
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
}
