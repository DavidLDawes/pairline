// SPDX-License-Identifier: MPL-2.0
//
// Builds the Rust core (../../core) for each Android ABI with cargo-ndk, and
// generates its Kotlin bindings with UniFFI. Outputs go to src/main/jniLibs
// and src/main/kotlin/generated (both git-ignored), which AGP picks up as
// ordinary sources.
//
// Needs: Rust, `cargo install cargo-ndk`, the Android Rust targets, and an
// NDK (ANDROID_NDK_HOME, or the NDK inside the Android SDK).

import org.gradle.internal.os.OperatingSystem

plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "io.github.davidldawes.pairline.core"
    compileSdk = 37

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
val release = providers.gradleProperty("rustRelease").map { it.toBoolean() }.orElse(false)

val cargoNdkBuild by tasks.registering(Exec::class) {
    group = "rust"
    description = "Builds libpairline_core.so for each ABI with cargo-ndk."
    workingDir = coreDir.asFile
    inputs.dir(coreDir.dir("crates"))
    inputs.file(coreDir.file("Cargo.lock"))
    inputs.dir(rootProject.layout.projectDirectory.dir("../proto"))
    outputs.dir(jniLibsDir)
    val args = mutableListOf("cargo", "ndk", "--platform", "26", "-o", jniLibsDir.asFile.absolutePath)
    abis.forEach { args += listOf("-t", it) }
    args += listOf("build", "-p", "p2p-ffi", "--lib")
    if (release.get()) args += "--release"
    commandLine(args)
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
    commandLine("cargo", "build", "-p", "p2p-ffi", "--lib")
}

val uniffiBindgen by tasks.registering(Exec::class) {
    group = "rust"
    description = "Generates Kotlin bindings for the core with UniFFI."
    dependsOn(cargoHostBuild)
    workingDir = coreDir.asFile
    inputs.file(coreDir.file("target/debug/$hostLibName"))
    outputs.dir(generatedDir)
    commandLine(
        "cargo", "run", "-p", "p2p-ffi", "--bin", "uniffi-bindgen", "--",
        "generate", "--library", "target/debug/$hostLibName",
        "--language", "kotlin", "--no-format",
        "--out-dir", generatedDir.asFile.absolutePath,
    )
}

tasks.named("preBuild") {
    dependsOn(cargoNdkBuild, uniffiBindgen)
}
