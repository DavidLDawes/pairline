# Work in progress

What is left before phase 1 is finished. `CLAUDE.md` has the project status and
the results so far.

## 1. Next: a second real phone, then the security review

Phase 1's build order is complete up to the external security review
(`docs/design.md`). One phone has been tested; these need two:

- Join a hotspot from a phone, on Android 10+ and by hand on Android 8 or 9:
  how long it takes, and whether the joiner keeps its own Wi-Fi.
- Discovery between two phones, with the higher-ID phone connecting first, and
  on Android 13 or older, which resolves with the old `resolveService` API.
- Discovery over a hotspot. It failed between the moto g and the PC, for
  reasons not yet known; between emulators it worked.
- Scan a code from phone to phone, in good and dim light.

## 2. Smaller follow-ups

- Battery: "Stay connected when locked" cost about 1-2% an hour in a one-hour
  run. An overnight run would give a firmer figure.
- Try Retry and Delete for files on a real phone.
- Try the app with TalkBack by ear. Only the accessibility tree has been
  checked.
- Texts beyond the latest 500 in a chat are stored but not shown; add paging
  if chats get that long.
- Detect a VPN that captures LAN traffic and tell the user (design,
  "Network quirks").
- Files: sent files are kept as a second copy until the user deletes them.
- Pairing failures are logged now (tag `Pairline`). If a host is ever left
  alone paired again, read the joiner's log for where it stopped. The one
  case still unhandled is a joiner failing after it reads the decision:
  nothing tells the host. Fixing that would need a confirmation message and a
  new pairing prologue.
- The `data` tests need a device, so CI doesn't run them. Consider an emulator
  job.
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
