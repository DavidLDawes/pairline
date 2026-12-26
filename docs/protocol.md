# Pairline protocol

Pairing is version 4 (`pairline-pair-v4`); sessions are version 3
(`pairline-session-v3`).

This is the wire protocol as implemented in `core/crates/p2p-core`. Any
change to bytes on the wire must update this file in the same pull request.

All handshakes use the Noise suite `25519_ChaChaPoly_BLAKE2s`, with an
ML-KEM-1024 secret mixed into the PSK (see [Hybrid PSK](#hybrid-psk)).

## Identities

- Each install generates one long-term X25519 key pair (the Noise static key
  `s`) on first launch.
- **Device ID** = first 16 bytes of `BLAKE2s-256(static public key)`.
- `derive(key, label)` = keyed `BLAKE2s-256` (MAC mode) with `key` as the key
  and `label` as the message.

## Framing

A TCP stream carries frames: `u16 length (big-endian) || payload`. A payload
is exactly one Noise message (the session reply also carries an ML-KEM
ciphertext in front), at most 65,535 bytes.

## Hybrid PSK

Each handshake also runs one ML-KEM-1024 (FIPS 203) exchange. The Noise
initiator makes a fresh key pair and sends the public key; the responder
encapsulates to it and returns the ciphertext. Both then compute:

```
hybrid_psk(label, base) = keyed BLAKE2s-256, with key = base and
    message = label || shared secret (32) || public key (1568) || ciphertext (1568)
```

| Handshake | `label` (ASCII) | `base` |
| --- | --- | --- |
| Pairing | `pairline-pair-v4 psk` | `k` from the invite |
| Session | `pairline-session-v3 psk` | `pair_secret` |

- The responder rejects a public key of the wrong length or with coefficients
  that aren't reduced (the FIPS 203 check).
- A changed ciphertext gives a different PSK, so the Noise handshake fails.
- The key pair is used for one handshake and then wiped.
- There is no fallback to a handshake without ML-KEM.

**Test vector:** with key generation seed `d || z` = bytes `00` to `3f`,
encapsulation randomness 32 bytes of `07`, and `base` 32 bytes of `05`:

```
pairing: 4b4c24ea2193b955895b3e1c2cc0df6b6741a0d1554a4a343d1b24e21bc69112
session: 3d82cdfd5f8cb15617e45b6236389ea29daf2ceb11a3f11fef6ad29764dd1dfd
```

## Pairing (QR path)

The **host** shows a QR code; the **joiner** scans it.

### Invite (QR payload)

```
pairline://pair?v=1&a=<addrs>&p=<port>&s=<host static>&k=<secret>&n=<name>
               [&w=<ssid>&wk=<passphrase>&ws=<security>] [&sp=<session port>]
```

| Field | Meaning |
| --- | --- |
| `v` | Invite version, `1` |
| `a` | Comma-separated IPv4/IPv6 literals of the host, 1 to 8, all private (RFC 1918 or unique-local), link-local or loopback |
| `p` | Host TCP port |
| `s` | Host static public key, base64url (no padding) |
| `k` | One-time 32-byte secret, base64url (no padding) |
| `n` | Host display name, UTF-8 then base64url (no padding) |
| `w` | Optional: name of the host's Wi-Fi hotspot, 1–32 bytes of UTF-8, then base64url |
| `wk` | With `w`: its passphrase, UTF-8 then base64url; empty for `ws=open` |
| `ws` | With `w`: `wpa2` (8–63 ASCII characters; also WPA2/WPA3 transition mode), `wpa3` (1–128 bytes) or `open` |
| `sp` | Optional: TCP port of the host's session listener |

Unknown fields are ignored, so a build without hotspot support tries the
addresses in `a` and fails to connect. With `w`, the joiner joins that network
before connecting, and `a` holds the host's addresses on it. `sp` lets the
joiner open a session at those addresses once paired, without discovery. The
hotspot adds no trust: anyone on it still needs `k` to pair and a
`pair_secret` for a session.

The secret is valid for one handshake attempt,
which must finish (message 3 read by the host) within 120 seconds of the
invite being created; any failure burns it. The host counts time spent asleep,
and stops answering when the code leaves its screen.

An invite with a malformed or public address is rejected as a whole, so a
crafted code can't point a phone at the internet or make it look up a name.

### Handshake

`Noise_XKpsk3_25519_ChaChaPoly_BLAKE2s`, prologue `pairline-pair-v4`, PSK =
`hybrid_psk("pairline-pair-v4 psk", k)`. The joiner is the initiator and uses
the host static key from the invite.

```
joiner -> host : e, es              payload: ML-KEM public key
host -> joiner : e, ee              payload: ML-KEM ciphertext || commitment || host Hello
joiner -> host : s, se, psk         payload: joiner nonce || joiner Hello
```

Both sides then switch to Noise transport mode, and the host at once sends
`Envelope { pair_reveal: { nonce } }` with its own nonce.

### Check code

The code shows a user that nobody sits between the phones, which could happen
if the joiner scanned a swapped QR code. Each side has a fresh random 32-byte
nonce:

- `commitment` = `BLAKE2s-256("pairline-pair-v4 commitment" || host nonce)`.
- The joiner checks the revealed nonce against the commitment and stops if it
  differs, before showing anything.
- `check_code` = first 4 bytes of `derive(h, "pairline-pair-v4 check-code" ||
  host nonce || joiner nonce)` as a big-endian `u32`, modulo 1,000,000, shown
  as 6 digits, with `h` the final handshake hash.

Six digits are few enough to search. The host is bound to its nonce before it
sees the joiner's, and the joiner sends its own before it sees the host's, so
neither side, nor anyone posing as one, can pick values that give a wanted
code. Someone in the middle has one chance in a million per attempt.

**Test vector:** with `h` 32 bytes of `01`, the host nonce 32 bytes of `02` and
the joiner nonce 32 bytes of `03`:

```
commitment: cf031b7a0cb8dd2aac2acf36dcdf55e64a14bed1b00769d82f8808d952cdb8ea
check_code: 019735
```

Both screens show the peer's name and the check code, and both users are asked.

### Decision

The joiner sends `Envelope { pair_confirm: { codes_match } }` once its user has
compared the codes. After `false` both sides stop and store nothing.

The host sends one transport message, then closes. It accepts only when its own
user has accepted *and* the joiner confirmed; it may decline at any time.

- Accept: `Envelope { pair_decision: { accepted: true, pair_secret } }`, where
  `pair_secret` is 32 fresh random bytes from the host.
- Decline: `Envelope { pair_decision: { accepted: false } }`, with no secret.

The joiner stores the peer only if its user confirmed the code and the host then
sent `accepted = true` with a 32-byte `pair_secret`; any other message is an
error, and so is an acceptance before the confirmation. (A wrong secret fails only at
the host, so the joiner cannot otherwise tell.)

The joiner sends nothing after `pair_confirm`, so the host reads the connection
while its user decides: if it ends, the joiner has given up (its user
cancelled, it timed out or it lost the network). The host then stops
without storing anything or sending a decision. The host stores an accepted
peer before sending the decision; if the connection ends before the decision
can be sent, the host removes what it stored. Nothing tells the host that the
joiner stored the peer, so a joiner that fails after reading the decision
leaves the host alone paired; pairing again replaces it.

With someone in the middle, each side's answer goes to them, so one user's No
may never reach the other phone. Each phone is protected by its own user
comparing the codes, and a user who says No is told to unpair the other phone
if it says it is paired.

Version 1 derived `pair_secret` from the handshake hash. Noise doesn't
promise that the hash is secret, so version 2 has the host choose the secret
and send it encrypted.

Each side stores: peer static key, `pair_secret`, peer display name.

## Sessions (paired peers)

`Noise_IKpsk2_25519_ChaChaPoly_BLAKE2s`, prologue `pairline-session-v3`, PSK =
`hybrid_psk("pairline-session-v3 psk", pair_secret)`.

```
initiator -> responder : e, es, s, ss       payload: ML-KEM public key || number || proof
                                             || initiator Hello
responder -> initiator : ML-KEM ciphertext, followed in the same frame by
                         e, ee, se, psk     payload: responder Hello
```

The ciphertext is outside the Noise message because the initiator needs it to
compute the PSK before it can read that message.

`number` is the session number, a `u64` (big-endian) from 1 to 2^63 - 1, and

```
proof = derive(pair_secret, "pairline-session-v3 start" || initiator's static public key (32)
                            || number (8) || ML-KEM public key (1568))
```

The responder reads message 1 and looks up the initiator's static key in its
paired-peer table. It sends nothing and closes the connection if

- the key is unknown,
- the proof is wrong (compared in constant time), or
- the number isn't higher than the highest it has accepted from this peer.

It closes a refused connection at a multiple of 500 ms after message 1 arrived,
because a message meant for another phone fails sooner than one meant for this
phone, and the time would otherwise show which it was.

Otherwise it stores the number, in the same step as the comparison, then sets
the PSK and replies. Without this, anyone who had recorded a message 1 could
send it again, and the reply would show which phone this is and that it is
still paired with the one recorded.

The initiator keeps its own count for each peer. It raises and stores it before
every attempt, so numbers can be skipped but not used twice. Pairing again
starts both counts from 0; the proof makes messages from the earlier pairing
useless. If a phone loses its latest count (a power cut, for instance), its
attempts are refused until the count has caught up.

Message 1 can still be held back and delivered later by someone else, once. So
a responder treats the peer as connected only after the first valid transport
message, and does not drop an existing session for that peer before then. The
initiator sends a `Ping` as soon as it has read message 2.

**Test vector:** with `pair_secret` = 32 bytes `05`, static public key = 32
bytes `01`, number 258 and ML-KEM public key = 1568 bytes `02`, `proof` is
`0e381688a794a2141c315e149eb6e9d599688602f07ac517e5f2aacc88c680d1`.

## Discovery

Paired phones find each other on the local network with DNS-SD (mDNS). Each
phone registers service type `_pairline._tcp` on its session port, under an
instance name `pairline-<8 random lowercase hex digits>`.

The TXT record holds:

| Key | Value |
| --- | --- |
| `v` | `1` |
| `t`, `t2`, … `t5` | Tags in lowercase hex, 16 digits each, concatenated; at most 15 per key |

There is one tag per paired peer, so at most 75 peers get a tag (the oldest
pairings first). For the peer that shares `pair_secret` with the sender:

```
window = floor(unix_seconds / 600)
tag    = first 8 bytes of BLAKE2s-256(key = pair_secret,
             "discovery" || device_id(sender) || window as big-endian u64)
```

`device_id` is the first 16 bytes of BLAKE2s-256 of the sender's static public
key. Because the sender is in the input, the two phones of a pair publish
different tags.

A phone re-registers under a new name with new tags at the start of every
window and whenever its list of peers changes. A receiver ignores adverts whose
`v` isn't `1` and skips any `t` value that isn't whole lowercase hex tags. It
accepts a peer's tags for the previous, current and next window, so clocks may
differ by up to 10 minutes.

On a match, the phone with the lower device ID (compared as unsigned bytes)
connects at once, trying IPv4 addresses first and then IPv6 ones that aren't
link-local. The other phone waits 5 seconds and connects only if no session
has started, because mDNS sometimes works in one direction only. Failed
attempts are retried after 2, 4, 8, … seconds, at most 60, while the advert is
still seen. If both phones connect at once, both keep the connection the
lower-ID phone opened.

## Transport

Each transport message decrypts to exactly one protobuf `Envelope`
(`proto/envelope.proto`), at most 65,519 bytes encoded.

**Limits:** `Text.message_id` and every entry of `Ack.message_ids` are exactly
16 bytes (a UUIDv7), and one `Ack` holds at most 64 of them. A receiver treats
anything else as malformed and closes the session. "Closing on purpose" and
"Files" give the other limits.

**Keep-alive:** each side sends a `Ping` every 30 seconds and answers each
`Ping` with a `Pong` carrying the same nonce. After three pings in a row with
nothing received, it closes the connection, even while its own sending is
blocked. It also closes when one message can't be sent for that long, because
the other side has stopped reading. A phone that is killed or loses its network
may never close its end.

**Acknowledging texts:** a receiver sends `Ack` for a text only once it is
stored. One that can't store it, because the phone is nearly full, sends
nothing; the sender sends the text again on the next session. A receiver may
also slow down reading from a peer that sends far more than people write.

**Preferences:** each side sends `Preferences { refuses_files }` at the start
of every session and whenever its user changes the setting. While
`refuses_files` is true it rejects every `FileOffer`, so the other side stops
its user from sending files. A side that has never received one assumes files
are welcome.

**Rekeying:** after 2^20 messages or 2^30 plaintext bytes in one direction,
the sender sends `Envelope { rekey: {} }` and then rotates its outgoing key
(Noise `Rekey()`); the receiver rotates its incoming key right after reading
that envelope.

**Closing on purpose:** a side that ends a session for a reason the other's
user should know sends `Close { reason }` (at most 255 bytes of UTF-8; longer
is malformed), shuts down its sending direction, and waits up to a second for
the other side to close before closing too. The receiver closes as soon as it
reads `Close` (or `Unpair`). Closing straight after sending, with the other
side's messages still unread, makes TCP reset the connection, and a reset can
discard the `Close` before the other side reads it. The one reason so far is
`disconnected`: its user tapped Disconnect. It won't reconnect, and answers
the other phone's connections with the same `Close`, until it stops seeing that
phone on the network or its user connects. A receiver of `disconnected` stops
trying to connect on its own until the same happens on its side.

**Unpair:** a side whose user deletes the pairing sends `Unpair {}` and closes
the same way.
It has already forgotten the peer, so later connections from it fail as from an
unknown phone. The receiver wipes its copy of the pair secret and stops
advertising for that peer, but keeps the chat; pairing again (a new QR
pairing) restores it. A phone that unpairs while not connected tells no one:
the other phone simply can't connect any more.

## Files

A file moves as an offer, then chunks, over an ordinary session. Every file
message names the file by `offer_id`: 16 bytes, a UUIDv7 picked by the
sender, which is also the file's message ID. A receiver that gets a file
message outside these limits treats it as malformed and closes the session:

| Field | Limit |
|---|---|
| `offer_id` | exactly 16 bytes |
| `FileOffer.blake3_hash` | exactly 32 bytes: BLAKE3-256 of the whole file |
| `FileOffer.name` | 1 to 255 bytes of UTF-8 |
| `FileOffer.mime_type` | at most 255 bytes |
| `FileReject.reason` | at most 255 bytes of UTF-8 |
| `FileChunk.data` | 1 to 61,440 bytes (60 KiB), and `offset + len` fits in a `u64` |

`FileOffer.sent_at_ms` is the sender's clock, as in `Text`.

```
sender                                    receiver
FileOffer  ------------------------------>  stores the offer (once per ID)
           <------------------------------  FileAccept { resume_offset }
FileChunk { offset = resume_offset } ---->
FileChunk { offset + len } -------------->  appends each chunk in order
...
FileDone   ------------------------------>  checks length and hash, stores the file
           <------------------------------  Ack { message_ids: [offer_id] }
```

- **Resuming.** `resume_offset` is how many bytes the receiver already holds.
  The sender sends chunks from there, in order, then `FileDone`. A sender
  offers every file not yet acknowledged on each new session, as it resends
  texts, so a transfer cut short continues from where it stopped.
- **Out of order.** A chunk whose `offset` isn't the number of bytes held is
  ignored. If `FileDone` arrives with bytes missing, the receiver sends
  another `FileAccept` with what it holds.
- **Done.** The receiver checks the length and the BLAKE3 hash, stores the
  file, and only then acknowledges `offer_id` with an `Ack`, like a text. An
  offer for a file it already holds is acknowledged straight away. Checking a
  big file takes a while, so the receiver goes on reading and answering
  meanwhile.
- **Waiting for the user.** A receiver may leave an offer unanswered while
  its user decides (files from that peer aren't auto-accepted). Nothing is
  sent until then. If the session ends first, the sender offers the file
  again on the next one, and the receiver answers from what its user chose.
- **Refusing.** `FileReject` from the receiver carries a reason for the
  sender's user: not enough space, a damaged file (wrong hash, or more bytes
  than offered), a different file offered under an ID already used,
  `declined` when the receiving user said no, or `deleted on the other phone`
  when that user deleted it. The sender stops offering that file. A receiver
  discards a damaged file. A declined or deleted file is refused again if
  offered again. `the other phone has file transfers turned off` goes with
  `refuses_files`: also for files on their way or awaiting an answer when the
  user turns them off, whose bytes the receiver then deletes. Too many offers
  awaiting an answer (more than 50 from one phone) is a reason too. Those files
  can be offered again later. A file already acknowledged keeps its state, whatever
  arrives about it later.
- **Withdrawing.** The sender sends `FileReject` for its own offer when its
  user deletes the file before it is acknowledged, with the same reason. The
  receiver stops waiting for it and discards what arrived; one it holds whole
  already is kept. Each side knows which way the file goes from the
  `offer_id`, which only one of them offered. A sender that isn't connected
  sends it at the start of the next session, once, with no answer expected.
- **Stopping.** A sender stops between chunks, never inside one, and doesn't
  send `FileDone` for a file it stopped. The receiver ignores chunks still
  arriving for a file it no longer receives.
- **Names.** The name is for display. A receiver never uses it as a path as
  given: it removes path separators, control and formatting characters (such
  as right-to-left overrides) and leading dots first. If an offer is repeated
  with another name, the first one stays.
- **Types.** `mime_type` is only a claim. The app opens a received file as what
  its name's extension stands for, which the user can see.

## Versioning

`Hello.protocol_version` is `1`. New protobuf fields must be optional. A
breaking change bumps the affected prologue string (`-v2`, `-v3`, ...), so
mismatched builds fail cleanly at the handshake.

History: pairing v2 moved `pair_secret` from a handshake-hash derivation into
the host's `PairDecision`. Pairing v3 and session v2 added ML-KEM-1024 to the
PSK. Pairing v4 added the nonces, the commitment, `PairReveal` and
`PairConfirm`; before it, the check code came from the handshake hash alone and
only the host's user was asked. Session v3 added the session number and its
proof; before it, a repeated message 1 was answered. Stored peers and pair secrets from pairing v2
on still work. File transfer
added `FileOffer.sent_at_ms` and began using the file messages, without a
prologue change: an older build ignores file messages, so a file offered to
it stays waiting. `Close` reasons and `Unpair` came into use the same way: an
older build treats any `Close` as a plain close and ignores `Unpair`.
`Preferences` likewise: an older build ignores it, and just has its offers
rejected.
