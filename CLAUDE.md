# Pairline: notes for Claude Code

Pairline is a peer-to-peer, end-to-end encrypted Android messenger. Phones pair
in person with a QR code, then talk directly over the LAN using the Noise
Protocol Framework. Later phases add internet connections, calls and optional
offline delivery. Read `docs/design.md` (full design and decisions) and
`docs/protocol.md` (wire format as built) before changing anything.

## Layout

- `proto/envelope.proto` — wire messages; compiled into Rust by `p2p-core/build.rs` (protox, no `protoc` needed).
- `core/` — Rust workspace (MSRV 1.89, edition 2024).
  - `crates/p2p-core` — sans-IO protocol: `keys`, `framing`, `pairing` (`Noise_XKpsk3`; the host's `PairDecision` carries the random `pair_secret`), `session` (`Noise_IKpsk2`, auto-rekey), `files` (file-message limits, BLAKE3 hasher), `hybrid` (ML-KEM-1024 secret mixed into both PSKs). Never opens sockets or touches storage.
  - `crates/p2p-ffi` — UniFFI bindings; library name `pairline_core`, Kotlin package `io.github.davidldawes.pairline.core`; `uniffi-bindgen` binary.
  - `crates/p2p-testkit` — in-memory end-to-end tests over re-chunked framed streams.
  - `fuzz/` — cargo-fuzz targets (nightly, outside the workspace).
  - `deny.toml` — licence/advisory policy (MPL-2.0-compatible licences only; no AGPL/GPL).
  - `about.toml`, `about.hbs` — cargo-about config and template for the app's Rust licence list (`android/app/src/main/assets/rust-licenses.json`, checked in; CI checks it is current).
- `android/` — Gradle project (AGP 9.1.1 with built-in Kotlin, so no `kotlin-android` plugin; Kotlin 2.3.20; Compose BOM 2026.09.00; minSdk 26, targetSdk/compileSdk 37).
  - `app` — Compose UI (Navigation 3: `PairlineApp` hosts `ChatsScreen`, `ChatScreen`, `PairScreen`, `ThisPhoneScreen`, `AboutScreen`) over `Messenger`, the app-wide state and connections (one per process, `Messenger.get`); `MessagingService` (foreground service while connected) and `Notifications`; flavours `play` and `foss`.
  - `core-bindings` — Exec tasks run `cargo ndk` (→ `src/main/jniLibs`) and `uniffi-bindgen` (→ `src/main/kotlin/generated`) before `preBuild`; both outputs are git-ignored. Uses JNA (`@aar`).
  - `data` — `KeyWrapper` (Keystore AES-256-GCM, StrongBox if present), `IdentityStore`, `PairlineStore` (Room 3 on SQLCipher: peers, pair secrets, texts, files, outbox; use `PairlineStore.get`). Schemas are checked in under `data/schemas`; a schema change needs a version bump and a migration.
  - `net` — `FramedConnection` (TCP + core framing; cancelling closes the socket), `Pairing` (`hostPairing`/`joinPairing`), `PeerConnection` (sessions, acks, keep-alive, rekey), `FileExchange` (offers, chunks, resume; bytes in a `FileSpool` under `filesDir/files`), `HostedHotspot`/`JoinedHotspot`, `SessionListener`, `lanAddresses`, `DiscoveryTags` and `LanDiscovery` (DNS-SD adverts with rotating tags). `HostPeer` (a test) stands in for a second phone; see "Real phone" below.
- `.github/workflows/` — GitHub Actions: `rust.yml` (fmt, clippy, tests, cargo-deny, the Rust licence list) and `android.yml` (`net` and app tests, lint, both debug flavours).
- `server/` — empty until phase 2.

## Commands

```sh
cd core
cargo fmt --all
cargo clippy --workspace --all-targets --all-features -- -D warnings
cargo test --workspace --all-features
cargo deny check                       # cargo install cargo-deny
cargo about generate --frozen -m crates/p2p-ffi/Cargo.toml -o ../android/app/src/main/assets/rust-licenses.json about.hbs  # after Rust dependency changes; cargo install cargo-about --features cli
cargo run -p p2p-ffi --features bindgen --bin uniffi-bindgen -- generate --library target/debug/libpairline_core.so --language kotlin --out-dir /tmp/kt

cd android                             # needs Android SDK + NDK, cargo-ndk, Rust Android targets
./gradlew assemblePlayDebug assembleFossDebug
./gradlew :net:testDebugUnitTest       # sockets + real Rust core, on the host JVM
./gradlew :app:testPlayDebugUnitTest   # QR encoding and reading
./gradlew :data:connectedDebugAndroidTest  # database and Keystore; needs an emulator or phone, not in CI
./gradlew assemblePlayRelease assembleFossRelease  # release Rust core; signed only if pairline.keystore etc. are set (README)
```

## Conventions

- Every source file starts with `// SPDX-License-Identifier: MPL-2.0` (or the comment syntax of its language).
- Commits carry a DCO sign-off (`git commit -s`). The initial scaffold commit does not.
- Any change to bytes on the wire (`proto/`, handshake patterns, prologues, framing) updates `docs/protocol.md` in the same commit. Breaking changes bump the affected prologue (now `pairline-pair-v3`, `pairline-session-v2`).
- Keep `p2p-core` sans-IO and free of platform code. Key material in `zeroize` types; Kotlin clears `ByteArray` keys after use and never puts keys in `String`s.
- New Rust dependencies must pass `cargo deny check`.

## Status (as of 2026-12-23)

`WIP.md` lists what's left, in order. Delete it once caught up.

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
- Typed-IP connection: sessions, texts with acks, keep-alive, reconnects and the `ACCESS_LOCAL_NETWORK` prompt, checked between two API 37.1 emulators (play on one, foss on the other). `app` now has proper screens: see "Messaging screens".
- Encrypted database and outbox: texts survive restarts, and ones written while disconnected go out on the next connection. A text is acknowledged only after it is stored, resent with the same ID until acknowledged, and stored once. A lost or wrong key is an error and never deletes the database (SQLCipher's default handler would).
- First run: the play debug APK starts on an API 37.1 x86_64 emulator with 16 KB pages, shows a device ID, and shows the same ID after a restart (so the Rust core loads through JNA and Keystore wrap/unwrap works). The 64-bit native libraries are stripped and 16 KB aligned.

- Real phone (2026-12-21): the play debug APK on a moto g (2026), Android 16 (API 36, arm64, 4 KB pages), on home Wi-Fi, against an emulator using the PC webcam. The emulator scanned the phone's code through the webcam and paired. A text queued on the emulator went out on connect, a reply came back, and both apps restarted with their chats kept, no repeats, and the phone's queued text delivered on reconnect. No crashes, no message text in logcat. Not tried: the phone scanning, Android 17's local-network prompt, handshake timing.
- Discovery (2026-12-21): DNS-SD adverts with rotating per-direction tags, connecting without an address (lower device ID first; the other after 5 s), reconnecting, and a tie-break when both connect at once. Checked between the moto g and `HostPeer` on the PC over Wi-Fi: each found the other within seconds, the phone connected by itself, a text queued while the PC was away went out on reconnect, and at a window boundary the phone re-advertised under a new name and tags without dropping the session. Not tried: two phones, the higher-ID side going first, Android 13 and older (which resolve with the old API).

- Messaging screens (2026-12-21): Navigation 3 screens in `app`: the chat list (`ChatsScreen`: newest first, last text, time, unread badge, connection status), a chat (`ChatScreen`: bubbles with time and Waiting/Delivered, a message box, an overflow menu with Connect, Disconnect and Connect by address), `PairScreen` (opens the new chat once paired) and `ThisPhoneScreen` (device ID, addresses). Notices are snackbars. Two peers with the same name show their device IDs. The database is at version 2 (`peers.last_read_id`, an auto-migration that counts older texts as read). Checked between two API 37.1 emulators: an in-place upgrade from the version 1 build kept peers and texts, pairing opened the new chat, the emulators found each other over the virtual Wi-Fi's IPv6 and connected by themselves, texts went both ways, the badge counted and cleared on opening, Disconnect and Connect worked, and the open chat survived rotation. No crashes, no message text in logcat.

- Files (2026-12-21): send any file from the system picker; it is copied into the app, offered, sent in 60 KiB chunks and checked against its BLAKE3 hash, and resumes on the next connection after a cut. Received files can be opened in another app (`FileProvider`, whole files only) or saved through the Storage Access Framework. Database version 3 adds the file columns. Loopback tests cover a whole file, resuming, a damaged copy, a repeated offer, an empty file and unsafe names. Checked between two API 37.1 emulators: an upgrade from version 2 kept everything; a 94 kB PNG and a 40 MiB file arrived with matching SHA-256; a 40 MiB transfer cut at 18.7 MB by Disconnect resumed on Connect and finished intact; Open showed the photo in Google Photos and Save wrote an identical copy to Downloads. A 40 MiB file took about 12 s between the emulators (3.3 MiB/s; the same code does 34 MiB/s over localhost, so the emulators' network is the likely limit). No crashes. Not tried: real phones or real Wi-Fi.
- Auto-accept and About (2026-12-21): each peer has an "Auto-accept files" setting in the chat's menu, off by default; otherwise an offer shows Accept and Decline, and the answer is kept if the peers disconnect before it. Declining sends `FileReject("declined")`. Database version 4 (`peers.auto_accept_files`, file states AWAITING and DECLINED). An About page (chat list menu) covers how it works, what is encrypted where (files rely on Android's encryption) and licences.
- Foreground service and notifications (2026-12-21): `MessagingService` (type `remoteMessaging`) runs while any peer is connected and stops itself after; its notification has Disconnect. Texts and files arriving while their chat isn't on screen post a per-peer notification (private on the lock screen); tapping it opens the chat. Notification permission is asked once, after the first pairing. Checked between two API 37.1 emulators: an upgrade from version 3 kept the chats; with auto-accept off a file waited, Decline showed "Not sent: declined" on the sender, Accept delivered it (SHA-256 matched), and an Accept given while disconnected took effect on reconnect; with it on, a file arrived unasked; with the app in the background for 45 s the session stayed up, and a text and a file offer raised notifications that opened the chat; Disconnect in the notification closed the session and both services stopped. No crashes, no message text in logcat.
- Small fixes (2026-12-22):
  - Disconnect sends `Close("disconnected")`; the other phone shows "Disconnected by the other phone", stops trying, and tells its user if they tap Connect.
  - Rename (a nickname, only on this phone) and Unpair in the chat's menu. Unpair deletes the pairing, texts and files here and sends `Unpair` if connected; the other phone keeps its chat read-only ("Unpaired", with Delete chat) until the phones pair again. Database version 5 (`peers.nickname`, `peers.unpaired`).
  - Outgoing connections are bound to Wi-Fi or Ethernet (`LocalNetworks`); a phone without either says "this phone isn't on Wi-Fi".
  - A launcher icon (adaptive, with a monochrome layer).
  - Checked between two API 37.1 emulators: upgrades from version 4 kept the chats; without Wi-Fi, connecting was refused; the refusal message; rename and clearing it; unpair (the other phone kept its chat, files deleted here), pairing again restored that chat, Delete chat removed it and its files; unpairing the last chat returned to the empty list. No crashes, nothing sensitive in logcat.
- Release readiness (2026-12-22):
  - Release builds: R8 and resource shrinking, LTO for the Rust core (a release core whenever a Gradle release task runs), signing from `pairline.keystore` properties outside the repo (unsigned without them, as F-Droid builds), and no Google-encrypted dependency blob in APKs. 10.7 MB each. Checked on two API 37.1 emulators, signed with a throwaway key: pairing by QR, texts both ways, a 3 MB file (SHA-256 matched after Save), background notifications and the foreground service, Disconnect's explanation, the licence screen. No crashes, no message text in logcat.
  - Licences: About → Open-source licences lists the Rust crates (from cargo-about, checked in) and the Android libraries (AboutLibraries plugin at build time, offline, with texts in `android/app/aboutlibraries/licenses`). Its strict mode fails the build on any licence not allowed for that library.
  - UniFFI's CLI is behind the `p2p-ffi` feature `bindgen`, so clap and the generator stay out of the Android library.
  - Noise test vectors: cacophony's (an independent Haskell implementation) for `Noise_XKpsk3` and `Noise_IKpsk2` with our suite, run through the same `NoiseParams` as the app (`p2p-core/src/noise_vectors.rs`). They match.
  - Closing with a reason (`Close`, `Unpair`) no longer races: sending and closing at once could reset the connection and lose the message when the other side's data was unread (reproduced about 1 in 10 over loopback). The sender now shuts down its output and waits up to 1 s for the other side, which closes as soon as it reads the message.
- Android 8 (2026-12-22): the generated bindings called `Reference.reachabilityFence` (API 28), so on API 26–27 the app crashed with `NoSuchMethodError` at the first call on a Rust object (showing a pairing code). UniFFI's `java_8_compatible` (`p2p-ffi/uniffi.toml`) replaces it with a volatile write and uses JNA's cleaner on every API level; `core-bindings` lint is clean and now runs in CI. Checked on an API 26 emulator (`Api26_Phone`, Google APIs x86_64) against an API 37.1 one: pairing (Android 8 hosting), texts both ways, a 2 MiB file from Android 8 (SHA-256 matched), a background notification and the foreground service; the signed release build starts and shows a pairing code. No crashes. Not tried there: discovery (Android 8 resolves with the old API).
- File actions (2026-12-22): a failed send has Retry (not when the other user declined or deleted it); every file has Delete, which removes its bytes and keeps the line as "Deleted", so a repeated offer is refused. Deleting a file that is still moving stops it between chunks and tells the other phone with `FileReject`, which now goes both ways (`docs/protocol.md`, "Withdrawing"); a sender that isn't connected tells it on the next connection. Whole image files show a preview (downsampled, EXIF orientation applied, none above 50 MB or 100 megapixels; `Thumbnails.kt`, `androidx.exifinterface`). No schema change: `FileState.DELETED` is a new value. Loopback tests cover deleting on either side mid-transfer and a waiting file; device tests cover the queries (both pass on API 26 and 37.1). Checked between an API 26 and an API 37.1 emulator: previews on both (a JPEG tagged to rotate shown upright), deleting a 300 MB transfer mid-way on either side, deleting while disconnected on either side, and Retry after a failure; the session stayed up each time. No crashes.
- Pairing failures (2026-12-22): the host reads the connection while its user decides, so a joiner that cancels, times out, quits or loses the network ends the host's question at once ("the other phone stopped pairing"), and nothing is stored. A pairing the host has stored but couldn't send is undone: a new chat is deleted, and an existing one is marked unpaired. Both sides log how each pairing ended and the step it reached (`PairingStep`), with exception types and messages only. The chat opens after the pairing finishes, not when it is stored. Loopback tests cover the joiner hanging up during the question and during the save. Checked between an API 26 host and an API 37.1 joiner: Cancel and a force-stop on the joiner each ended the host's question within about a second; pairing again then worked and carried a text. The log also showed what an earlier failed scan had hit: the emulator's port forward closed the connection before the host got anything.
- Hotspot fallback (2026-12-22): "Use my hotspot" on the pairing screen starts a `LocalOnlyHotspot` (`net/Hotspot.kt`) and shows a code that also carries its name, password and the session port (invite fields `w`, `wk`, `ws`, `sp`; old builds ignore them, so no prologue bump). Android 10+ joins from the app with `WifiNetworkSpecifier`; Android 8 and 9 show the name and password to join in Settings. It stays on, with a Stop or Leave row on the chat list, and ending it tells phones connected over it first. Paired phones reconnect the same way. Hosting needs `NEARBY_WIFI_DEVICES`, or location permission and Location on before Android 13. Checked between two API 37.1 emulators with linked Wi-Fi: pairing, texts both ways, pairing again, refusing Android's prompt, Cancel, Leave and Stop, each side told within seconds and the host back on its Wi-Fi. On API 26: hosting up to showing the code, the Location message, and joining by hand with the connection routed through the PC. No crashes. Not tried: real phones, a joiner on API 26 really on the hotspot, API 29–36.
- Single-phone tests (2026-12-22/23): the release build on the moto g (2026), Android 16, large text, against `HostPeer` on the PC and an emulator. No crashes.
  - Worked: pairing over Wi-Fi (handshake about 0.2 s), scanning a code on the PC's screen in normal light, a 300 MB file and a camera photo (preview upright), notifications, the keyboard and Back, upgrading in place.
  - Hosting a hotspot, the PC joining: a code in 5–7 s, pairing and a waiting text, a 300 MB file at 3.3–4.1 MiB/s, 8 minutes connected, Stop told the PC at once.
  - Fixed: Motorola froze the app about 25 s after the screen went off and the connection dropped. `MessagingService` now holds a partial wake lock ("Stay connected when locked", per peer, on by default; always while a file moves; `docs/design.md`, "Lifecycle"). Database version 6 (`peers.stay_connected`). Unplugged and locked, the connection held for over an hour; with the setting off the app was frozen after 24 s.
  - Fixed: transfers crossed the main thread and redrew the chat for every chunk (300 MB went from 4.7 to 8.4 MiB/s; 6.0 with the screen off). Reading a chat re-advertised the phone. The chat didn't follow texts that came while it was away.
  - Fixed: "Pair a phone" had no label for screen readers, nor did the menu's checkboxes say whether they were checked. Checked in the accessibility tree on an emulator, not by ear.
  - Release builds keep exception class names, so logs name them.
- Connection hardening (2026-12-23): the keep-alive notices a silent peer even while a send is blocked, and one that talks but never reads; incoming connections are closed unread unless they arrive on Wi-Fi, Ethernet, a hotspot or loopback (`SocketFilter`, `LocalNetworks`); a bad answer at one address no longer stops the next being tried; message IDs must be 16 bytes, at most 64 per `Ack`. Checked between two API 37.1 emulators: mobile data (`eth0` there) refused, Wi-Fi and loopback answered, pairing and texts both ways over a hotspot at its real addresses.
- Storage limits and file setting (2026-12-23):
  - "Allow file transfers in" per peer, on by default. Off refuses every file, stops those under way and deletes their partial bytes; the other phone learns it from `Preferences` (no prologue bump) and greys out "Send a file". `FileState.REFUSED` is an incoming file that was awaiting an answer then, and asks again when files are back on. Database version 7 (`peers.allow_files_in`, `peers.refuses_files`).
  - Space for files on their way is set aside (`FileSpool.reserve`), and texts aren't stored or acknowledged below 32 MiB free; `Allowance` slows a flooding peer.
  - `KeyWrapper` turns the Keystore's `ProviderException` into `GeneralSecurityException`, and an unexpected exception no longer ends the listener or the app. `IdentityStore` keeps only the private key, written atomically, and won't replace a lost identity while phones are paired.
  - Checked between two API 37.1 emulators: an upgrade from version 6; turning files off with one waiting, with 315 MB moving, and while disconnected; Retry afterwards; a text to a nearly full phone (kept waiting, warned, delivered once there was space).
- Small fixes (2026-12-23): a repeated offer keeps the first name; a received file's type comes from its extension (`FileTypes.kt`), not from the sender; adverts are looked up newest first, failed ones last, at most 256 remembered (`ResolveQueue`); notifications are told apart by device ID. Checked between two API 37.1 emulators: a notification opened its chat and cleared, a PNG previewed and opened. Not tried: the new lookup order with real adverts.
- Fuzzing (2026-12-22): `session_payloads` ran 15 minutes (121,950 runs, ASan) with no findings.
- Debug builds of the Rust core are optimised (`[profile.dev]` in `core/Cargo.toml`): unoptimised, UniFFI's byte-array copying and the crypto held a 40 MiB transfer to under 2 MiB/s over localhost; now about 34 MiB/s.

Not yet verified:
- Never run between two physical phones. One real phone has been tested: see "Real phone" and "Single-phone tests" above.

Local setup notes (Windows):
- The MSVC Rust toolchain needs Visual Studio Build Tools with the C++ workload **and a Windows SDK**. Without the SDK, rustc can't locate MSVC's `link.exe` and falls back to Git's `/usr/bin/link`, failing with `link: extra operand`.
- Install the pinned NDK before the first Android build: `sdkmanager --install "ndk;30.0.16248370"` (the `ndk` version in `libs.versions.toml`). Without it, `:core-bindings:cargoNdkBuild` failed with `NDK is not installed`; Gradle did not download it.
- When a script captures `gradlew` output, send it to a file. The Gradle daemon can hold a pipe open, so the caller hangs after the build ends.
- An emulator that sees `AndroidWifi` but won't join it (`cmd wifi status` says not connected, even after a cold boot): `adb shell cmd wifi forget-network 0` then `adb shell cmd wifi connect-network AndroidWifi open`. Outgoing connections need Wi-Fi now, so this matters.
- An AVD whose back camera isn't `virtualscene` can be started with `-camera-back virtualscene` to scan.
- Two emulators: run `adb -s <host> forward tcp:<port> tcp:<port>` for the listener's port (sessions prefer 47470) and enter `10.0.2.2:<port>` on the other one. When two run at once, one may fail to join the simulated Wi-Fi; host on the one that did. Right after the listening app starts, the first connection through the forward often times out at the TCP level. It is the emulators, not the app: `nc` from the adb shell fails in the same stretches. Try again.
- Hotspots between emulators: start one with `-wifi-server-port 45601` and the other with `-wifi-client-port 45601`, and each sees the other's hotspot (API 37.1; API 26 doesn't). The client gets no address on `AndroidWifi` then, and its reconnecting disturbs scans, so forget that network first (`cmd wifi list-networks`, `forget-network <id>`). Android's join dialog sometimes needs Try again.
- On API 26 the `virtualscene` camera shows a new wall image only from the second scan on: scan, cancel, scan again.
- Real phone against an emulator: start the emulator with `-camera-back webcam0` (`emulator -webcam-list` names the webcams), show the code on the phone and hold it up to the webcam. The emulator reaches the phone's Wi-Fi address through the PC, but the phone can't reach the emulator, so the emulator must scan and connect. The PC must be on the phone's network: here Ethernet is a different network (192.168.88.x) from the Wi-Fi (10.0.0.x), so connect the PC's Wi-Fi too. On a gesture-navigation phone, swipes that start at the screen edge are Back; scroll from the middle, and close the keyboard with `keyevent 111`, not Back.
- Discovery against a real phone with `HostPeer`: save the phone's invite (decode its QR code) to `<dir>/invite.txt`, run `./gradlew :net:testDebugUnitTest --tests '*HostPeer*' --rerun -PhostPeer=<dir> -PhostPeerMode=pair` and tap Accept on the phone. Then run it with `-PhostPeerMode=discover -PhostPeerAddress=<the PC's Wi-Fi address> -PhostPeerSeconds=<n>` and read `<dir>/log.txt`. From PowerShell, quote every `-P` argument: an unquoted IP address gets split. Windows Firewall must let the JDK's `java.exe` accept from the local subnet; here that took a temporary rule, removed afterwards. Text typed with `adb shell input text` gets extra words from the phone's keyboard when it has spaces, so test with text without spaces.
- `HostPeer` without discovery: `-PhostPeerMode=connect -PhostPeerAddress=<phone>:47470` reconnects whenever the connection ends (the phone listens only while the app is open). Write `text <words>` or `file <path>` to `<dir>/send.txt` to make it send. It logs handshake times and file speeds.
- Does the phone freeze the app? `adb logcat -d | grep freezing` shows `moto_freezer`; `adb shell dumpsys power | grep Pairline` shows the wake lock. For battery use, take the starting charge from `dumpsys batterystats --history` at the moment of unplugging: the counter in `dumpsys battery` moves in steps of about 1%.
- cargo-fuzz doesn't link with MSVC (`__start___sancov_pcs` unresolved). Run it in Docker instead: mount the repo read-only, copy it without `core/target` and `android`, then `cargo install cargo-fuzz --locked` and `cargo fuzz run <target> /work/corpus -- -max_total_time=900` in `rustlang/rust:nightly`.
- Scanning between emulators: use an AVD whose back camera is `virtualscene`. Screenshot the host's code, decode it, change the invite's `a=` to `10.0.2.2`, forward its `p=` port to the host, and draw it as a new QR image (code in the top three quarters, clear of the table). Then `adb emu virtualscene-image wall <full path>` (a new file name each time; the emulator caches by name) and `adb emu automation play <sdk>/emulator/resources/macros/Walk_to_image_room` to aim the camera.

## Next steps

1. Phase 1's build order (`docs/design.md`) is done up to its last step, the external security review. The tests that need a second real phone are in `WIP.md`.

## Open questions (owner: David)

- Payloads beyond text, files and calls?
- Post-quantum protection for calls (phase 3) and mailbox messages (phase 4); pairing and sessions are done.
- Group conversations (would point to MLS)?
