# Pairline design overview

This is a condensed copy of the design document. The protocol as built is in
[protocol.md](protocol.md); where they differ, `protocol.md` wins.

## Summary

A Kotlin + Jetpack Compose Android app around a small Rust protocol core.
Phones pair in person by scanning a QR code that carries the host's public key
and a one-time secret. After that they reconnect using the Noise Protocol
Framework.

- **Pairing:** QR scan → `Noise_XKpsk3`. Fallback: typed 6-digit code →
  SPAKE2 → `Noise_XXpsk3`.
- **Reconnecting:** DNS-SD discovery → `Noise_IKpsk2` (one round trip, mutual
  authentication, forward secrecy).
- **Core:** Rust (`snow`, `prost`), exposed to Kotlin through UniFFI. The core
  is sans-IO: Kotlin owns sockets, discovery and storage.
- **At rest:** Room on SQLCipher; the database key and identity key are
  wrapped by an Android Keystore AES-256-GCM key (StrongBox when available).
- **Platform:** minSdk 26 (Android 8), targetSdk 37 (Android 17, which needs
  the `ACCESS_LOCAL_NETWORK` runtime permission).

## Threat model

| Adversary | Defence |
| --- | --- |
| Passive LAN observer | Noise transport encryption (ChaCha20-Poly1305) |
| Active LAN attacker (spoofed mDNS, ARP poisoning) | Static keys pinned at pairing; handshakes fail on mismatch |
| Bystander photographing the QR | One-time secret, 2-minute TTL, single use, host Accept prompt with check code |
| Network tracker | Random service names; TXT tags rotate every 10 minutes |
| Thief with a locked phone | SQLCipher; keys wrapped by hardware-backed Keystore |
| Recorded traffic, later key theft | Fresh ephemeral keys per session (forward secrecy) |

Out of scope: a compromised or rooted OS, a malicious paired peer, traffic
analysis of sizes and timing.

## Architecture

Five layers, top to bottom:

1. **UI** — Compose screens (Pair, Chats, Files, Settings), ViewModels +
   StateFlow.
2. **Kotlin services** — Connections (TCP, outbox), Discovery (NSD, peer
   tags), Pairing UI (QR, camera), Repository (Room DAOs).
3. **UniFFI bindings** — bytes and events cross here.
4. **Rust core** — Noise (`snow`), pairing, wire format (framing, `prost`),
   key derivation (BLAKE2s, `zeroize`). No sockets.
5. **Android platform** — Keystore, SQLCipher, NsdManager, sockets bound to
   the Wi-Fi network.

## Phased roadmap

| Phase | Adds | Server | Cost at family scale |
| --- | --- | --- | --- |
| 1 | LAN-only pairing, messages and files | None | €0 |
| 2 | Internet connections via iroh (direct QUIC, relay fallback; Noise runs inside) | iroh relay on a VPS | about €5–20/month |
| 3 | Audio/video calls with WebRTC, signalled over Noise; LAN first, then STUN + TURN | Cloudflare TURN | 1,000 GB/month free |
| 4 (optional) | Offline delivery: mailbox, push wake-up, Olm Double Ratchet (`vodozemac`) | Cloudflare Worker + UnifiedPush/FCM | free tier at first |

## Android notes

- Ask only for permissions that exist on the running version.
- Listen and advertise only in the foreground; long transfers move to a
  foreground service.
- Client isolation on guest/office Wi-Fi blocks phone-to-phone traffic; the
  fallback is a `LocalOnlyHotspot` started by the host.
- Two build flavours: `play` (ML Kit QR scanning, FCM push) and `foss`
  (ZXing, UnifiedPush only, no Google libraries) for F-Droid.

## Licensing

MPL-2.0. Dependencies must be MIT, Apache-2.0, MPL-2.0 or similarly
permissive (enforced by `cargo deny`); AGPL/GPL-only libraries such as
`libsignal` are excluded.

## Known risks

- `snow` and `spake2` have no formal third-party audit: mitigate with test
  vectors, interop tests, fuzzing and an external review before release.
- No post-quantum protection in any phase yet.
- Vendor NSD bugs: the QR path carries addresses so pairing does not depend on
  discovery.
