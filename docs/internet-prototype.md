# Internet connections: the prototype

A trial of phase 2 (`design.md`, "Internet connectivity") on the
`internet-prototype` branch, made on 2026-12-24 to find out whether iroh works
in this app. It is not for release: it uses n0's public relays, and addresses are
copied by hand.

## How it works

- `core/crates/p2p-net` wraps iroh 1.7. It keeps its async runtime to itself:
  every call blocks, so UniFFI needs no async support. (A third-party project
  reports that iroh's own Kotlin package, which is async over JNA, hangs on
  Android. Blocking calls over JNA work.)
- `FramedConnection` runs over a `Link`: `TcpLink` as before, or an iroh stream
  (`Internet.kt`). The Noise session, acks, files and keep-alives are unchanged.
  iroh's ALPN is `pairline-internet-prototype-1`.
- A phone's internet address is its iroh endpoint ID, 64 hex digits, from a key
  derived from the identity's private key. It can't be linked to the public key.
  No relay URL is needed: the caller asks for the phone at all of n0's relays.
  Nothing is published to iroh's address lookup service.
- Android doesn't tell native code its DNS servers or network changes, and iroh
  panics if it asks through JNI without a context. Kotlin passes both in instead
  (`nameServers`), so there is no JNI.

## Trying it

1. On both phones: menu, This phone, turn on "Internet connections
   (prototype)". It is off again whenever the app restarts.
2. Copy one phone's address to the other, and enter it there in the chat's
   menu, "Connect by address".
3. This phone shows whether each connection is direct or relayed.

`HostPeer` can stand in for a phone with `-PhostPeerMode=internet`;
`:net:testDebugUnitTest --tests '*InternetTest*' -PinternetTest=1` runs two
sessions on one computer.

## What was seen

Between an emulator (API 37.1 or 26) and the PC it ran on:

- Online in about 3 s; a session in 0.12 to 0.14 s, opened from either side.
- Texts both ways; a 20 MB file at 4.9 MiB/s on a direct route, hash checked.
- Switching from Wi-Fi to mobile data kept the session (API 37.1).
- With all UDP but DNS blocked (API 26), everything went through the relay: a
  session took as long, but a 2 MB file took 44 s, about 45 KB/s. The public
  relays are rate-limited, which is probably why. When UDP came back, the
  session moved to a direct route within 4 s.
- Turning it off ended the connection at once.

**Not tried:** two different networks, so hole punching through real routers is
still unproven, and that is the main question. Nor real phones, battery use, a
long time in the background, or a release build.

## Costs

- The stripped arm64 release library grows from 0.9 to 11.1 MB, and an APK holds
  three of them. Look at iroh's features and `opt-level = "z"`.
- About 260 more crates, so more to audit and update. Two hold Mozilla's list of
  certificate authorities under CDLA-Permissive-2.0, allowed for them alone.
- The minimum Rust goes from 1.89 to 1.91.
- iroh sends keep-alives every 5 s, against Pairline's 30 s. The effect on the
  battery is unknown.

## Before it is a feature

- Swap internet addresses inside the encrypted session, so nobody copies them,
  and connect by itself, preferring the local network.
- Stay reachable while no peer is connected (`MessagingService`).
- Our own relays, as a setting; a setting for mobile data; the setting kept.
- Let only paired phones' endpoint IDs reach the Noise handshake.
- DNS that respects Android's Private DNS setting.
- `protocol.md`, `threat-model.md` and the security review.
