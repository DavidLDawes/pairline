# Pairline protocol

Pairing is version 2 (`pairline-pair-v2`); sessions are version 1
(`pairline-session-v1`).

This is the wire protocol as implemented in `core/crates/p2p-core`. Any
change to bytes on the wire must update this file in the same pull request.

All handshakes use the Noise suite `25519_ChaChaPoly_BLAKE2s`.

## Identities

- Each install generates one long-term X25519 key pair (the Noise static key
  `s`) on first launch.
- **Device ID** = first 16 bytes of `BLAKE2s-256(static public key)`.
- `derive(key, label)` = keyed `BLAKE2s-256` (MAC mode) with `key` as the key
  and `label` as the message.

## Framing

A TCP stream carries frames: `u16 length (big-endian) || payload`. A payload
is exactly one Noise message, at most 65,535 bytes.

## Pairing (QR path)

The **host** shows a QR code; the **joiner** scans it.

### Invite (QR payload)

```
pairline://pair?v=1&a=<addrs>&p=<port>&s=<host static>&k=<secret>&n=<name>
```

| Field | Meaning |
| --- | --- |
| `v` | Invite version, `1` |
| `a` | Comma-separated IPv4/IPv6 literals of the host |
| `p` | Host TCP port |
| `s` | Host static public key, base64url (no padding) |
| `k` | One-time 32-byte secret, base64url (no padding) |
| `n` | Host display name, UTF-8 then base64url (no padding) |

Unknown fields are ignored. The secret is valid for one handshake attempt,
which must finish (message 3 read by the host) within 120 seconds of the
invite being created; any failure burns it.

### Handshake

`Noise_XKpsk3_25519_ChaChaPoly_BLAKE2s`, prologue `pairline-pair-v2`, PSK =
`k`. The joiner is the initiator and uses the host static key from the invite.

```
joiner -> host : e, es              payload: empty
host -> joiner : e, ee              payload: host Hello
joiner -> host : s, se, psk         payload: joiner Hello
```

After the handshake, with `h` the final handshake hash, `check_code` = first
4 bytes of `derive(h, "check-code")` as a big-endian `u32`, modulo 1,000,000,
shown as 6 digits.

Both screens show the peer's name and the check code.

### Decision

Both sides switch to Noise transport mode. When the host's user taps Accept
or Decline, the host sends one transport message, then closes:

- Accept: `Envelope { pair_decision: { accepted: true, pair_secret } }`, where
  `pair_secret` is 32 fresh random bytes from the host.
- Decline: `Envelope { pair_decision: { accepted: false } }`, with no secret.

The joiner stores the peer only on `accepted = true` with a 32-byte
`pair_secret`; any other message is an error. (A wrong secret fails only at
the host, so the joiner cannot otherwise tell.)

Version 1 derived `pair_secret` from the handshake hash. Noise doesn't
promise that the hash is secret, so version 2 has the host choose the secret
and send it encrypted.

Each side stores: peer static key, `pair_secret`, peer display name.

### Code path (fallback, not yet implemented)

A 6-digit code typed by the joiner drives SPAKE2 (Ed25519 group, device IDs
as identities); its output becomes the PSK for
`Noise_XXpsk3_25519_ChaChaPoly_BLAKE2s`. Specified in the design document;
to be added here when implemented.

## Sessions (paired peers)

`Noise_IKpsk2_25519_ChaChaPoly_BLAKE2s`, prologue `pairline-session-v1`, PSK =
`pair_secret`.

```
initiator -> responder : e, es, s, ss       payload: initiator Hello
responder -> initiator : e, ee, se, psk     payload: responder Hello
```

The responder reads message 1, looks up the initiator's static key in its
paired-peer table, and only then sets the PSK. Unknown keys get no reply.

Message 1 can be replayed. A responder treats the peer as connected only
after the first valid transport message, and does not drop an existing
session for that peer before then. So the initiator sends a `Ping` as soon as
it has read message 2.

Discovery (DNS-SD service `_pairline._tcp`, rotating TXT tags) is specified
in the design document and not yet implemented here.

## Transport

Each transport message decrypts to exactly one protobuf `Envelope`
(`proto/envelope.proto`), at most 65,519 bytes encoded.

**Keep-alive:** each side sends a `Ping` every 30 seconds and answers each
`Ping` with a `Pong` carrying the same nonce. After three pings in a row with
nothing received, it closes the connection. A phone that is killed or loses its
network may never close its end.

**Rekeying:** after 2^20 messages or 2^30 plaintext bytes in one direction,
the sender sends `Envelope { rekey: {} }` and then rotates its outgoing key
(Noise `Rekey()`); the receiver rotates its incoming key right after reading
that envelope.

## Versioning

`Hello.protocol_version` is `1`. New protobuf fields must be optional. A
breaking change bumps the affected prologue string (`-v2`, `-v3`, ...), so
mismatched builds fail cleanly at the handshake.

History: pairing v2 moved `pair_secret` from a handshake-hash derivation into
the host's `PairDecision`.
