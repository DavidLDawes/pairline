# Threat model

What Pairline must protect, from whom, and what it doesn't promise. It covers
phase 1 (phones on the same network, no servers) and is written for reviewers.
[design.md](design.md) has the reasons and [protocol.md](protocol.md) the wire
format. Everything here is a goal to test, not a result: nothing has had an
independent review.

## What is worth protecting

| Asset | Where it is |
| --- | --- |
| Texts and files, on the network | Noise sessions over TCP |
| Texts, names, file details, at rest | SQLCipher database |
| File contents, at rest | App-private storage under `filesDir/files`, on Android's file encryption only |
| Identity private key (X25519, one per install) | Wrapped by a Keystore AES-GCM key; in memory during handshakes |
| `pair_secret` (32 bytes, one per pairing) | In the database; in memory for handshakes and discovery tags |
| Database key | Wrapped by the same Keystore key; in memory while the database is open |
| Invite: one-time secret `k`, and any hotspot password | In the QR code on screen; in memory on both phones |
| Who is paired with whom, and who is nearby | Database; hinted at by discovery adverts |

## Who might attack

| Attacker | Can |
| --- | --- |
| **A1 Network listener** | Record all traffic on the Wi-Fi or hotspot, and keep it for years |
| **A2 Network attacker** | Also change, drop, replay and inject traffic, spoof mDNS and ARP, and connect to any open port |
| **A3 Bystander at pairing** | See or photograph the QR code, and race to use it |
| **A4 Malicious code or hotspot** | Get someone to scan a crafted `pairline://` QR code, or join a network the attacker runs |
| **A5 Tracker** | Log discovery adverts over time and in several places |
| **A6 Thief** | Hold the phone while locked, or copy its app storage |
| **A7 Other app on the phone** | Send intents, open localhost connections, and read shared storage and the clipboard, with no special privileges |
| **A8 Malicious paired phone** | Send anything at all inside a valid session |
| **A9 Later key theft** | Hold traffic recorded earlier, then get a phone's keys |
| **A10 Supply chain** | Tamper with a dependency or a build step |

## What must hold

Findings should name the goal they break.

| | Goal | Against |
| --- | --- | --- |
| **G1** | Only the two paired phones can read or change what they send | A1, A2 |
| **G2** | A phone can't be impersonated without its private key and the `pair_secret` | A2, A8 |
| **G3** | Pairing succeeds only with a phone that has the invite, is within its time and single use, and that this phone's user accepted. The two check codes differ if someone is in the middle, except by a one in a million chance they can't improve | A2, A3 |
| **G4** | Recorded sessions stay secret if long-term keys are stolen later, and if X25519 alone or ML-KEM alone is broken | A1, A9 |
| **G5** | Replayed, reordered or cut-off traffic never shows as a new message, drops a good session, or marks something delivered that wasn't stored | A2 |
| **G6** | No input from the network, a QR code or a paired phone runs code, reads or writes files outside its place, corrupts the database, or leaves the app unable to start | A2, A4, A8 |
| **G7** | A stranger can't exhaust memory, storage, battery or connection slots for long. A paired phone can't fill storage beyond what the user agreed to | A2, A8 |
| **G8** | A paired phone can't act as another paired phone, or reach another chat's texts and files | A8 |
| **G9** | Someone who isn't paired can't link a phone's adverts across time windows by their contents, or tell from them who is paired with whom. Copying them is a known limit, below | A5 |
| **G10** | Copied app storage is useless without the phone's Keystore; backups and device transfers hold nothing | A6 |
| **G11** | On a phone set to hide sensitive content, the lock screen shows no names or contents. Logs never hold contents, keys, invites or passwords | A6, A7 |
| **G12** | Other apps get only the single files the user opens or saves, and can't start pairing, sending or accepting | A7 |
| **G13** | Traffic goes only over Wi-Fi, Ethernet or the hotspot, never mobile data. Nothing is sent to a third party | A1 |
| **G14** | Keys are wiped after use as far as the language allows, and never put in Kotlin `String`s. The invite is the exception: it is text by nature | A9 |
| **G15** | Dependencies are pinned and checked, and release builds have no debug code or leaked secrets | A10 |

G7, G8 and G12 go further than [design.md](design.md), which puts a malicious
paired phone out of scope. It can always leak what it was sent, but it
shouldn't be able to harm the phone it is paired with.

## Known limits, accepted

These need no finding unless they are worse than described.

- A rooted or compromised phone, or someone holding it unlocked. There is no
  app lock yet.
- Sizes, timing, addresses and the mDNS host name are visible on the network.
  The number of tags hints at how many phones are paired.
- Someone who copies a phone's adverts and repeats them before they expire
  (at most 20 minutes) makes the phones paired with it connect to the copier.
  They can't get in, but the attempts show which phones nearby are paired with
  the one copied. Tying the adverts to an address wouldn't prevent it, since
  someone on the network can take over an address too.
- A session's first message that was held back, and so never arrived, gets one
  reply when someone else delivers it later. They can't get in, but the reply
  shows which phone that is. Repeated messages get none.
- With someone in the middle of a pairing, one user's No may never reach the
  other phone. A user who accepts without comparing the codes can be paired with
  whoever is in the middle. The user who said No is told what to do about it.
- Anyone on the network can use up an invite by sending a bad first message,
  or block connections. Trying again costs a new code.
- Names and identity keys sent before the PSK are protected by X25519 only, and
  the first session message isn't forward secret. [post-quantum.md](post-quantum.md)
  has the cases.
- Someone with both a phone's private key and a `pair_secret` can pose as it.
- The way ML-KEM is mixed into the PSK is Pairline's own, and so is the
  commitment behind the check code. They are **in scope** and among the main
  things to check.
- `snow` has had one audit, by [Trail of Bits](https://github.com/trailofbits/publications/blob/bf5f47b1b4a53560e36b81655142329751230883/reviews/2024-03-agilebits-snow-securityreview.pdf)
  in January 2024: 10 findings (one medium, one low), 8 of them fixed. Of the
  other two, one doesn't affect the patterns used here and one is the next
  point. The audit predates 0.10, which Pairline uses. Three later
  [advisories](https://github.com/mcginty/snow/security/advisories) are fixed in
  0.10.3, the version locked here. `ml-kem` has had no audit. How Pairline uses
  both is in scope; auditing them isn't.
- `snow` 0.10.3 doesn't wipe the keys it holds (the audit's TOB-SNOW-8), so
  copies of the identity key, handshake keys and session keys can stay in memory
  after use. G14 covers only Pairline's own copies.
- File contents rely on Android's file encryption, not SQLCipher.
- If the joiner fails after reading the host's decision, the host stays paired
  alone until they pair again.
- Android's Wi-Fi, Keystore, camera and file pickers are trusted.
