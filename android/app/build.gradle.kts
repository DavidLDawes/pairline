// SPDX-License-Identifier: MPL-2.0
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    // Navigation 3 saves the back stack by serialising its keys.
    alias(libs.plugins.kotlin.serialization)
    // Lists the Android libraries and their licences for the About page.
    alias(libs.plugins.aboutlibraries)
}

aboutLibraries {
    // No network at build time: names, versions and licences come from the
    // libraries' Maven POMs, licence texts and corrections from aboutlibraries/.
    offlineMode = true
    collect {
        configPath = file("aboutlibraries")
    }
    export {
        excludeFields.addAll("developers", "funding", "scm", "description")
    }
    license {
        // Apache-2.0 anywhere; any other licence only for the library named
        // here, whose text is in aboutlibraries/licenses under the same key.
        // Anything new fails the build: check it is compatible with MPL-2.0
        // and add its text.
        strictMode = com.mikepenz.aboutlibraries.plugin.StrictMode.FAIL
        allowedLicenses.add("Apache-2.0")
        allowedLicensesMap = mapOf(
            "MIT" to listOf("org.checkerframework:checker-qual"),
            // libyuv, inside CameraX's native image library.
            "BSD-3-Clause" to listOf("androidx.camera:camera-core"),
            // JNA is Apache-2.0 or LGPL-2.1-or-later; Pairline takes Apache-2.0.
            "LGPL-2.1-or-later" to listOf("net.java.dev.jna:jna"),
            // SQLCipher's own BSD-style licence: its POM gives only a URL, so
            // the key is the name set in aboutlibraries/licenses/sqlcipher.json.
            "SQLCipher licence (BSD-style)" to listOf("net.zetetic:sqlcipher-android"),
        )
    }
}

// Release signing comes from outside the repository: set these four in
// ~/.gradle/gradle.properties or pass them with -P. Without pairline.keystore,
// release APKs come out unsigned, as F-Droid builds them.
val releaseKeystore = providers.gradleProperty("pairline.keystore")

android {
    namespace = "io.github.davidldawes.pairline"
    compileSdk = 37
    ndkVersion = libs.versions.ndk.get()

    defaultConfig {
        applicationId = "io.github.davidldawes.pairline"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
        // The ABIs the Rust core is built for. JNA ships more, and packaging
        // those would let the app install where the core is missing.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
    }

    // play: Google Play build (FCM push in phase 4).
    // foss: F-Droid build (UnifiedPush only, no Google services).
    flavorDimensions += "distribution"
    productFlavors {
        create("play") {
            dimension = "distribution"
        }
        create("foss") {
            dimension = "distribution"
            versionNameSuffix = "-foss"
        }
    }

    signingConfigs {
        if (releaseKeystore.isPresent) {
            create("release") {
                storeFile = file(releaseKeystore.get())
                storePassword = providers.gradleProperty("pairline.keystore.password").get()
                keyAlias = providers.gradleProperty("pairline.key.alias").get()
                keyPassword = providers.gradleProperty("pairline.key.password").get()
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }

    // The dependency list AGP adds to APKs is encrypted with Google's key;
    // F-Droid refuses APKs that carry it. App bundles (Play) keep it.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(project(":core-bindings"))
    implementation(project(":data"))
    implementation(project(":net"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.kotlinx.serialization.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.view)
    implementation(libs.zxing.core)
    implementation(libs.androidx.exifinterface)
    implementation(libs.kotlinx.coroutines.android)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)

    testImplementation(libs.junit)
}
