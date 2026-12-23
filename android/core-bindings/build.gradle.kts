// SPDX-License-Identifier: MPL-2.0
//
// Builds the Rust core (../../core) for each Android ABI with cargo-ndk, and
// generates its Kotlin bindings with UniFFI. Each variant gets its own core,
// under build/; the bindings go to src/main/kotlin/generated (git-ignored),
// which AGP picks up as ordinary sources.
//
// Needs: Rust, `cargo install cargo-ndk` and the Android Rust targets. The
// NDK is the one pinned as `ndk` in libs.versions.toml; AGP finds it in the
// Android SDK and cargo-ndk is pointed at it. Install that version first: if it
// is missing, the cargoNdk tasks can fail with "NDK is not installed".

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

    // Older versions of this build left libraries in src/main/jniLibs.
    sourceSets["main"].jniLibs.directories.clear()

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
val generatedDir = layout.projectDirectory.dir("src/main/kotlin/generated")
val abis = listOf("arm64-v8a", "armeabi-v7a", "x86_64")

/** Builds libpairline_core.so for each ABI with cargo-ndk. */
abstract class CargoNdk : Exec() {
    @get:Input
    abstract val release: Property<Boolean>

    @get:OutputDirectory
    abstract val libsDir: DirectoryProperty

    @get:Internal
    abstract val ndkDir: DirectoryProperty

    /** Folders whose real place must not end up in the library, and what to call them instead. */
    @get:Internal
    abstract val hiddenPaths: MapProperty<String, String>

    @TaskAction
    override fun exec() {
        val libs = libsDir.get().asFile
        libs.deleteRecursively()
        val args = mutableListOf("cargo", "ndk", "--platform", "26", "-o", libs.absolutePath)
        ABIS.forEach { args += listOf("-t", it) }
        args += listOf("build", "--locked", "-p", "p2p-ffi", "--lib")
        if (release.get()) args += "--release"
        commandLine(args)
        // Same NDK as AGP, whatever ANDROID_NDK_HOME/ROOT say in the shell.
        val ndk = ndkDir.get().asFile.absolutePath
        environment("ANDROID_NDK_HOME", ndk)
        environment("ANDROID_NDK_ROOT", ndk)
        // Panic messages name source files by their full path, which would
        // publish the builder's user name and differ from machine to machine.
        // The encoded form allows spaces in paths.
        val remap = hiddenPaths.get().map { (path, name) -> "--remap-path-prefix=$path=$name" }
        environment("CARGO_ENCODED_RUSTFLAGS", remap.joinToString("\u001f"))
        super.exec()

        // Debug libraries still have it in the debug information of C code,
        // which AGP strips when it packages the APK.
        if (!release.get()) return
        val home = System.getProperty("user.home")
        val traces = listOf(home, home.replace('\\', '/')).map { it.toByteArray() }
        libs.walk().filter { it.extension == "so" }.forEach { lib ->
            val bytes = lib.readBytes()
            if (traces.any { bytes.contains(it) }) throw GradleException("$lib contains the path of the home folder")
        }
    }

    private fun ByteArray.contains(part: ByteArray): Boolean =
        (0..size - part.size).any { start -> part.indices.all { this[start + it] == part[it] } }

    private companion object {
        val ABIS = listOf("arm64-v8a", "armeabi-v7a", "x86_64")
    }
}

androidComponents.onVariants { variant ->
    val cargoNdk = tasks.register<CargoNdk>("cargoNdk${variant.name.replaceFirstChar(Char::uppercase)}") {
        group = "rust"
        description = "Builds the ${variant.buildType} core for each ABI with cargo-ndk."
        workingDir = coreDir.asFile
        inputs.dir(coreDir.dir("crates"))
        inputs.files(coreDir.file("Cargo.toml"), coreDir.file("Cargo.lock"))
        inputs.dir(rootProject.layout.projectDirectory.dir("../proto"))
        release = variant.buildType == "release"
        ndkDir = androidComponents.sdkComponents.ndkDirectory
        // The last match wins, so the more precise ones come last.
        val home = System.getProperty("user.home")
        hiddenPaths.put(home, "home")
        hiddenPaths.put(System.getenv("RUSTUP_HOME") ?: File(home, ".rustup").path, "rustup")
        hiddenPaths.put(System.getenv("CARGO_HOME") ?: File(home, ".cargo").path, "cargo")
        hiddenPaths.put(rootProject.projectDir.parentFile.path, "pairline")
    }
    variant.sources.jniLibs!!.addGeneratedSourceDirectory(cargoNdk, CargoNdk::libsDir)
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
    commandLine("cargo", "build", "--locked", "-p", "p2p-ffi", "--features", "bindgen", "--lib")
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
        "cargo", "run", "--locked", "-p", "p2p-ffi", "--features", "bindgen", "--bin", "uniffi-bindgen", "--",
        "generate", "--library", "target/debug/$hostLibName",
        "--language", "kotlin", "--no-format",
        "--out-dir", generatedDir.asFile.absolutePath,
    )
}

tasks.named("preBuild") {
    dependsOn(uniffiBindgen)
}
