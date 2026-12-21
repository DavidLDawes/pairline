# Pairline: notes for Claude Code

Pairline is a peer-to-peer, end-to-end encrypted Android messenger. Phones pair
in person with a QR code, then talk directly over the LAN using the Noise
Protocol Framework. Later phases add internet connections, calls and optional
offline delivery. Read `docs/design.md` (full design and decisions) and
`docs/protocol.md` (wire format as built) before changing anything.

## Layout

- `proto/envelope.proto` — wire messages; compiled into Rust by `p2p-core/build.rs` (protox, no `protoc` needed).
- `core/` — Rust workspace (MSRV 1.89, edition 2024).
  - `crates/p2p-core` — sans-IO protocol: `keys`, `framing`, `pairing` (`Noise_XKpsk3`; the host's `PairDecision` carries the random `pair_secret`), `session` (`Noise_IKpsk2`, auto-rekey), `hybrid` (ML-KEM-1024 secret mixed into both PSKs). Never opens sockets or touches storage.
  - `crates/p2p-ffi` — UniFFI bindings; library name `pairline_core`, Kotlin package `io.github.davidldawes.pairline.core`; `uniffi-bindgen` binary.
  - `crates/p2p-testkit` — in-memory end-to-end tests over re-chunked framed streams.
  - `fuzz/` — cargo-fuzz targets (nightly, outside the workspace).
  - `deny.toml` — licence/advisory policy (MPL-2.0-compatible licences only; no AGPL/GPL).
- `android/` — Gradle project (AGP 9.1.1 with built-in Kotlin, so no `kotlin-android` plugin; Kotlin 2.3.20; Compose BOM 2026.09.00; minSdk 26, targetSdk/compileSdk 37).
  - `app` — Compose UI; flavours `play` and `foss`.
  - `core-bindings` — Exec tasks run `cargo ndk` (→ `src/main/jniLibs`) and `uniffi-bindgen` (→ `src/main/kotlin/generated`) before `preBuild`; both outputs are git-ignored. Uses JNA (`@aar`).
  - `data` — `KeyWrapper` (Keystore AES-256-GCM, StrongBox if present), `IdentityStore`, `PairlineStore` (Room 3 on SQLCipher: peers, pair secrets, texts, outbox; use `PairlineStore.get`). Schemas are checked in under `data/schemas`; a schema change needs a version bump and a migration.
  - `net` — `FramedConnection` (TCP + core framing; cancelling closes the socket), `Pairing` (`hostPairing`/`joinPairing`), `PeerConnection` (sessions, acks, keep-alive, rekey), `SessionListener`, `lanAddresses`.
- `.github/workflows/` — GitHub Actions: `rust.yml` (fmt, clippy, tests, cargo-deny) and `android.yml` (`net` tests and both debug flavours).
- `server/` — empty until phase 2.

## Commands

```sh
cd core
cargo fmt --all
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace
cargo deny check                       # cargo install cargo-deny
cargo run -p p2p-ffi --bin uniffi-bindgen -- generate --library target/debug/libpairline_core.so --language kotlin --out-dir /tmp/kt

cd android                             # needs Android SDK + NDK, cargo-ndk, Rust Android targets
./gradlew assemblePlayDebug assembleFossDebug
./gradlew :net:testDebugUnitTest       # sockets + real Rust core, on the host JVM
./gradlew :app:testPlayDebugUnitTest   # QR encoding and reading
./gradlew :data:connectedDebugAndroidTest  # database and Keystore; needs an emulator or phone, not in CI
./gradlew -PrustRelease=true assemblePlayRelease
```

## Conventions

- Every source file starts with `// SPDX-License-Identifier: MPL-2.0` (or the comment syntax of its language).
- Commits carry a DCO sign-off (`git commit -s`). The initial scaffold commit does not.
- Any change to bytes on the wire (`proto/`, handshake patterns, prologues, framing) updates `docs/protocol.md` in the same commit. Breaking changes bump the affected prologue (now `pairline-pair-v3`, `pairline-session-v2`).
- Keep `p2p-core` sans-IO and free of platform code. Key material in `zeroize` types; Kotlin clears `ByteArray` keys after use and never puts keys in `String`s.
- New Rust dependencies must pass `cargo deny check`.

## Status (as of 2026-12-20)

**Hand-off in progress:** read `WIP.md` first. It lists what's left from the 2026-12-20 session, in order. Delete it once caught up.

Done:
- Rust core: keys, framing, QR pairing (v2: the host's `PairDecision` carries a random `pair_secret`), sessions with rekeying; 36 tests, clippy clean, cargo-deny clean.
- Hybrid post-quantum key exchange (pairing v3, session v2): decided and built in the core; `docs/post-quantum.md` has the reasons. There is no fallback to the old handshakes, so both phones need the same version. Pairings made before it keep working (checked between two emulators by updating the app over a v2 pairing; an old and a new build refuse each other cleanly).
- Pairing hardening: the 120 s invite deadline applies to message 3 too; the bindings wipe key buffers passed in from Kotlin.
- UniFFI bindings generate cleanly for Kotlin.
- Android skeleton: module layout, flavours, manifest permissions, backup exclusions, Keystore-wrapped identity, a screen showing the device ID.
- CI is active: both workflows pass, and `assemblePlayDebug assembleFossDebug` builds in CI (cargo-ndk 4.1, NDK pinned as `ndk` in `libs.versions.toml`). A one-off failure resolving the Kotlin Compose plugin was fixed by re-running the job.
- Design review applied to `docs/design.md`: per-direction discovery tags (include the sender's device ID), adjacent-window acceptance, instance-name rotation, one-way-discovery fallback, and replay handling for session message 1 (also in `docs/protocol.md`).
- Local Windows build: all core checks pass and both debug APKs build (Rust 1.100.1, cargo-ndk 4.1.2, JDK 25).
- QR pairing: the app shows the invite as a QR code and scans it with CameraX + ZXing (both flavours), camera prompt included. Checked end to end with an emulator's virtual-scene camera. The text invite is gone.
- Typed-IP connection: sessions, texts with acks, keep-alive, reconnects and the `ACCESS_LOCAL_NETWORK` prompt, checked between two API 37.1 emulators (play on one, foss on the other). `app` holds one bare screen (`HomeScreen`) and `PairlineViewModel`.
- Encrypted database and outbox: texts survive restarts, and ones written while disconnected go out on the next connection. A text is acknowledged only after it is stored, resent with the same ID until acknowledged, and stored once. A lost or wrong key is an error and never deletes the database (SQLCipher's default handler would).
- First run: the play debug APK starts on an API 37.1 x86_64 emulator with 16 KB pages, shows a device ID, and shows the same ID after a restart (so the Rust core loads through JNA and Keystore wrap/unwrap works). The 64-bit native libraries are stripped and 16 KB aligned.

Not yet verified:
- The app has not run on a physical phone, or between two phones on real Wi-Fi.
- AndroidX versions (`activityCompose`, `coreKtx`, `lifecycle`) were chosen conservatively; bump to current.

Local setup notes (Windows):
- The MSVC Rust toolchain needs Visual Studio Build Tools with the C++ workload **and a Windows SDK**. Without the SDK, rustc can't locate MSVC's `link.exe` and falls back to Git's `/usr/bin/link`, failing with `link: extra operand`.
- Install the pinned NDK before the first Android build: `sdkmanager --install "ndk;30.0.16248370"` (the `ndk` version in `libs.versions.toml`). Without it, `:core-bindings:cargoNdkBuild` failed with `NDK is not installed`; Gradle did not download it.
- When a script captures `gradlew` output, send it to a file. The Gradle daemon can hold a pipe open, so the caller hangs after the build ends.
- Two emulators: run `adb -s <host> forward tcp:<port> tcp:<port>` for the listener's port (sessions prefer 47470) and enter `10.0.2.2:<port>` on the other one. When two run at once, one may fail to join the simulated Wi-Fi; host on the one that did. Right after the listening app starts, the first connection through the forward often times out at the TCP level. It is the emulators, not the app: `nc` from the adb shell fails in the same stretches. Try again.
- Scanning between emulators: use an AVD whose back camera is `virtualscene`. Screenshot the host's code, decode it, change the invite's `a=` to `10.0.2.2`, forward its `p=` port to the host, and draw it as a new QR image (code in the top three quarters, clear of the table). Then `adb emu virtualscene-image wall <full path>` (a new file name each time; the emulator caches by name) and `adb emu automation play <sdk>/emulator/resources/macros/Walk_to_image_room` to aim the camera.

## Next steps

1. Phase 1 build order (see `docs/design.md`, "Risks, open questions and build order"):
   - NSD discovery with rotating per-direction TXT tags (`_pairline._tcp`), reconnects; count a peer as connected only after its first valid transport message (replay rule);
   - messaging UI; file transfer with resume; hotspot fallback; foreground service.
2. Add official Noise test vectors and an interop test against a second Noise implementation.

## Open questions (owner: David)

- Payloads beyond text, files and calls?
- Post-quantum protection for calls (phase 3) and mailbox messages (phase 4); pairing and sessions are done.
- Group conversations (would point to MLS)?
