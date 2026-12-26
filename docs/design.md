# P2P Encrypted Android App — Architecture

Design document, as of 2026-12-20. Exported from the living design doc; the two
diagrams are described in text. For wire-level details, [protocol.md](protocol.md)
is authoritative where the two differ.

## Summary

Build a Kotlin + Jetpack Compose app around a small Rust protocol core. Phones on the same Wi-Fi pair by scanning a QR code, which carries the host phone's public key and a one-time secret. After that they reconnect over TCP using the Noise Protocol Framework, with no server anywhere.

- **Pairing:** QR scan → `Noise_XKpsk3` handshake.
- **Reconnecting:** mDNS/DNS-SD discovery → `Noise_IKpsk2` (one round trip, both sides authenticated, forward secret).
- **Post-quantum:** both handshakes also run ML-KEM-1024 and mix its secret into the PSK, so recorded traffic stays safe if X25519 is broken ([post-quantum.md](post-quantum.md)).
- **Crypto core:** Rust (`snow`, `ml-kem`, `prost`), exposed to Kotlin through UniFFI. The core never touches sockets: Kotlin moves bytes and the core turns them into events.
- **At rest:** Room on SQLCipher. Its key and the identity key are wrapped by an Android Keystore AES key.
- **Platform:** target API 37 (Android 17), minimum API 26 (Android 8). On Android 17 that means asking for the new `ACCESS_LOCAL_NETWORK` runtime permission.

**Roadmap:** phase 1 is LAN-only, with no servers. Phase 2 adds internet connections via iroh and a relay. Phase 3 adds audio and video calls, LAN first. Phase 4 adds optional offline delivery through a mailbox. Expected server cost at friends-and-family scale is €0–20 a month.

