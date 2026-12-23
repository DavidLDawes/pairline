# Security review plan

How to review Pairline against its [threat model](threat-model.md). It works for
a person or for an AI model. An AI review is useful preparation, not a
replacement for an independent one.

## Rules

1. **Judge the code, not the claims.** `CLAUDE.md`, `docs/` and the comments say
   what is intended and what someone tested. Check them; don't count them as
   evidence.
2. **This repository is public.** Write findings only to `review-findings/`,
   which Git ignores. Never put them in commits, issues, pull requests or web
   searches. Real problems go through [SECURITY.md](../SECURITY.md).
3. **Don't change the app.** Throwaway tests may go in `review-findings/`, or in
   the tree if they are removed again. Fixes come later, one at a time.
4. **Test only on this computer:** unit and loopback tests, and emulators. No
   real phones, networks or services.
5. **Prove it or label it.** A finding needs the code path (`file:line`), who
   attacks and how, and the result. Give a failing test where practical.
   Otherwise mark it *unproven* and say what would settle it.
6. **Breaking standard cryptography is out of scope** (X25519, ML-KEM,
   ChaCha20-Poly1305, BLAKE2s). How Pairline combines and uses it is in scope.

## Working in stages

A review may be cut off, so each stage stands alone.

- Start by reading `review-findings/progress.md` if it exists, and carry on from
  the first stage not marked done.
- Read only what a stage needs. Write each finding to
  `review-findings/<stage>.md` **as soon as it is found**.
- At the end of a stage, record in `progress.md` that it is done, what was
  checked and found sound, and what was skipped.
- Go in order: the stages that matter most come first.

| Stage | Read | Lines | Main goals |
| --- | --- | --- | --- |
| **1 Pairing and hybrid** | `protocol.md`, `p2p-core`: `pairing.rs`, `hybrid.rs`, `keys.rs`; `net/Pairing.kt` | 1,300 | G2, G3, G4 |
| **2 Sessions** | `p2p-core`: `session.rs`, `framing.rs`; `net`: `PeerConnection.kt`, `SessionListener.kt`, `FramedConnection.kt` | 1,000 | G1, G2, G5, G7 |
| **3 Bindings** | `p2p-ffi/src/lib.rs`, `proto/envelope.proto` | 1,000 | G6, G14 |
| **4 Files** | `p2p-core/files.rs`, `net/FileExchange.kt`, `app/Thumbnails.kt`, `file_paths.xml` | 650 | G6, G7, G8, G12 |
| **5 Storage and keys** | all of `data`, `LocalDevice.kt`, backup rules | 850 | G8, G10, G14 |
| **6 App state** | `Messenger.kt` | 1,150 | G3, G5, G7, G8 |
| **7 Network and discovery** | `discovery.rs`, `DiscoveryTags.kt`, `LanDiscovery.kt`, `LocalNetworks.kt`, `LanAddresses.kt`, `Endpoint.kt`, `Hotspot.kt` | 850 | G7, G9, G13 |
| **8 Android surface** | manifest, `MainActivity.kt`, `MessagingService.kt`, `Notifications.kt`, `QrScanner.kt`, `PairScreen.kt`, a search for logging | 700 | G4, G11, G12 |
| **9 Build and supply chain** | Gradle files, ProGuard rules, `Cargo.toml`s, `deny.toml`, workflows | 600 | G15 |
| **10 Refute and report** | `review-findings/` and the code it cites | | all |

## Questions to start from

These are prompts, not suspicions. Look beyond them.

- **1:** Does the hybrid hold if either half fails, or if the attacker picks the
  public key or ciphertext? Is everything both sides must agree on bound into the
  handshake? Can an invite be used twice, or after it expires, with several
  connections at once? Is 6 digits enough given how the code is built and when it is
  compared, and can either phone end up paired without both users agreeing? What does a crafted invite make the
  joiner connect to or join?
- **2:** Can a replayed first message have any lasting effect? Can nonces repeat
  around a rekey, or the two sides disagree on when it happens? What does each
  error leave behind, and is a `snow` handshake ever used again after one? How long can a stranger hold a slot or memory? What does an
  all-zero X25519 result do?
- **3:** Which inputs can panic, and what does a panic do across the boundary?
  Which copies of keys survive? Can objects be used after they are finished, or
  from two threads?
- **4:** Trace a hostile name, size, offset, hash and MIME type to the disk, the
  database, the screen and other apps. Can a file change between its check and
  its use? What limits many offers, and images that are huge once decoded?
- **5:** Is what is wrapped tied to its purpose? What happens on a damaged file,
  a lost Keystore key, an upgrade, or a crash half way? Does every query keep
  peers apart?
- **6:** Walk through races: two connections at once, unpairing while connected,
  pairing again, deleting mid-transfer, the process being killed. Can a stale
  connection still act for a peer that was unpaired?
- **7:** Which interfaces does each listener accept on? Can a spoofed advert do
  more than waste a connection? What links two windows? Does anything fall back
  to another network?
- **8:** What can another app send to the exported activity? What shows in
  recent apps, on the lock screen, in the clipboard and in logs? Is the camera
  frame ever stored?
- **9:** Are the CI actions, the Gradle wrapper and the dependencies pinned? What
  could a malicious pull request reach? Does the release build differ from what
  was tested?

## Severity

| Level | Meaning |
| --- | --- |
| **Critical** | Someone not paired reads or forges messages, steals keys, pairs without consent, or runs code |
| **High** | The same with a realistic extra condition, or a paired phone escapes its limits (G6, G8) |
| **Medium** | Privacy leaks, lasting denial of service, or a defence that doesn't work though another still holds |
| **Low** | Hardening, short denial of service, or documents that promise more than the code does |

## Stage 10: refute, then report

1. Take each finding and try to prove it **wrong**: look for a check elsewhere,
   an impossible precondition, or a wrong reading of a library. Drop or downgrade
   what doesn't survive, and say why.
2. Write `review-findings/report.md`: a short summary, the findings by severity
   (goal, attacker, code, effect, evidence, suggested fix), what was checked and
   found sound, what wasn't covered, and the questions a human cryptographer
   should look at first.
