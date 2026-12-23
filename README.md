# Pairline

Private, end-to-end encrypted messaging between phones you pair in person.

Two phones on the same Wi-Fi pair by scanning a QR code. After that they talk
directly over the local network using the [Noise Protocol
Framework](https://noiseprotocol.org/), with no accounts and no servers. Key
exchange is hybrid: X25519 plus post-quantum ML-KEM-1024.
Internet connections, calls and optional offline delivery come in later phases.

> **Status:** early development (phase 1). The Rust protocol core (QR pairing,
> sessions, rekeying) works and is tested, and CI builds both Android flavours.
> The Android app can pair two phones by QR code, connect them by typed IP
> address and exchange texts, tested between two emulators. Texts are kept in an
> encrypted database and sent once the other phone is connected. Paired phones
> on the same Wi-Fi find each other and connect by themselves (tested with one
> real phone). Chats have their own screens, with unread counts and delivery
> marks, and files of any size can be sent, resuming after a dropped
> connection; each paired phone has an auto-accept setting for files, off by
> default, and one to turn files from it off altogether. Where the Wi-Fi keeps phones apart, one phone can start a hotspot for
> the two (tested between emulators). Connections stay up with the app in the background, and new texts
> and files raise notifications. Not ready for real use, and not
> yet security-reviewed.

## Layout

```
proto/            Wire messages (envelope.proto), shared by everything
core/             Rust workspace: the protocol core
  crates/p2p-core     Sans-IO protocol: keys, framing, pairing, sessions
  crates/p2p-ffi      UniFFI bindings (Kotlin now, Swift later)
  crates/p2p-testkit  In-memory end-to-end tests
  fuzz/               cargo-fuzz targets (nightly)
  deny.toml           Dependency licence and advisory policy
android/          Android app (Kotlin, Jetpack Compose)
  app/                UI; build flavours `play` and `foss`
  core-bindings/      Generated Kotlin bindings + native libraries
  data/               Encrypted storage and Keystore key wrapping
  net/                Sockets, discovery, connection management
server/           Relay and mailbox (later phases; empty for now)
docs/             Design and protocol documents
```

## Building

**Rust core** (needs Rust 1.89+):

```sh
cd core
cargo test --workspace --all-features
cargo clippy --workspace --all-targets --all-features -- -D warnings
cargo deny check          # needs `cargo install cargo-deny`
```

**Android app** (needs Android SDK + NDK, `cargo install cargo-ndk --version 4.1.2 --locked`, and the
Android Rust targets):

```sh
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
sdkmanager --install "ndk;30.0.16248370"
cd android
./gradlew assemblePlayDebug assembleFossDebug
./gradlew :net:testDebugUnitTest      # networking tests, on the host
./gradlew :app:testPlayDebugUnitTest  # QR code tests
./gradlew assemblePlayRelease assembleFossRelease  # minified, with a release Rust core
```

Release APKs are unsigned unless `pairline.keystore`,
`pairline.keystore.password`, `pairline.key.alias` and `pairline.key.password`
are set, for example in `~/.gradle/gradle.properties`; keep them out of the
repository.

The `core-bindings` module builds the Rust core for each ABI with `cargo-ndk`
and generates the Kotlin bindings with UniFFI as part of the Gradle build. The
NDK version is pinned as `ndk` in `android/gradle/libs.versions.toml`. Install
that version first, because Gradle may not download it for you; the build then
points `cargo-ndk` at it. Each variant gets its own core, so a release APK never
carries a debug one. Paths on the building machine are replaced in the library,
and a release build fails if the home folder's path is still in it.

**Changing a library or plugin version:** Gradle checks every download against
`android/gradle/verification-metadata.xml` and stops at one it doesn't know. Add
the new hashes from an empty Gradle home, since Gradle leaves out files it has
already cached, and look through the diff:

```sh
cd android
./gradlew -g /tmp/gradle-home --no-build-cache --rerun-tasks --write-verification-metadata sha256 \
  :net:testDebugUnitTest :app:testPlayDebugUnitTest :app:lintPlayDebug :core-bindings:lintDebug \
  :data:lintDebug :net:lintDebug assembleDebug assembleRelease :data:assembleDebugAndroidTest
```

Gradle only records the `aapt2` for the machine it runs on. After an Android
Gradle plugin update, add the `linux`, `osx` and `windows` ones by hand.

**On Windows**, the Rust toolchain needs Visual Studio Build Tools with the
C++ workload and a Windows SDK. Run cargo from PowerShell or cmd: Git Bash's
`link` command can shadow the MSVC linker.

**CI** (`.github/workflows/`) runs formatting, clippy, tests and `cargo deny`
for the core, checks the app's list of Rust licences is current, runs the
Android networking tests and builds both debug APKs on every pull request. Once
a week it also looks for newly reported vulnerabilities in the Rust crates and
in the Android libraries (`.github/scripts/check-android-libraries.py`).

## Documents

- [Design overview](docs/design.md)
- [Protocol specification](docs/protocol.md)
- [Post-quantum key exchange](docs/post-quantum.md)

## Licence

[MPL-2.0](LICENSE). Contributions are accepted under the same licence with a
[DCO sign-off](CONTRIBUTING.md). To report a security problem, see
[SECURITY.md](SECURITY.md).
