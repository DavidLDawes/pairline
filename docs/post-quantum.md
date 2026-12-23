# Post-quantum key exchange

**Status:** accepted by David on 2026-12-20. Built in the Rust core for pairing
and sessions; [protocol.md](protocol.md) has the wire format. This document
records why, and what is still open.

## Decision

1. **ML-KEM-1024 runs alongside X25519 in pairing and sessions**, so an attacker
   has to break both.
2. **Its secret is mixed into the pre-shared key (PSK)** that both handshakes
   already use. This works with today's `snow` release and can't make a session
   weaker than it was.
3. **Existing pairings keep working.** Both phones need the new version, but
   nobody has to pair again. Checked between two emulators.
4. **The 6-digit code fallback is dropped**, and a QR code has replaced
   the text invite.
5. **The official Noise ML-KEM patterns come later**, once their specification
   is final and `snow` supports them.

## Why now

The original plan was to decide before beta, with quantum computers as the
threat. In December 2026 a second threat appeared: faster attacks on elliptic
curves such as X25519 that need no quantum computer.

- The NSA called for an immediate move to post-quantum cryptography on
  2 December. The accompanying joint statement cited undisclosed discoveries by
  AI companies, but said they "do not present an immediate and widespread
  threat" (as quoted by [Symbolic Software][symbolic]; the NSA page could not be
  opened to check).
- Germany's [BSI][bsi] said on 18 December that elliptic curves are the current
  focus of AI-assisted cryptanalysis. It advises moving to quantum-safe
  cryptography quickly, and replacing 256-bit curves where that isn't possible
  yet. It also says the results aren't validated and the attacks aren't
  practical in their present form.
- [WireGuard's author][wireguard] and [`snow`'s maintainer][snow223] both point
  to the PSK as the protection available today.
- [Tailscale][tailscale] 1.106 adds ML-KEM-768 to its handshake by default.

**No practical break of X25519 is public.** But traffic recorded today can be
decrypted whenever one arrives, and Pairline has no users to migrate yet, so
this is the cheapest time to change the protocol.

ML-KEM is newer and its maths is being studied hard too. Symbolic Software
reports that the UK's NCSC reviewed a recent theoretical advance and reaffirmed
ML-KEM. That uncertainty is why X25519 stays in: the hybrid holds if either one
does.

## What it protects

Both handshakes already included a 32-byte secret that X25519 doesn't protect:
the invite secret `k` for pairing, and the `pair_secret` for sessions. That
gave more protection than a plain X25519 protocol. The symmetric parts
(ChaCha20-Poly1305, BLAKE2s, AES-256) aren't affected.

If X25519 were broken:

| Situation | Before | Now |
| --- | --- | --- |
| Traffic recorded, QR code never seen by others | Messages safe | Safe |
| Invite leaks (photo, or text sent through another app) | Pairing and every later session readable | Recordings stay safe |
| `pair_secret` stolen from a phone later | All recorded sessions readable | Recordings stay safe |
| Attacker holds the `pair_secret` and connects live | Can impersonate either phone | Same: not fixed here |
| Attacker also knows the listening phone's public key (it is in the invite) | Device names and identity keys readable | Same: not fixed here |
| Calls (phase 3) | Recorded calls readable, unless WebRTC uses ML-KEM | Not decided yet |
| Mailbox messages (phase 4) | Readable: Olm uses only X25519 | Not decided yet |

## Options

| Option | Works today | Re-pair? | Assessment |
| --- | --- | --- | --- |
| **A. Mix ML-KEM into the PSK** | Yes, `snow` 0.10.3 as is | No | **Chosen.** Our own combination, so it needs review |
| **B. Official patterns** ([draft `NoiseMLKEM`][noisemlkem]) | No: still a draft, not in `snow` | Not in person: paired phones can swap new keys over a session | Best long term, and also covers identity keys |
| **C. The older `hfs` extension** | Only with Kyber1024, which predates the ML-KEM standard | No | Avoid: `snow` has [removed it][snow226] for 0.11 |
| **D. Swap keys inside a session, use them in the next one** | Yes | No | The first session stays exposed, and both phones must keep state in step |
| **E. Do nothing yet** | – | – | Leaves the leaked-invite and stolen-secret cases open |

Two points about option B:

- `snow`'s maintainer wants to ship it as soon as possible, in 0.11, but there is
  no date.
- It removes the `ss` step that our `IK` handshake uses and gives each phone a
  long-term ML-KEM key. For pairing, that key (1,568 bytes) would have to be in
  the QR code or be sent and checked another way. In the QR code it would leave
  almost no room and be hard to scan.

## Design (option A)

Each handshake makes a fresh ML-KEM key pair and discards it afterwards. The PSK
then becomes:

```
psk = BLAKE2s-256-keyed(old_psk, label || kem_secret || kem_public_key || kem_ciphertext)
```

`old_psk` is `pair_secret` for sessions and `k` for pairing. `label` differs
between the two. An attacker needs both `old_psk` and `kem_secret` to work out
the result, and must still break X25519 to read anything.

**Sessions** (now `pairline-session-v3`, still `Noise_IKpsk2`):

```
initiator -> responder : Noise message 1, payload: ML-KEM public key + session number and proof + Hello
responder -> initiator : ML-KEM ciphertext || Noise message 2
```

The ciphertext goes in front of message 2 because the initiator needs it to work
out the PSK before it can read that message. Changing the ciphertext changes the
PSK, so the handshake fails.

