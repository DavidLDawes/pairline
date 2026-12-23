# Work in progress

Hand-off notes from the 2026-12-20 session. `CLAUDE.md` has the project
status; this file tracks only what is left from that session. Steps are in the
recommended order. PR #5 is merged, and the local build and the app's first run
are checked (results are in `CLAUDE.md`).

## 1. Next: real phones, then the security review

Phase 1's build order is complete up to the external security review
(`docs/design.md`). Most of what is left below needs real phones.

## 2. Smaller follow-ups

- Try the hotspot on real phones: as host and as joiner, with and without
  Wi-Fi, how long joining takes, and whether the host keeps its own Wi-Fi.
  Joining by hand on Android 8 or 9 has only been tried up to the Settings
  step, because that emulator can't see another one's hotspot.
- Test discovery between two real phones, with the higher-ID phone connecting
  first, and on Android 13 or older, which resolves with the old
  `resolveService` API.
- Texts beyond the latest 500 in a chat are stored but not shown; add paging
  if chats get that long.
- Try the chat screens on the real phone: the keyboard, the back gesture,
  TalkBack and a large font size. Send files between the phone and an
  emulator, and time a large one over real Wi-Fi.
- Detect a VPN that captures LAN traffic and tell the user (design,
  "Network quirks").
- Try the foreground service and notifications on the real phone, including
  a long transfer with the screen off and the lock-screen privacy.
- Files: sent files are kept as a second copy until the user deletes them.
  Try Retry, Delete and image previews on a real phone, with camera photos.
- The "Pair a phone" button's label is missing from `uiautomator` dumps on
  Android 8 and 17, so check it with TalkBack.
- Pairing failures are logged now (tag `Pairline`). If a host is ever left
  alone paired again, read the joiner's log for where it stopped. The one
  case still unhandled is a joiner failing after it reads the decision:
  nothing tells the host. Fixing that would need a confirmation message and a
  new pairing prologue.
- The `data` tests need a device, so CI doesn't run them. Consider an emulator
  job.
- Scan a pairing code with a real phone's camera, between two real phones, in
  good and bad light. So far a real phone has only shown a code, to an emulator
  scanning through a PC webcam.
- Check hybrid handshake speed and app size on a real phone.
- A release APK has only run on emulators; try one on a real phone.
- The AboutLibraries plugin resolves the app's classpaths at configuration
  time, which Gradle warns slows builds. Look again when it updates.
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