**Code:** [DavidLDawes/pairline](https://github.com/DavidLDawes/pairline) holds the Rust core, the Android skeleton and the protocol specification (`docs/protocol.md`). Where wire details differ, the specification in the repo is authoritative.

## Goals, assumptions and threat model

The app gives two paired phones an authenticated, end-to-end encrypted channel for messages and files. It needs no accounts, servers or internet.

**Assumptions** (change these and the design changes):

- The payload is chat-style messages plus file transfer. Other payloads can use the same channel.
- Phase 1: peers talk only while both are on the same LAN with the app open. Later phases add internet connections, calls and optional offline delivery (see Phased roadmap).
- Pairing happens in person, with both phones in hand.
- Android only for now. The Rust core keeps an iOS or desktop port open.

**Threat model**

| Adversary | Can | Defence |
| --- | --- | --- |
| Passive LAN observer | Sniff all Wi-Fi traffic | Noise transport encryption (ChaCha20-Poly1305) |
| Active LAN attacker | Spoof mDNS, ARP-poison, intercept TCP | Static keys pinned at pairing; handshake fails on any key mismatch |
| Bystander during pairing | Photograph the QR code, race to connect | One-time secret, 2-minute TTL, single use, and a prompt on both phones with a check code; the host's also shows the joining device's name |
| Network tracker | Log mDNS adverts over time | Random service names; peer tag in TXT rotates every 10 minutes |
| Thief with locked phone | Copy app storage | SQLCipher database; keys wrapped by a hardware-backed Keystore key |
| Recorded traffic, later key theft | Decrypt old sessions | Fresh ephemeral keys per session give forward secrecy |

Out of scope: a compromised OS or rooted phone, a malicious paired peer, and traffic analysis of sizes and timing.

## Options reviewed

Each decision below lists the options considered, with the chosen one first.

| Decision | Options | Choice and why |
| --- | --- | --- |
| App language and UI | **Kotlin + Compose**; Flutter; React Native; Kotlin Multiplatform | Kotlin + Compose. Native access to NSD, Keystore, CameraX and services with no bridge. Flutter and React Native add a layer exactly where this app is platform-heavy. |
| Where the protocol lives | **Rust core via UniFFI**; pure Kotlin | Rust. Memory-safe, unit-testable on a laptop, portable to iOS or desktop. Cost: an NDK build (cargo-ndk) and about 1–2 MB of `.so` per ABI. Pure Kotlin is the simpler fallback (see Risks). |
| Secure channel | **Noise Framework**; TLS 1.3 with pinned self-signed certs; hand-rolled ECDH + AEAD | Noise. Built for pinned raw public keys, small, and has formal analyses of its patterns. TLS works but certificate plumbing adds bulk for no gain. Hand-rolled schemes are where bugs live. |
| Noise library | **`snow` (Rust)**; Signal's `noise-java` fork; newer Kotlin ports | `snow`: active, rev-34 complete except the fallback modifier, widely used. It was audited once, before 0.10 ([Trail of Bits, 2024](https://github.com/trailofbits/publications/blob/bf5f47b1b4a53560e36b81655142329751230883/reviews/2024-03-agilebits-snow-securityreview.pdf)), so wrap it with test vectors and fuzzing. |
| Cipher suite | **25519 / ChaChaPoly / BLAKE2s**; P-256 / AES-GCM | 25519 + ChaChaPoly: constant-time and fast on phones without AES instructions. |
| Pairing | **QR code + one-time secret**; 6-digit code via PAKE; SAS comparison after plain `XX`; Bluetooth; NFC | QR only. The 6-digit code was dropped on 2026-12-20: SPAKE2 relies on the same maths as X25519, so if that is broken, one recording reveals the pair secret. A plain SAS check is weak: a man-in-the-middle can grind ephemeral keys until two 6-digit codes collide (about 2^20 tries) unless the protocol adds a commitment round, so the check code shown after a QR pairing has one. A PAKE gives the attacker one guess per attempt. |
| Transport | **TCP on the LAN**; UDP + custom reliability; WebRTC; Wi-Fi Direct; Wi-Fi Aware | TCP: reliable, ordered, simple. WebRTC drags in signalling and ICE for no benefit on one LAN. Wi-Fi Direct and Aware are flaky across vendors; keep them as later fallbacks. |
| Discovery | **NsdManager (DNS-SD/mDNS)**; UDP broadcast; addresses from the QR only | NSD for reconnects. The QR carries IP and port, so pairing doesn't depend on discovery. |
| Serialization | **Protobuf (`prost` in the core)**; CBOR; JSON | Protobuf: compact, schema'd, evolvable fields. |
| Local storage | **Room + SQLCipher**; plain Room with per-field encryption; Jetpack Security | SQLCipher encrypts the whole file, metadata included. Jetpack Security (`security-crypto`) is deprecated ([reference](https://developer.android.com/reference/kotlin/androidx/security/crypto/package-summary)). |

## Architecture

The app has five layers. A sans-IO Rust core does every cryptographic operation; Kotlin owns the UI, sockets, discovery and storage.

*Diagram (text form): "The Rust core does all crypto; Kotlin owns UI, I/O and storage." Phone A, top to bottom:*

1. *UI — Compose screens: Pair, Chats, Files, Settings · an app-wide `Messenger` + StateFlow (not a ViewModel, so connections outlive the screens).*
2. *Kotlin services — Connections (TCP, outbox) · Discovery (NSD, peer tags) · Pairing UI (QR, camera) · Repository (Room DAOs).*
3. *UniFFI-generated Kotlin bindings — bytes and events cross here.*
4. *Rust core (sans-IO, no sockets) — Noise (snow) · Pairing (ML-KEM, PSKs) · Wire format (frames, prost) · Keys (BLAKE2s, zeroize).*
5. *Android platform — Keystore (StrongBox/TEE) · SQLCipher (encrypted DB) · NsdManager (DNS-SD) · Sockets (Wi-Fi network), linked to Phone B (same app, paired) by TCP + Noise and mDNS.*

Read it top down: a screen action goes through a Kotlin service, crosses the UniFFI bridge into the core, and comes back as bytes for the socket. Kotlin unwraps keys with the Keystore and passes them into the core at startup.

- **Core API (sketch):** `Session.feed(bytes) -> List<Event>`, `Session.send(AppMessage) -> bytes`, `Pairing.startHost()`, `Pairing.join(qr)`. Events: `HandshakeDone(peer)`, `Message(...)`, `NeedsAccept(peerInfo, words)`, `Error(...)`. (As built, see `core/crates/p2p-ffi/src/lib.rs`: `PairingHost`, `PairingJoiner`, `SessionInitiator`, `accept_session`, `SecureSession`, `FrameDecoder`.)
- **Why sans-IO:** the core can be tested with plain byte arrays, fuzzed, and reused on another platform without touching Android networking.
- **Threading:** one coroutine per connection reads frames and calls the core; the core is synchronous and holds no global state.

## Pairing protocol

Pairing leaves each phone holding the other's static public key and a shared 32-byte pair secret. Every later connection depends on these.

Each install generates one long-term X25519 static key pair on first launch. Device ID = first 16 bytes of BLAKE2s(static public key). Keys and IDs below are those values.

**Primary path: QR code.** Host = phone A (shows the QR). Joiner = phone B (scans it).

1. A taps **Add device**. It opens a TCP listener on a random port and generates a 32-byte one-time secret `K` (valid 2 minutes, single use).
2. A shows a QR code: `pairline://pair?v=1&a=<IPv4,IPv6>&p=<port>&s=<A static pub>&k=<K>&n=<A display name>`, binary fields and the name base64url. That fits a QR code with ECC level M.
3. B scans it and connects to the address and port.
4. B is the Noise initiator with `Noise_XKpsk3_25519_ChaChaPoly_BLAKE2s`, prologue `"pairline-pair-v4"`, A's static key from the QR, and `K` mixed with an ML-KEM-1024 secret as the PSK. `XK` proves A holds the key in the QR. The PSK proves B saw the QR. B's static key travels encrypted.
5. Handshake payloads carry a protobuf `Hello`: display name, device model, protocol versions, capabilities.
6. Both phones show a 6-digit check code and ask **"Does Bob's Pixel 9 show this code too?"** with Yes and No. This is the backstop against a bystander who photographed the QR, and against a swapped QR code that puts someone in the middle. The code depends on a random nonce from each side, and A commits to its own first, so nobody can search for a matching code. Both users have to agree.
7. Once B's user has confirmed, A sends one encrypted accept-or-decline message. (A declines without waiting.) An acceptance carries `pair_secret`: 32 random bytes A generates when its user says Yes. B stores the peer only if A accepted, because a wrong secret fails only at A. Both then store peer key + pair secret + name, and close. `K` is erased whether or not the pairing worked. (Version 1 derived `pair_secret` from the handshake hash, which Noise doesn't promise is secret.)

**The code only works while it is on screen.** Leaving the pairing screen in any way, or locking the phone, stops the host. The screen is kept out of screenshots and recordings, and ignores taps while another app draws over them. The 2 minutes also count time asleep, which coroutine timeouts and `Instant` don't.

**No code fallback.** A phone that can't scan can't pair. A replacement would need a full-length secret, not a short code; see [post-quantum.md](post-quantum.md).

Unpairing deletes the peer row and its pair secret on this phone and sends an `Unpair` message over an authenticated session if the peer is reachable.

## Reconnection, sessions and wire protocol

Paired phones find each other with DNS-SD and open a fresh Noise session every time they connect, so each session has its own ephemeral keys.

**Discovery.** While the app is open, each phone registers `_pairline._tcp` with a random instance name (`pairline-<8 random hex>`). The TXT record holds `v=1` and the tags (`t=`, then `t2=` and so on when one string is full; see protocol.md). For each paired peer, `tag = first 8 bytes of BLAKE2s-keyed(pair_secret, "discovery" || sender device ID || window)`, where `window = floor(unix_time / 600)` as a big-endian `u64`. A phone publishes one tag per paired peer, up to the TXT size limit. Peers recognise each other by tag; anyone else sees random strings that change every 10 minutes. On a match, the phone with the lower device ID connects, which avoids duplicate connections.

- **Tags differ by direction.** The sender's device ID is in the input, so two paired phones never publish the same tag. Without it, an observer could link any two phones showing a matching tag and learn who is paired with whom.
- **Clock skew.** A receiver accepts tags for the previous, current and next window, so phone clocks may differ by up to 10 minutes.
- **Rotate everything together.** At each window boundary, re-register under a new random instance name, so the old and new tags can't be linked through a name that stayed the same. Addresses and the mDNS host name can still link them; the threat model accepts that on a shared LAN.
- **One-way discovery.** If the lower-ID phone doesn't connect within a few seconds of the higher-ID phone seeing its tag, the higher-ID phone connects instead. NSD often works in only one direction.
- **Leaks:** the number of tags shows roughly how many peers a phone has. Pad to a fixed count with random tags if that matters.

**Handshake.** `Noise_IKpsk2_25519_ChaChaPoly_BLAKE2s`, as in WireGuard, prologue `"pairline-session-v3"`, PSK = `pair_secret` mixed with a fresh ML-KEM-1024 secret. The initiator already knows the responder's static key, so it is one round trip. The responder looks up the initiator's decrypted static key in its peer table and drops unknown keys silently.

**Replays.** Message 1 carries a number that rises with every session, and a proof of it made from `pair_secret`. The responder answers only a number higher than any before from that peer, so a recording gets no reply. It is a count and not a time, because a phone with a wrong clock would otherwise be locked out. A message 1 that was held back and never arrived still gets one reply, though the attacker can't finish the session. So a responder treats a peer as connected only once the first valid transport message arrives from it, and never drops an existing session for that peer before then. The initiator's `Hello` in message 1 is protected only by the two static keys, not forward secret, so it carries nothing beyond what pairing already exchanged.

**Framing.** TCP stream of frames: `u16 length (big-endian) || Noise ciphertext`, at most 65,535 bytes (the Noise message limit). Each plaintext is one protobuf `Envelope`:

| Message | Purpose |
| --- | --- |
| `Hello` | Versions, capabilities, display name (first message each way) |
| `Text` | Message ID (UUIDv7), body, timestamp |
| `Ack` | Delivered message IDs |
| `FileOffer` / `FileAccept` / `FileReject` | Name, size, MIME type, BLAKE3 hash |
| `FileChunk` | Offer ID, offset, up to 60 KiB of data |
| `FileDone` | Offer ID; receiver checks the hash |
| `Ping` / `Pong` | Keep-alive every 30 s; drop after 3 misses, also while sending is blocked |
| `Rekey` | Both sides call `rekey()` after 2^20 messages or 1 GiB |
| `Unpair` / `Close` | Teardown |
| `PairDecision` | Host's accept/decline, sent once after pairing |

**Versioning.** The prologue and `Hello` carry the protocol version. New protobuf fields are optional; a breaking change bumps the prologue string, so old and new builds fail cleanly at the handshake.

**Reliability.** Unacked texts sit in an outbox and resend after reconnect. Message IDs make duplicates harmless. File transfers resume from the last acked offset.

## Key storage and data at rest

One hardware-backed Keystore key protects everything else. App data on disk is ciphertext.

1. **Wrapping key:** AES-256-GCM in `AndroidKeyStore`, non-exportable, in StrongBox when the phone has it and the TEE otherwise.
2. **Identity key:** the X25519 static private key is created in software, because `snow` needs the raw scalar. It is stored only after AES-GCM wrapping with the Keystore key. Keystore's own X25519 support can't feed `snow`, and it isn't on every device.
3. **Database key:** a random 32-byte SQLCipher raw key, wrapped the same way. It stays in memory while the database is open. If it is lost or wrong, opening fails and the file is kept. SQLCipher holds peers, pair secrets, messages and the outbox.
4. **Received files:** written to app-private storage by default. An explicit **Save** copies a file out through the Storage Access Framework; after that, it is the user's. **Open** lets one app the user picks read that one file, through a `FileProvider` that covers only whole files. Files rely on Android's file-based encryption, not SQLCipher; the database holds their names, sizes and hashes. A file from a paired phone is accepted if there is room for it plus 64 MiB, and if the user agrees: each peer has an **Auto-accept files** setting (decided 2026-12-21, built the same day), off by default. With it on, files are accepted at once; with it off, the offer shows in the chat with Accept and Decline, and a notification if the chat isn't on screen. The About page tells users that files rely on Android's encryption, not the database's. Sent files are copied in when the user picks them, so a transfer can resume even if the original moves.
   - **Allow file transfers in** (decided and built 2026-12-23), on by default, turns files from one peer off completely, for phones with little space. Files on their way or awaiting an answer stop, what arrived of them is deleted, and the other phone is told, so its "Send a file" is greyed out and says why.
   - Room is set aside for the rest of every file being received, so several at once can't use up the 64 MiB margin; the free space is checked again every 4 MiB.
   - With less than 32 MiB free, texts and offers aren't stored or acknowledged, and the user is told. A paired phone that sends far more than people write is slowed down (`Allowance`: 4 MiB at once, then 4 KiB/s), and at most 50 of its files can await an answer.
5. **In memory:** the Rust core keeps its own copies of keys in `zeroize` types. `snow` doesn't wipe the copies it holds, including session keys, so those can stay in memory after use. Kotlin passes key material as `ByteArray` and clears it after use, never as `String`.

**Optional app lock:** a second Keystore key that requires biometric or device-credential authentication (`setUserAuthenticationRequired`). It gates opening the database. Without it, data is protected while the phone is locked but readable by anyone who unlocks it.

**Backup:** exclude the database and wrapped keys from Auto Backup and device transfer (`dataExtractionRules`). Keystore keys don't move between phones, so a restored copy would be unusable anyway. On a new phone, users pair again.

## Android platform concerns

The biggest platform constraint is Android 17's local-network permission. Apps targeting API 37 need the runtime permission `ACCESS_LOCAL_NETWORK` for any LAN traffic, including accepting inbound TCP ([Android docs](https://developer.android.com/privacy-and-security/local-network-permission)).

**Permissions**

| Permission | Why | Applies on | When asked |
| --- | --- | --- | --- |
| `ACCESS_LOCAL_NETWORK` (runtime, NEARBY_DEVICES group) | Listen, connect, NSD | Android 17+ (API 37). Older versions need only `INTERNET`. | First pairing, with a rationale screen; skipped below API 37 |
| `CAMERA` (runtime) | Scan the pairing QR code | All versions | When the joiner taps Scan |
| `POST_NOTIFICATIONS` (runtime) | Notification for the foreground service and incoming messages | Android 13+ (API 33); granted automatically below | After first pairing |
| `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE` | Sockets; know when Wi-Fi changes | All versions | Install time |
| `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_REMOTE_MESSAGING` | Keep connections and transfers alive in the background | All versions; service types mandatory from Android 14 (API 34) | Install time |
| `WAKE_LOCK` | Stay connected with the screen off | All versions | Install time |
| `NEARBY_WIFI_DEVICES` (runtime, NEARBY_DEVICES group) | Start a hotspot | Android 13+; below that `ACCESS_FINE_LOCATION`, with location turned on | When the user picks Use my hotspot; Android 17 has granted it already with `ACCESS_LOCAL_NETWORK` |
| `CHANGE_WIFI_STATE`, `CHANGE_NETWORK_STATE` | Start a hotspot; join one | All versions | Install time |

NSD's system picker (`FLAG_SHOW_PICKER`) avoids the permission for one-off connections. This app must also listen for inbound connections, so it needs the full permission anyway.

**Lifecycle**

- Listen and advertise only while the app is in the foreground. This is the simplest battery and privacy story.
- While any peer is connected, `MessagingService` runs as a foreground service, so connections, transfers and incoming texts carry on with the app in the background. It is started while the app is on screen (Android forbids starting one from the background) and stops itself when the last connection closes. Its notification names who is connected and has a Disconnect action. The type is `remoteMessaging` (no runtime prerequisites, no time limit); Android's docs steer messaging apps to it rather than `connectedDevice`. Connections don't survive the process, so it isn't restarted if killed.
- The service alone isn't enough on every phone: Motorola's `moto_freezer` freezes the app about 25 s after the screen goes off, foreground service or not, and Android then closes its sockets. A battery-optimisation exemption doesn't stop it; a partial wake lock does. So the service holds one while a file is moving, or while a connected peer has **Stay connected when locked** on (per peer, in the chat's menu, on by default). On a moto g (2026) that cost about 1–2% of the battery per hour, against about 0.9% in deep sleep (one run each, roughly measured). It costs nothing while no phone is connected.
- Stop the listener and NSD registration on `onStop`; open connections stay up in the service. A phone in the background is therefore not found, and can't be reached, until its app is opened again.
- Texts and files arriving while their chat isn't on screen raise a notification, one per peer. On a locked phone that hides sensitive content, it says only "New message".

**Network quirks**

- **Client isolation** on guest, hotel and many office networks blocks phone-to-phone traffic. The pairing screen always offers **Use my hotspot**, and a joiner that can't reach the host is pointed to it. A starts a `LocalOnlyHotspot`, and the QR also carries its name, password and A's session port. B joins it with `WifiNetworkSpecifier` (Android 10+, for this app only, after a system prompt); on Android 8 and 9, which lack that, the user joins it in Settings. The hotspot stays on after pairing so the phones can talk, until the user taps Stop (or Leave on B); an attempt that comes to nothing stops it.
  - Android picks a new name and password each time, so meeting again means scanning again. Paired phones do the same as new ones: pairing again keeps the chat and replaces the pair secret.
  - Android doesn't say which address the hotspot has. It is the private IPv4 address on an interface that no joined network uses; Android 17 also lists the hotspot as a network, marked local.
  - Many phones leave their own Wi-Fi while they run or join a hotspot, which drops sessions there until it ends. A moto g (2026) does as host, keeping mobile data, and is back on its Wi-Fi about 20 s after Stop.
  - Discovery over the hotspot worked between emulators but not between a moto g and a PC, for reasons not yet known. Pairing over it doesn't need discovery.
- **Several networks:** outgoing connections (sessions and pairing) are bound to a Wi-Fi or Ethernet `Network` (`Network.bindSocket`, in `LocalNetworks`), preferring the one with a route to the address, so traffic never leaks to mobile data; with neither, connecting fails with "this phone isn't on Wi-Fi". The listeners are open on every interface, so incoming connections are closed unread unless they arrive on Wi-Fi, Ethernet or this phone's hotspot (or from the phone itself, for `adb forward`). Still to do: detect VPNs that capture LAN traffic and tell the user.
- **Addresses change:** the QR lists up to 8 current private addresses (IPv4 and unique-local IPv6). Public ones are left out, and a phone refuses an invite that has any, so a stranger's code can't make it call out to the internet; a network with only public addresses needs the hotspot; reconnects always rediscover via NSD, never reuse stored IPs.
- **NSD reliability** varies by vendor. Add a manual retry, and fall back to scanning a fresh QR, which carries the address.

**Older Android versions (API 26–36)**

- Declare every permission in the manifest, but request only those that exist on the running version (`Build.VERSION.SDK_INT` checks).
- NSD is buggier on older versions. Queue service resolves so only one runs at a time; I believe Android 13 and earlier reject concurrent resolves (verify). Test on older Samsung and Xiaomi builds.
- Many older phones have no StrongBox; the TEE fallback covers them.
- The Rust core ships its own crypto, so encryption behaves identically on every version.
- The pinned Compose and AndroidX versions run on API 26: pairing, texts, files, notifications and the foreground service were checked on an Android 8 emulator. The UniFFI bindings needed `java_8_compatible`, because by default they call `Reference.reachabilityFence`, which is API 28.

## Phased roadmap

The app ships in four phases. Phase 1 needs no servers; each later phase adds one capability and at most one kind of server.

| Phase | Adds | Server | Cost |
| --- | --- | --- | --- |
| 1 · LAN only | QR pairing, Noise; messages and files; same Wi-Fi only | None | €0/month |
| 2 · Internet | iroh: direct QUIC; relay when needed; Noise inside iroh | iroh relay (VPS) | about €5–20/month |
| 3 · Calls | WebRTC media; 3a: LAN, no server; 3b: STUN + TURN | Cloudflare TURN | 1,000 GB/month free |
| 4 · Offline | Mailbox, opt-in; push wake-up; Double Ratchet | Worker + push | free tier at first |

Phases ship in order; each ends with a security review. Phase 1 is the design in the sections above. Phases 2–4 are below; costs are for friends-and-family scale.

## Internet connectivity (phase 2)

Phase 2 lets paired phones reach each other anywhere, using [iroh](https://docs.rs/crate/iroh/latest) 1.x inside the Rust core. Iroh dials peers by public key, tries a direct QUIC connection by hole punching, and falls back to a relay server.

- **Expect a relay share:** an independent 2026 measurement of a similar system found hole punching succeeds about 70% of the time ([Trautwein et al., IMC '26](https://arxiv.org/abs/2604.12484)). Plan for 10–30% of connections going through a relay.
- **Pairing additions:** the QR code also carries the host's iroh endpoint ID and home relay URL. Pairing itself stays in person.
- **Noise stays on top:** the existing `IKpsk2` session runs inside one iroh QUIC stream. Pinned keys and the wire protocol are then the same on LAN and internet, and a relay only ever sees Noise ciphertext. The cost is double encryption, which is small.
- **Transport abstraction:** Kotlin's connection manager gains a second transport. It prefers the LAN TCP path when NSD finds the peer and uses iroh otherwise. Whether iroh's own local discovery could replace the NSD path is unverified.
- **Reachability:** the phone is reachable only while the app is open, or during a foreground service. Phase 4 handles delivery to closed apps.
- **Privacy cost:** the relay operator sees IP addresses, timing and volume, never content. Self-hosting keeps that metadata in your hands.
- **Mobile data:** add a setting for "internet connections on Wi-Fi only".

## Audio and video (phase 3)

Calls use WebRTC for media, signalled over the existing Noise channel. They ship LAN-only first, then over the internet.

- **Why WebRTC:** it brings echo cancellation, jitter buffers, congestion control and Opus/VP8/H.264 codecs. Building those on raw iroh streams would take months. Use a prebuilt `libwebrtc` Android package.
- **Signalling:** SDP offers, answers and ICE candidates travel as new `Envelope` messages (`CallOffer`, `CallAnswer`, `IceCandidate`, `CallEnd`) over the authenticated Noise session.
- **End-to-end authentication:** each side's DTLS certificate fingerprint is inside the SDP, so it arrives over Noise. A relay or TURN server can't swap in its own keys, and media stays encrypted end to end via DTLS-SRTP.
- **Phase 3a, LAN only:** ICE with host candidates only. No STUN or TURN, no server. Offered only when both phones are connected over the LAN transport.
- **Phase 3b, internet:** add [Cloudflare's free STUN](https://developers.cloudflare.com/realtime/turn/faq/) and Cloudflare TURN for calls that can't connect directly. TURN credentials are short-lived and issued per call.
- **Cost guardrails:** voice is about 30 MB per relayed hour, so always allow it. 720p video is about 1.35 GB per relayed hour (estimates at ~32 kbps and ~1.5 Mbps), so relayed video starts at a lower bitrate and the app can cap it.
- **Why not the iroh relay:** iroh relays are built for reliability, not real-time media. I believe they carry traffic over TCP, which adds lag under packet loss (unverified).
- **New permissions:** `RECORD_AUDIO` and `CAMERA` at call time, `MODIFY_AUDIO_SETTINGS`, and a foreground service of the microphone/camera type during calls.

## Offline delivery (phase 4, optional)

Phase 4 lets a message reach a phone whose app is closed or offline. Each user can switch it on or off; with it off, the app behaves as in phase 2.

- **Mailbox:** a Cloudflare Worker with one Durable Object per mailbox. It stores opaque encrypted blobs until the recipient fetches them, then deletes them. Blobs expire after 30 days.
- **Mailbox addressing:** each pair derives a mailbox ID and an access token from `pair_secret`. The server never learns device keys or names. It sees only IP addresses, blob sizes and timing.
- **Wake-up, one code path via [UnifiedPush](https://unifiedpush.org/developers/intro/):** the app registers with a distributor and gets an endpoint URL. When a blob arrives, the mailbox Worker sends a content-free Web Push (RFC 8030/8291, encrypted) to that URL. No extra server is needed.
  - **Play build:** bundles FCM as the default distributor, so users install nothing extra. The Worker then also needs a Firebase service-account key.
  - **FOSS build:** uses whatever distributor the user has (ntfy, self-hosted or at ntfy.sh, or others).
  - **No distributor:** a WorkManager check every 15 minutes (Android's minimum interval). Slower, but needs no infrastructure.
- **Asynchronous encryption:** Noise needs both phones online to start a session. Mailbox messages use an Olm (Double Ratchet) session from [`vodozemac`](https://github.com/matrix-org/vodozemac) (Apache-2.0). The session is established live during pairing, so no prekey server is needed.
- **vodozemac trade-offs, accepted:**
  - No post-quantum protection; libsignal has PQXDH and SPQR but is AGPL.
  - Olm v1 uses 64-bit message authentication tags.
  - A February 2026 disclosure showed its key agreement doesn't reject all-zero X25519 outputs. In-person, authenticated key exchange makes this unexploitable here, but the app adds its own check and pins a patched release ([Matrix analysis](https://matrix.org/blog/2026/02/analysis-of-reported-issues-in-vodozemac/)).
  - Last formal audit 2022 ([Least Authority](https://leastauthority.com/blog/audit-of-matrix-vodozemac/)).
- **Live path unchanged:** when both phones are online they still talk directly over Noise. The mailbox is only a fallback and fills the same outbox and ack flow.
- **Abuse limits:** per-mailbox quotas on size, count and rate, so the free tier can't be exhausted.

## Hosting and costs

At friends-and-family scale the servers should cost €0–20 a month, mostly the iroh relay. Avoid AWS and Google Cloud for relays: their per-GB egress charges grow with every relayed byte.

| Server | Phase | Home | Cost at small scale | Cost driver at scale |
| --- | --- | --- | --- | --- |
| iroh relay | 2 | n0 public relays for testing, then a budget VPS with ~20 TB traffic, or [n0's hosted relay](https://iroh.computer/services/hosting) at $19/month + usage | €0 (testing), then about €5–20/month | Relayed messages and files; add a VPS per region |
| STUN | 3b | Cloudflare | Free and unlimited | None |
| TURN | 3b | [Cloudflare Realtime TURN](https://developers.cloudflare.com/realtime/pricing/) | First 1,000 GB/month free | $0.05/GB after that (relayed video, ~$0.07 per relayed hour) |
| Mailbox | 4 | Cloudflare Workers + Durable Objects | Free tier | Requests and storage; blobs are deleted after fetch |
| Push | 4 | FCM / UnifiedPush | Free | None |

For comparison, AWS charges about $0.09/GB after 100 GB free each month ([rates](https://egresscost.com/aws/data-transfer-pricing)). That is about $0.12 per relayed video hour, and more for relays that run all day.

VPS prices moved a lot in 2026: Hetzner, the usual budget pick, raised prices twice. Compare Hetzner, OVH and Netcup when you buy, and check the included traffic, not just the monthly price.

The relay, mailbox and TURN configuration should all be settings that can be changed. Anyone running the open-source app can then point it at their own servers.

## Licensing

The app is licensed under MPL-2.0: anyone who distributes changes to its files must publish those changes, but the code can be combined with other code under other terms ([MPL 2.0 FAQ](https://www.mozilla.org/en-US/MPL/2.0/FAQ/)). This is not legal advice.

- **Dependencies fit:** snow, ml-kem, iroh, prost, vodozemac and the AndroidX libraries are MIT or Apache-2.0; UniFFI is MPL-2.0 itself. AGPL and GPL-only libraries are excluded, which rules out `libsignal`.
- **GPL reuse:** MPL-2.0 is GPL-compatible by default, so GPL projects can reuse the code.
- **Servers:** MPL applies only when software is distributed, so a modified relay or mailbox run as a service needn't be published. If that matters for the mailbox Worker, license that component under AGPL-3.0 separately.
- **Two build flavours:**
  - **Play build:** FCM as the default push distributor.
  - **FOSS build for F-Droid:** UnifiedPush only, no Google services.
  - **Both** scan QR codes with ZXing: one scanner to test, and no closed-source Google library in a private messenger. Reconsider ML Kit for the Play build only if ZXing scans badly on real phones.
- **Future iOS port:** MPL is believed to be App Store-compatible, whereas GPL-family licences are not (unverified).
- **Housekeeping:** add an SPDX header to every source file; check dependency licences in CI with `cargo-deny` and a Gradle licence plugin; choose a DCO or CLA before accepting outside contributions (only a CLA allows relicensing later).

## Libraries and tooling

Pin exact versions at project start. The ones named here were current as of this writing.

| Layer | Library / tool | Role |
| --- | --- | --- |
| Rust core | [`snow`](https://github.com/mcginty/snow) 0.10 | Noise handshakes and transport |
| Rust core | [`ml-kem`](https://docs.rs/ml-kem) 0.3 (RustCrypto) | Post-quantum half of the hybrid handshakes; unaudited |
| Rust core | `blake2`, `blake3`, `zeroize`, `getrandom` | Tag and key derivation, file hashes, key hygiene, randomness |
| Rust core | `prost` (+ `protox` at build time) | Protobuf wire messages |
| Bridge | [UniFFI](https://github.com/mozilla/uniffi-rs) 0.33 + `cargo-ndk` | Kotlin bindings, builds for arm64-v8a, armeabi-v7a, x86_64 |
| App | Kotlin 2.x, Coroutines + Flow | Language, concurrency |
| App | Jetpack Compose + Material 3, Navigation | UI |
| App | Hilt | Dependency injection |
| App | `java.net` / `java.nio` sockets on `Dispatchers.IO` (or Ktor network) | TCP listener and client |
| App | `NsdManager` | DNS-SD advertise and discover |
| App | Room 3 + `net.zetetic:sqlcipher-android` | Encrypted database |
| App | Android Keystore (`javax.crypto` + `KeyGenParameterSpec`) | Wrapping keys |
| App | CameraX | Camera preview and frames for scanning |
| App | ZXing `core` | QR generation and reading |
| Test | `cargo test`, `cargo-fuzz`, Noise test vectors | Core correctness, fuzzing the frame and handshake parsers |
| Test | JUnit, Turbine, two emulators on one host network | App and end-to-end pairing tests |

**Build settings:** minSdk 26 (Android 8, about 99% of active devices; minSdk 29 would reach about 94%), targetSdk 37, R8 on, 16 KB page-aligned native libraries ([distribution data, Oct 2026](https://composables.com/android-distribution-chart)).

**Later phases add:** `iroh` 1.x (phase 2), a prebuilt `libwebrtc` for Android (phase 3), and `vodozemac` plus the UnifiedPush client, with FCM in the Play build only (phase 4).

## Risks, open questions and build order

The main risks are crypto crates with little or no auditing and Wi-Fi networks that block phone-to-phone traffic. Both have a fallback planned.

**Risks**

- **Library assurance:** `snow` had one third-party audit, in 2024, before the 0.10 release used here; `ml-kem` has had none. Mitigate with official Noise test vectors, interop tests against a second implementation (for example Go `flynn/noise`), fuzzing, and an external review before release.
- **Rust build complexity:** NDK toolchains, ABI splits and UniFFI version bumps cost time. If that outweighs the benefit, the fallback is pure Kotlin: a maintained Noise port on the JCA (X25519 and ChaCha20-Poly1305 are in Conscrypt), with the same protocol and wire format.
- **Client isolation:** common on public and office Wi-Fi. The hotspot fallback covers it, at the cost of more permissions and a clumsier flow.
- **Vendor NSD bugs:** the QR path doesn't depend on NSD, but reconnects do. Plan device-lab testing on Samsung, Xiaomi and Pixel.

**Open questions**

- Which payloads beyond text, files and calls matter (sync, location, something else)? That decides chunking and priorities.
- Post-quantum: pairing and sessions are done. Calls (phase 3) and the mailbox ratchet (phase 4) still need an answer; vodozemac has no post-quantum mode today. See [post-quantum.md](post-quantum.md).
- Should more than two devices share a conversation (groups)? That would point to MLS rather than pairwise sessions.

**Build order (phase 1)**

1. Rust core: Noise wrapper, framing, protobuf, state machine; tests and fuzzing on a laptop. *(Done; pairing moved to v2 with a host-chosen pair secret. The official Noise test vectors generated by cacophony, a second implementation, pass for both handshakes.)*
2. UniFFI bindings and a bare Android app that connects two emulators by typed IP. *(Bindings done; done: two emulators pair, connect by typed IP and chat.)*
3. Keystore wrapping, SQLCipher, peer table. *(Done.)*
4. QR pairing end to end, including the Accept prompt and the 6-digit check code. *(Done and checked between two emulators with a simulated camera; not yet on real phones.)*
5. NSD discovery with rotating tags; `IKpsk2` reconnects. *(Done: checked between a real phone and a computer standing in for a second phone, including a tag rotation; not yet between two phones. Wire details are in protocol.md.)*
6. Messaging UI, outbox and acks. *(Done.)*
7. File transfer with resume. *(Done.)*
8. Hotspot fallback, foreground service. *(Done; the hotspot checked with one real phone hosting, not yet with two.)*
9. External security review, then beta.

Phases 2–4 follow the roadmap above. Each ends with its own security review before release.

**Sources:** [Android local network permission](https://developer.android.com/privacy-and-security/local-network-permission) · [snow](https://github.com/mcginty/snow) · [ml-kem](https://docs.rs/ml-kem) · [UniFFI](https://github.com/mozilla/uniffi-rs) · [androidx.security.crypto](https://developer.android.com/reference/kotlin/androidx/security/crypto/package-summary) · [Noise Protocol Framework](https://noiseprotocol.org/)