**Pairing** (`pairline-pair-v3`, still `Noise_XKpsk3`; version 4 later added
32 bytes to messages 2 and 3 for the check code, see [protocol.md](protocol.md)):

```
joiner -> host : message 1, payload: ML-KEM public key
host -> joiner : message 2, payload: ML-KEM ciphertext + host Hello
joiner -> host : message 3, payload: joiner Hello      (PSK used here)
```

The QR code doesn't change.

**No fallback to the old version.** If phones retried without ML-KEM after a
failure, an attacker could force that by blocking the new handshake. A phone on
the old version fails cleanly until it is updated.

### Measured cost

Sizes with a 40-byte `Hello`. The core's tests check the ML-KEM-1024 formula:

| | Before | ML-KEM-768 | ML-KEM-1024 (chosen) |
| --- | --- | --- | --- |
| Session message 1 | 136 bytes | 1,320 | 1,704 |
| Session message 2, with ciphertext | 88 bytes | 1,176 | 1,656 |
| Pairing message 1 | 48 bytes | 1,232 | 1,616 |
| Pairing message 2 | 88 bytes | 1,176 | 1,656 |
| Pairing message 3 | 104 bytes | 104 | 104 |

In a prototype on a Windows PC, a full session handshake took under 1 ms for
both sides together, at either size. Speed on phones and the effect on app size
haven't been measured.

Session v3 has since added 40 bytes to session message 1, for the session number
and its proof.

### Key size: ML-KEM-1024

ML-KEM-768 is the common choice for the web, where handshake size matters more.
Here the difference is under 1 KB per connection over Wi-Fi. ML-KEM-1024 gives
more margin if attacks improve, and it is the size the NSA specifies for its own
systems. Both are far below our 65,535-byte frame limit.

### Library: `ml-kem` (RustCrypto)

| | [`ml-kem`][mlkem] 0.3.8 | [`libcrux-ml-kem`][libcrux] 0.0.13 |
| --- | --- | --- |
| Licence | Apache-2.0 or MIT | Apache-2.0 |
| Assurance | Its README says it has never been audited | Formally verified core |
| Track record | Widely used, same family as our `blake2` | A 2025 [bug][libcruxbug] in a supporting crate gave wrong results on some ARM devices; fixed |
| Minimum Rust | 1.89 (0.3.7 supports 1.87) | 1.88 |

Either would have done. `ml-kem` is the simpler fit, and the hybrid means a flaw
in it can't make things worse than before. It raised our minimum Rust version
from 1.88 to 1.89. Our key derivation gives the same results as OpenSSL's ML-KEM
and Python's BLAKE2s; the test vector is in `protocol.md`.

## Later phases

- **6-digit code fallback:** dropped. SPAKE2 relies on the same maths as X25519.
  If that is broken, one recording is enough to find the code and then the
  `pair_secret`, for good. A replacement would need a full-length secret.
- **Internet connections (phase 2):** the hybrid session runs inside iroh, so it
  is covered.
- **Calls (phase 3):** require DTLS 1.3 with X25519MLKEM768. Upstream `libwebrtc`
  reportedly has it switched off by default, while one Android build
  [turns it on][webrtc]. Check this when choosing the library.
- **Mailbox (phase 4):** `vodozemac` has no post-quantum mode. Matrix is
  [discussing one][matrix]. Otherwise, add a layer of our own around Olm, or
  choose another library.

## Not covered

- **Names and identity keys.** Both handshakes send some data before the PSK
  comes in: in sessions, the connecting phone's name and identity key; in
  pairing, the host's name and the joiner's identity key. Only X25519 protects
  those. Reading them also takes the listening phone's public key, which is
  never sent unencrypted but is in the invite.
- **Impersonation with a stolen `pair_secret`.** If X25519 is also broken,
  someone holding it can pose as either phone. Option B's long-term ML-KEM keys
  would make that harder, but whoever can copy the `pair_secret` from a phone can
  probably copy those too.
- **Review.** Option A is a small combination of standard parts, but it is still
  our own. It should be part of the security review planned before beta.

## Still to do

1. Check speed, app size and pairing on a real phone.
2. Review option B when `snow` 0.11 is released.
3. Decide how to protect calls and mailbox messages before building them.

[symbolic]: https://symbolic.software/blog/2026-12-02-post-quantum-transition/
[bsi]: https://www.bsi.bund.de/DE/Service-Navi/Presse/Alle-Meldungen-News/Meldungen/2026/KI-Modelle_Kryptografie_261215.html
[wireguard]: https://lists.zx2c4.com/pipermail/wireguard/2026-December/009817.html
[snow223]: https://github.com/mcginty/snow/issues/223
[snow226]: https://github.com/mcginty/snow/pull/226
[tailscale]: https://tailscale.com/blog/pqc-key-exchange
[noisemlkem]: https://github.com/noiseprotocol/noise_update/blob/main/NoiseMLKEM.md
[mlkem]: https://docs.rs/ml-kem
[libcrux]: https://docs.rs/libcrux-ml-kem
[libcruxbug]: https://osv.dev/vulnerability/GHSA-2cgv-28vr-rv6j
[webrtc]: https://whatsnew.fyi/product/webrtc-sdk-android/releases/v150.7871.10
[matrix]: https://github.com/matrix-org/matrix-spec/issues/2491
