# Work in progress

Hand-off notes from the 2026-12-20 session. `CLAUDE.md` has the project
status; this file tracks only what is left from that session. Steps are in the
recommended order. PR #5 is merged, and the local build and the app's first run
are checked (results are in `CLAUDE.md`).

## 1. Next features

**First, QR pairing.** Show the invite as a QR code, scan it with the camera, and
remove the text invite. An invite sent through another app is the main way its
secret can leak (see `docs/post-quantum.md`).

**Then the SQLCipher database and peer table.**

Two emulators now pair by text invite, connect by typed IP and chat (see
`CLAUDE.md`). Next in the phase 1 build order:

- Move the peer table and messages into Room on SQLCipher, with the passphrase
  wrapped by `KeyWrapper`. This replaces `PeerTable`, and chats, which are
  only in memory now, start surviving a restart.
- Then the outbox: a text sent while disconnected can't be queued yet, and one
  that was never acknowledged isn't resent.

## 2. Smaller follow-ups

- Bind sockets to the Wi-Fi `Network`, as the design asks, so a typed address
  can't be tried over mobile data.
- There is no way to unpair a phone in the app yet.
- `./gradlew lint` fails with `NewApi` errors: the generated bindings call
  `Reference.reachabilityFence` (API 28) and `KeyWrapper` catches
  `StrongBoxUnavailableException` (API 28), but minSdk is 26. Run the app on an
  API 26 emulator to see whether it really breaks there, then fix or baseline
  them and add lint to CI.
- Run the new `session_payloads` fuzz target; it has only been compiled so far.
- Check hybrid handshake speed and app size on a real phone.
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

- Post-quantum protection for calls and mailbox messages. Pairing and sessions
  are done (`docs/post-quantum.md`).
- Groups (would point to MLS), and payloads beyond text, files and calls.

## 4. Final step

Once caught up, remove `WIP.md`. Track anything still needed (updates,
details, etc.) in the other existing `.md` files at that point.
