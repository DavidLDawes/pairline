# Work in progress

Hand-off notes from the 2026-12-20 session. `CLAUDE.md` has the project
status; this file tracks only what is left from that session. Steps are in the
recommended order. PR #5 is merged, and the local build and the app's first run
are checked (results are in `CLAUDE.md`).

## 1. Next feature: two emulators connected by typed IP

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

## 2. Smaller follow-ups

- Fix the status bar: its icons are white on the app's near-white background,
  so they can barely be seen (first run, API 37.1 emulator).
- Limit the packaged ABIs to the three the core is built for (`abiFilters`).
  JNA's AAR adds `x86`, `armeabi`, `mips` and `mips64`, so the APK claims to
  support 32-bit x86 but has no `libpairline_core.so` for it.
- Add the official Noise test vectors, and an interop test against a second
  Noise implementation (for example Go `flynn/noise`).
- Bump the AndroidX versions in `libs.versions.toml` (`activityCompose`,
  `coreKtx`, `lifecycle`), which were chosen conservatively.
- If the Android CI job fails again resolving the Kotlin Compose plugin (it
  happened once, on 2026-12-20, and a re-run fixed it), add retries for that
  download.
- Add a Gradle licence report for Android dependencies. `CONTRIBUTING.md`
  says it's planned.
- Optional: on the machine used before the hand-off, rustup is installed per user
  but the Windows SDK isn't, so Rust builds there fail to link. Add the SDK
  through the Visual Studio Installer, or uninstall rustup with
  `rustup self uninstall`.

## 3. Open decisions (owner: David)

- Post-quantum (hybrid ML-KEM): decide before beta. Adding it later would
  likely mean everyone pairs again.
- Groups (would point to MLS), and payloads beyond text, files and calls.

## 4. Final step

Once caught up, remove `WIP.md`. Track anything still needed (updates,
details, etc.) in the other existing `.md` files at that point.
