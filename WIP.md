# Work in progress

Hand-off notes from the 2026-12-20 session. `CLAUDE.md` has the project
status; this file tracks only what is left from that session. Steps are in the
recommended order. PR #5 is merged, and the local build and the app's first run
are checked (results are in `CLAUDE.md`).

## 1. Next feature: the hotspot fallback

Chats, files, the foreground service and notifications work (see `CLAUDE.md`).
Last in the phase 1 build order is the hotspot fallback for networks that
block phone-to-phone traffic (`docs/design.md`, "Network quirks").

## 2. Smaller follow-ups

- Bind sockets to the Wi-Fi `Network`, as the design asks, so a typed address
  can't be tried over mobile data.
- Test discovery between two real phones, with the higher-ID phone connecting
  first, and on Android 13 or older, which resolves with the old
  `resolveService` API.
- There is no way to unpair or rename a phone in the app yet; the chat's
  overflow menu is the natural place.
- Texts beyond the latest 500 in a chat are stored but not shown; add paging
  if chats get that long.
- Try the chat screens on the real phone: the keyboard, the back gesture,
  TalkBack and a large font size. Send files between the phone and an
  emulator, and time a large one over real Wi-Fi.
- A phone whose user tapped Disconnect refuses the other phone's connections
  until it sees it on the network again or its user connects. The other
  phone's user gets no message: the connection just closes. Say why.
- The app has no launcher icon, so notifications show the default robot.
- Try the foreground service and notifications on the real phone, including
  a long transfer with the screen off and the lock-screen privacy.
- Files: a failed send has no Retry yet; files can't be deleted; sent files
  are kept as a second copy; images show no preview.
- Once, between emulators, the host stored a new pairing but the joiner did
  not, and the joiner's error had gone before it was read. Pairing again
  worked. Find out what the joiner saw (perhaps log pairing failures without
  secrets), and consider how a host learns the joiner gave up.
- `./gradlew lint` fails with `NewApi` errors in `core-bindings`: the generated
  bindings call `Reference.reachabilityFence` (API 28) and `Cleaner` (API 33),
  but minSdk is 26. Run the app on an API 26 emulator to see whether it really
  breaks there, then fix or baseline them and add that module's lint to CI. CI
  already lints `app`, `data` and `net`.
- The `data` tests need a device, so CI doesn't run them. Consider an emulator
  job.
- Run the new `session_payloads` fuzz target; it has only been compiled so far.
- Scan a pairing code with a real phone's camera, between two real phones, in
  good and bad light. So far a real phone has only shown a code, to an emulator
  scanning through a PC webcam.
- Check hybrid handshake speed and app size on a real phone.
- Add the official Noise test vectors, and an interop test against a second
  Noise implementation (for example Go `flynn/noise`).
- Show third-party licences in the app before any release, on the About
  page, which names the main libraries but says the notices are still to
  come. SQLCipher's BSD licence requires its notice.
- Build and try a release (minified) APK. Only debug builds have been run.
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
