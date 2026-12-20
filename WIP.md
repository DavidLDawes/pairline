# Work in progress

Hand-off notes from the 2026-12-20 session, which ended on a machine without
a working toolchain. Work continues on the machine with the full tooling.
`CLAUDE.md` has the project status; this file tracks only what is left from
that session. Steps are in the recommended order.

## 1. Merge the open pull request

- **PR #5** (`pair-v2`): pairing v2 (the host sends a random `pair_secret` in
  its `PairDecision`; prologue `pairline-pair-v2`), updated status and setup
  docs, and this file. CI was green on the code and docs commits.
- Review before merging. It changes bytes on the wire and the Kotlin-facing
  pairing API: `PairedPeer` became `PairingCandidate`, `PairingHost.decide`
  returns `HostDecision { message, pairSecret? }`, and
  `PairingJoiner.readDecision` returns the secret or null. No Kotlin code
  calls these yet.

## 2. Check the local build on the tooled machine

```sh
git pull
cd core
cargo fmt --all --check
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace          # expect 22 tests
cargo deny check
cd ../android
./gradlew assemblePlayDebug assembleFossDebug
```

- Needs the Rust Android targets, `cargo-ndk` (CI uses 4.1), and an Android
  SDK with `platforms;android-37`. Gradle installs the NDK pinned as `ndk` in
  `android/gradle/libs.versions.toml` (30.0.16248370) if it's missing.
- On Windows: Visual Studio Build Tools needs the C++ workload **and a
  Windows SDK**. Run cargo from PowerShell or cmd, not Git Bash, whose `link`
  can shadow the MSVC linker.

## 3. Run the app for the first time

- It has never been installed on a device or emulator. Install the debug APK
  on an API 37 emulator (`system-images;android-37;google_apis;x86_64`) and
  check that it starts and shows a device ID. That proves the Rust library
  loads through JNA and the Keystore wrapping works.
- Check that the native libraries are stripped and 16 KB aligned. The CI APK
  artifact shrank from 138 MB to 29 MB once the NDK was pinned, probably from
  stripping, but that wasn't confirmed.

## 4. Next feature: two emulators connected by typed IP

The first item of the phase 1 build order in `CLAUDE.md`:

- One side listens (`ServerSocket`) and calls `accept_session`; the other
  connects with `FramedConnection` and `SessionInitiator`. For a first test,
  hard-code a pairing, or do a QR-less pairing by passing the invite URI as
  text.
- Targeting API 37 means requesting `ACCESS_LOCAL_NETWORK` at runtime before
  any LAN traffic. The design doc lists that under QR pairing, but this step
  already needs it.
- Emulators are each behind their own NAT. Use `adb forward` on the
  listener's emulator, and have the other connect to `10.0.2.2:<port>`.
- Apply the replay rule from `docs/protocol.md`: a peer counts as connected
  only after its first valid transport message.

## 5. Smaller follow-ups

- Add the official Noise test vectors, and an interop test against a second
  Noise implementation (for example Go `flynn/noise`).
- Bump the AndroidX versions in `libs.versions.toml` (`activityCompose`,
  `coreKtx`, `lifecycle`), which were chosen conservatively.
- If the Android CI job fails again resolving the Kotlin Compose plugin (it
  happened once, on 2026-12-20, and a re-run fixed it), add retries for that
  download.
- Add a Gradle licence report for Android dependencies. `CONTRIBUTING.md`
  says it's planned.
- Optional: on the machine this session ran on, rustup is installed per user
  but the Windows SDK isn't, so Rust builds there fail to link. Add the SDK
  through the Visual Studio Installer, or uninstall rustup with
  `rustup self uninstall`.

## 6. Open decisions (owner: David)

- Post-quantum (hybrid ML-KEM): decide before beta. Adding it later would
  likely mean everyone pairs again.
- Groups (would point to MLS), and payloads beyond text, files and calls.

## 7. Final step

Once caught up, remove `WIP.md`. Track anything still needed (updates,
details, etc.) in the other existing `.md` files at that point.
