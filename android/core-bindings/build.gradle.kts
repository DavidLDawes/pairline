// SPDX-License-Identifier: MPL-2.0
//
// Builds the Rust core (../../core) for each Android ABI with cargo-ndk, and
// generates its Kotlin bindings with UniFFI. Outputs go to src/main/jniLibs
// and src/main/kotlin/generated (both git-ignored), which AGP picks up as
// ordinary sources.
//
// Needs: Rust, `cargo install cargo-ndk` and the Android Rust targets. The
// NDK is the one pinned as `ndk` in libs.versions.toml; AGP finds it in the
// Android SDK and cargo-ndk is pointed at it. Install that version first: if it
// is missing, cargoNdkBuild can fail with "NDK is not installed".

import org.gradle.internal.os.OperatingSystem

plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "io.github.davidldawes.pairline.core"
    compileSdk = 37
    ndkVersion = libs.versions.ndk.get()

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(libs.jna) {
        artifact { type = "aar" }
    }
}

val coreDir = rootProject.layout.projectDirectory.dir("../core")
val jniLibsDir = layout.projectDirectory.dir("src/main/jniLibs")
val generatedDir = layout.projectDirectory.dir("src/main/kotlin/generated")
val abis = listOf("arm64-v8a", "armeabi-v7a", "x86_64")
// A release build of the core for release tasks, a debug one otherwise;
// -PrustRelease=true|false overrides. Debug and release variants share
// jniLibs, so a run that builds both (plain `assemble`) gets a debug core.
val release = providers.gradleProperty("rustRelease").map { it.toBoolean() }
    .orElse(provider { gradle.startParameter.taskNames.any { "Release" in it } })
val ndkDir = androidComponents.sdkComponents.ndkDirectory

val cargoNdkBuild by tasks.registering(Exec::class) {
    group = "rust"
    description = "Builds libpairline_core.so for each ABI with cargo-ndk."
    workingDir = coreDir.asFile
    inputs.dir(coreDir.dir("crates"))
    inputs.file(coreDir.file("Cargo.lock"))
    inputs.dir(rootProject.layout.projectDirectory.dir("../proto"))
    inputs.property("rustRelease", release)
    outputs.dir(jniLibsDir)
    val args = mutableListOf("cargo", "ndk", "--platform", "26", "-o", jniLibsDir.asFile.absolutePath)
    abis.forEach { args += listOf("-t", it) }
    args += listOf("build", "-p", "p2p-ffi", "--lib")
    if (release.get()) args += "--release"
    commandLine(args)
    doFirst {
        // Same NDK as AGP, whatever ANDROID_NDK_HOME/ROOT say in the shell.
        val ndk = ndkDir.get().asFile.absolutePath
        environment("ANDROID_NDK_HOME", ndk)
        environment("ANDROID_NDK_ROOT", ndk)
    }
}

val hostLibName = when {
    OperatingSystem.current().isMacOsX -> "libpairline_core.dylib"
    OperatingSystem.current().isWindows -> "pairline_core.dll"
    else -> "libpairline_core.so"
}

val cargoHostBuild by tasks.registering(Exec::class) {
    group = "rust"
    description = "Builds the core for the host, which UniFFI reads to generate bindings."
    workingDir = coreDir.asFile
    inputs.dir(coreDir.dir("crates"))
    outputs.file(coreDir.file("target/debug/$hostLibName"))
    // Same features as uniffiBindgen, so the two don't rebuild each other's library.
    commandLine("cargo", "build", "-p", "p2p-ffi", "--features", "bindgen", "--lib")
}

val uniffiBindgen by tasks.registering(Exec::class) {
    group = "rust"
    description = "Generates Kotlin bindings for the core with UniFFI."
    dependsOn(cargoHostBuild)
    workingDir = coreDir.asFile
    inputs.file(coreDir.file("target/debug/$hostLibName"))
    // Generator settings: changing them alone doesn't rebuild the library.
    inputs.file(coreDir.file("crates/p2p-ffi/uniffi.toml"))
    outputs.dir(generatedDir)
    commandLine(
        "cargo", "run", "-p", "p2p-ffi", "--features", "bindgen", "--bin", "uniffi-bindgen", "--",
        "generate", "--library", "target/debug/$hostLibName",
        "--language", "kotlin", "--no-format",
        "--out-dir", generatedDir.asFile.absolutePath,
    )
}

tasks.named("preBuild") {
    dependsOn(cargoNdkBuild, uniffiBindgen)
}
