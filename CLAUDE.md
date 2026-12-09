# Pairline: notes for Claude Code

Pairline is a peer-to-peer, end-to-end encrypted Android messenger. Phones pair
in person with a QR code, then talk directly over the LAN using the Noise
Protocol Framework. Later phases add internet connections, calls and optional
offline delivery. Read `docs/design.md` (full design and decisions) and
`docs/protocol.md` (wire format as built) before changing anything.

## Layout

- `proto/envelope.proto` — wire messages; compiled into Rust by `p2p-core/build.rs` (protox, no `protoc` needed).
- `core/` — Rust workspace (MSRV 1.88, edition 2024).
  - `crates/p2p-core` — sans-IO protocol: `keys`, `framing`, `pairing` (`Noise_XKpsk3` + `PairDecision`), `session` (`Noise_IKpsk2`, auto-rekey). Never opens sockets or touches storage.
  - `crates/p2p-ffi` — UniFFI bindings; library name `pairline_core`, Kotlin package `io.github.davidldawes.pairline.core`; `uniffi-bindgen` binary.
  - `crates/p2p-testkit` — in-memory end-to-end tests over re-chunked framed streams.
  - `fuzz/` — cargo-fuzz targets (nightly, outside the workspace).
  - `deny.toml` — licence/advisory policy (MPL-2.0-compatible licences only; no AGPL/GPL).
- `android/` — Gradle project (AGP 9.1.1 with built-in Kotlin, so no `kotlin-android` plugin; Kotlin 2.3.20; Compose BOM 2026.09.00; minSdk 26, targetSdk/compileSdk 37).
  - `app` — Compose UI; flavours `play` and `foss`.
  - `core-bindings` — Exec tasks run `cargo ndk` (→ `src/main/jniLibs`) and `uniffi-bindgen` (→ `src/main/kotlin/generated`) before `preBuild`; both outputs are git-ignored. Uses JNA (`@aar`).
  - `data` — `KeyWrapper` (Keystore AES-256-GCM, StrongBox if present), `IdentityStore`.
  - `net` — `FramedConnection` (TCP + core framing).
- `ci/github-workflows/` — GitHub Actions workflows, **not yet active** (see below).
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
./gradlew -PrustRelease=true assemblePlayRelease
```

## Conventions

- Every source file starts with `// SPDX-License-Identifier: MPL-2.0` (or the comment syntax of its language).
- Commits carry a DCO sign-off (`git commit -s`). The initial scaffold commit does not.
- Any change to bytes on the wire (`proto/`, handshake patterns, prologues, framing) updates `docs/protocol.md` in the same commit. Breaking changes bump the prologue (`pairline-pair-v1`, `pairline-session-v1` → `-v2`).
- Keep `p2p-core` sans-IO and free of platform code. Key material in `zeroize` types; Kotlin clears `ByteArray` keys after use and never puts keys in `String`s.
- New Rust dependencies must pass `cargo deny check`.

## Status (as of 2026-12-08)

Done:
- Rust core: keys, framing, QR pairing with host accept/decline, sessions with rekeying; 18 tests, clippy clean, cargo-deny clean.
- UniFFI bindings generate cleanly for Kotlin.
- Android skeleton: module layout, flavours, manifest permissions, backup exclusions, Keystore-wrapped identity, a screen showing the device ID.

Not yet verified:
- **The Android build has never run** (the authoring environment could not reach Google's Maven). Expect to fix plugin or library versions in `android/gradle/libs.versions.toml` on the first build. AndroidX versions there (`activityCompose`, `coreKtx`, `lifecycle`) were chosen conservatively; bump to current.
- `cargo ndk --platform 26` flag syntax depends on the installed cargo-ndk version.

## Next steps

1. Enable CI: `git mv ci/github-workflows .github/workflows`, commit, push (the authoring tool lacked permission to write workflow files).
2. Get `./gradlew assemblePlayDebug assembleFossDebug` green locally and in CI.
3. Phase 1 build order (see `docs/design.md`, "Risks, open questions and build order"):
   - bare app connecting two emulators by typed IP using `FramedConnection` + `SessionInitiator`/`accept_session`;
   - SQLCipher database + peer table (Room + `net.zetetic:sqlcipher-android`), passphrase wrapped by `KeyWrapper`;
   - QR pairing screens end to end (host: ServerSocket + `PairingHost`, ZXing QR; joiner: CameraX scanner + `PairingJoiner`), Accept prompt with check code, `ACCESS_LOCAL_NETWORK` request on API 37+;
   - NSD discovery with rotating TXT tags (`_pairline._tcp`), reconnects;
   - messaging UI, outbox and acks; file transfer with resume; SPAKE2 code fallback; hotspot fallback; foreground service.
4. Add official Noise test vectors and an interop test against a second Noise implementation.

## Open questions (owner: David)

- Payloads beyond text, files and calls?
- Post-quantum (hybrid ML-KEM) — needed now or later? Would have to cover pairing, sessions and the phase 4 ratchet together.
- Group conversations (would point to MLS)?
