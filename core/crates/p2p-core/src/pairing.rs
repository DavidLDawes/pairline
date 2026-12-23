// SPDX-License-Identifier: MPL-2.0
//
//! First-time pairing from a QR invite.
//!
//! The host shows a QR code ([`PairingInvite`]) with its address, its static
//! public key and a one-time 32-byte secret. The joiner scans it and runs
//! `Noise_XKpsk3_25519_ChaChaPoly_BLAKE2s` as initiator:
//!
//! ```text
//!   joiner -> host : e, es                (msg 1, ML-KEM public key)
//!   host -> joiner : e, ee                (msg 2, ML-KEM ciphertext, host Hello)
//!   joiner -> host : s, se, psk           (msg 3, joiner Hello)
//! ```
//!
//! `XK` proves the host holds the key in the QR. The PSK mixes the QR's secret
//! with a fresh ML-KEM-1024 secret (see `hybrid`): the first proves the joiner
//! saw the QR, the second protects a recorded pairing if X25519 is ever broken
//! and the QR leaks. Both sides end with the peer's static key and a 6-digit check code
//! to show on both screens.
//!
//! The joiner cannot tell from the handshake alone whether the host accepted
//! it (a wrong secret only fails at the host). So both sides switch to a
//! transport [`Session`], and the host sends one `PairDecision` envelope once
//! its user taps Accept or Decline ([`seal_accept`], [`seal_decline`]). An
//! acceptance carries the `pair_secret`: 32 fresh random bytes that become the
//! PSK of every later session. The joiner stores the peer only when
//! [`open_decision`] returns that secret.

use std::time::{Duration, Instant};

use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD as B64};
use prost::Message;
use zeroize::{Zeroize, Zeroizing};

use crate::hybrid::{self, EphemeralKem, Purpose};
use crate::keys::{self, KEY_LEN, StaticKeypair};
use crate::proto::{Envelope, Hello, PairDecision, envelope::Body};
use crate::session::Session;
use crate::{Error, Result, SUITE};

/// Noise prologue for pairing; bump on breaking changes.
pub const PAIR_PROLOGUE: &[u8] = b"pairline-pair-v3";

/// How long an invite stays valid.
pub const INVITE_TTL: Duration = Duration::from_secs(120);

/// URI scheme of the QR payload.
pub const INVITE_SCHEME: &str = "pairline://pair?";

const MAX_NOISE_MSG: usize = 65_535;

pub(crate) fn pattern() -> Result<snow::params::NoiseParams> {
    format!("Noise_XKpsk3_{SUITE}").parse().map_err(Error::Noise)
}

/// What the host's QR code carries.
#[derive(Clone, PartialEq, Eq)]
pub struct PairingInvite {
    /// Invite format version.
    pub version: u8,
    /// Host addresses (IPv4 and/or IPv6 literals) to try.
    pub addrs: Vec<String>,
    /// TCP port the host is listening on.
    pub port: u16,
    /// Host static public key.
    pub host_static: [u8; KEY_LEN],
    /// One-time pairing secret, mixed into the Noise PSK.
    pub secret: Zeroizing<[u8; 32]>,
    /// Host display name, shown to the joiner before connecting.
    pub name: String,
    /// The Wi-Fi hotspot the host runs for this pairing, for networks that
    /// keep phones apart. The joiner joins it before connecting.
    pub hotspot: Option<Hotspot>,
    /// The port of the host's session listener, so the joiner can connect
    /// after pairing without discovery. Sent with a hotspot.
    pub session_port: Option<u16>,
}

/// A Wi-Fi network for the joiner to join: the host's local-only hotspot.
#[derive(Clone, PartialEq, Eq)]
pub struct Hotspot {
    /// Network name, 1 to 32 bytes.
    pub ssid: String,
    /// Empty for an open network.
    pub passphrase: Zeroizing<String>,
    pub security: HotspotSecurity,
}

/// Leaves out the passphrase.
impl std::fmt::Debug for Hotspot {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Hotspot")
            .field("ssid", &self.ssid)
            .field("security", &self.security)
            .finish_non_exhaustive()
    }
}

/// How a hotspot is secured, as the joiner must ask for it.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum HotspotSecurity {
    Open,
    /// WPA2-Personal, also used for WPA2/WPA3 transition mode.
    Wpa2,
    /// WPA3-Personal (SAE) only.
    Wpa3,
}

impl HotspotSecurity {
    fn code(self) -> &'static str {
        match self {
            Self::Open => "open",
            Self::Wpa2 => "wpa2",
            Self::Wpa3 => "wpa3",
        }
    }

    fn from_code(code: &str) -> Option<Self> {
        match code {
            "open" => Some(Self::Open),
            "wpa2" => Some(Self::Wpa2),
            "wpa3" => Some(Self::Wpa3),
            _ => None,
        }
    }
}

/// Longest WPA3 passphrase accepted. WPA2 allows 8 to 63 printable ASCII characters.
const MAX_PASSPHRASE: usize = 128;

impl Hotspot {
    fn check(&self) -> Result<()> {
        let bad = |s: &str| s.chars().any(char::is_control);
        if self.ssid.is_empty() || self.ssid.len() > 32 || bad(&self.ssid) {
            return Err(Error::InvalidInvite("w"));
        }
        let len = self.passphrase.len();
        let ok = match self.security {
            HotspotSecurity::Open => len == 0,
            HotspotSecurity::Wpa2 => (8..=63).contains(&len) && self.passphrase.is_ascii(),
            HotspotSecurity::Wpa3 => (1..=MAX_PASSPHRASE).contains(&len),
        };
        if !ok || bad(&self.passphrase) {
            return Err(Error::InvalidInvite("wk"));
        }
        Ok(())
    }
}

impl std::fmt::Debug for PairingInvite {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("PairingInvite")
            .field("addrs", &self.addrs)
            .field("port", &self.port)
            .field("name", &self.name)
            .field("hotspot", &self.hotspot)
            .field("session_port", &self.session_port)
            .finish_non_exhaustive()
    }
}

impl PairingInvite {
    /// Encode as the QR payload: `pairline://pair?v=1&a=..&p=..&s=..&k=..&n=..`,
    /// then `&w=..&wk=..&ws=..` with a hotspot and `&sp=..` with a session port.
    pub fn to_uri(&self) -> String {
        let mut uri = format!(
            "{INVITE_SCHEME}v={}&a={}&p={}&s={}&k={}&n={}",
            self.version,
            self.addrs.join(","),
            self.port,
            B64.encode(self.host_static),
            B64.encode(self.secret.as_ref()),
            B64.encode(self.name.as_bytes()),
        );
        if let Some(h) = &self.hotspot {
            uri += &format!(
                "&w={}&wk={}&ws={}",
                B64.encode(h.ssid.as_bytes()),
                B64.encode(h.passphrase.as_bytes()),
                h.security.code(),
            );
        }
        if let Some(port) = self.session_port {
            uri += &format!("&sp={port}");
        }
        uri
    }

    /// Parse a scanned QR payload.
    pub fn from_uri(uri: &str) -> Result<Self> {
        let query = uri.strip_prefix(INVITE_SCHEME).ok_or(Error::InvalidInvite("scheme"))?;
        let (mut v, mut a, mut p, mut s, mut k, mut n) = (None, None, None, None, None, None);
        let (mut w, mut wk, mut ws, mut sp) = (None, None, None, None);
        for pair in query.split('&') {
            let (key, value) = pair.split_once('=').ok_or(Error::InvalidInvite("field"))?;
            match key {
                "v" => v = Some(value),
                "a" => a = Some(value),
                "p" => p = Some(value),
                "s" => s = Some(value),
                "k" => k = Some(value),
                "n" => n = Some(value),
                "w" => w = Some(value),
                "wk" => wk = Some(value),
                "ws" => ws = Some(value),
                "sp" => sp = Some(value),
                _ => {} // ignore unknown fields from newer versions
            }
        }

        let version: u8 = v
            .ok_or(Error::InvalidInvite("v"))?
            .parse()
            .map_err(|_| Error::InvalidInvite("v"))?;
        if version != 1 {
            return Err(Error::InvalidInvite("unsupported version"));
        }
        let addrs: Vec<String> = a
            .ok_or(Error::InvalidInvite("a"))?
            .split(',')
            .filter(|s| !s.is_empty())
            .map(str::to_owned)
            .collect();
        if addrs.is_empty()
            || addrs
                .iter()
                .any(|a| !a.chars().all(|c| c.is_ascii_hexdigit() || c == '.' || c == ':'))
        {
            return Err(Error::InvalidInvite("a"));
        }
        let port: u16 = p
            .ok_or(Error::InvalidInvite("p"))?
            .parse()
            .map_err(|_| Error::InvalidInvite("p"))?;
        let host_static: [u8; KEY_LEN] = B64
            .decode(s.ok_or(Error::InvalidInvite("s"))?)
            .map_err(|_| Error::InvalidInvite("s"))?
            .try_into()
            .map_err(|_| Error::InvalidInvite("s"))?;
        let secret_vec = Zeroizing::new(
            B64.decode(k.ok_or(Error::InvalidInvite("k"))?)
                .map_err(|_| Error::InvalidInvite("k"))?,
        );
        let secret: [u8; 32] = secret_vec
            .as_slice()
            .try_into()
            .map_err(|_| Error::InvalidInvite("k"))?;
        let name = String::from_utf8(
            B64.decode(n.unwrap_or_default())
                .map_err(|_| Error::InvalidInvite("n"))?,
        )
        .map_err(|_| Error::InvalidInvite("n"))?;
        let text = |value: Option<&str>, field: &'static str| -> Result<String> {
            String::from_utf8(
                B64.decode(value.unwrap_or_default())
                    .map_err(|_| Error::InvalidInvite(field))?,
            )
            .map_err(|_| Error::InvalidInvite(field))
        };
        let hotspot = match w {
            None => None,
            Some(ssid) => {
                let hotspot = Hotspot {
                    ssid: text(Some(ssid), "w")?,
                    passphrase: Zeroizing::new(text(wk, "wk")?),
                    security: ws
                        .and_then(HotspotSecurity::from_code)
                        .ok_or(Error::InvalidInvite("ws"))?,
                };
                hotspot.check()?;
                Some(hotspot)
            }
        };
        let session_port = match sp {
            None => None,
            Some(sp) => Some(
                sp.parse::<u16>()
                    .ok()
                    .filter(|&p| p != 0)
                    .ok_or(Error::InvalidInvite("sp"))?,
            ),
        };

        Ok(Self {
            version,
            addrs,
            port,
            host_static,
            secret: Zeroizing::new(secret),
            name,
            hotspot,
            session_port,
        })
    }
}

/// What both sides know once the pairing handshake completes, before the
/// host's decision. The pair secret comes with the decision.
pub struct PairingResult {
    /// The peer's static public key; pin it once the pairing is accepted.
    pub peer_static: [u8; KEY_LEN],
    /// The peer's `Hello` (name, model, versions).
    pub peer_hello: Hello,
    /// 6-digit code both screens show; users confirm they match.
    pub check_code: String,
}

impl std::fmt::Debug for PairingResult {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("PairingResult")
            .field("peer", &keys::hex(&keys::device_id(&self.peer_static)))
            .field("check_code", &self.check_code)
            .finish_non_exhaustive()
    }
}

fn finish(hs: &snow::HandshakeState, peer_hello: Hello) -> Result<PairingResult> {
    let peer_static: [u8; KEY_LEN] = hs
        .get_remote_static()
        .ok_or(Error::State("no remote static"))?
        .try_into()
        .map_err(|_| Error::State("remote static length"))?;
    let code_key = keys::derive(hs.get_handshake_hash(), b"check-code");
    let n = u32::from_be_bytes([code_key[0], code_key[1], code_key[2], code_key[3]]) % 1_000_000;
    Ok(PairingResult {
        peer_static,
        peer_hello,
        check_code: format!("{n:06}"),
    })
}

/// The phone showing the QR code (Noise responder).
pub struct PairingHost {
    hs: Option<snow::HandshakeState>,
    secret: Zeroizing<[u8; 32]>,
    hello: Vec<u8>,
    created: Instant,
    got_first: bool,
}

impl PairingHost {
    /// Start hosting: returns the host state and the invite to show as a QR.
    pub fn new(
        identity: &StaticKeypair,
        addrs: Vec<String>,
        port: u16,
        hello: &Hello,
    ) -> Result<(Self, PairingInvite)> {
        let secret = keys::random_bytes::<32>()?;
        let hs = snow::Builder::new(pattern()?)
            .local_private_key(identity.private_bytes())?
            .prologue(PAIR_PROLOGUE)?
            .build_responder()?;
        let invite = PairingInvite {
            version: 1,
            addrs,
            port,
            host_static: identity.public,
            secret: secret.clone(),
            name: hello.display_name.clone(),
            hotspot: None,
            session_port: None,
        };
        let host = Self {
            hs: Some(hs),
            secret,
            hello: hello.encode_to_vec(),
            created: Instant::now(),
            got_first: false,
        };
        Ok((host, invite))
    }

    /// True once [`INVITE_TTL`] has passed; the caller should close the
    /// listener and drop this host.
    pub fn is_expired(&self) -> bool {
        self.created.elapsed() > INVITE_TTL
    }

    /// Handle the joiner's first message; returns message 2 to send.
    pub fn read_first(&mut self, msg1: &[u8]) -> Result<Vec<u8>> {
        if self.is_expired() {
            self.hs = None;
            return Err(Error::InviteExpired);
        }
        if self.got_first {
            return Err(Error::State("read_first called twice"));
        }
        // Single use: taking the state here means any failure burns the invite.
        let mut hs = self.hs.take().ok_or(Error::State("pairing host already used"))?;
        let mut buf = vec![0u8; MAX_NOISE_MSG];
        let n = hs.read_message(msg1, &mut buf)?;
        let (ciphertext, psk) = hybrid::respond(Purpose::Pairing, &self.secret, &buf[..n])?;
        hs.set_psk(3, psk.as_ref())?;
        let mut out = vec![0u8; MAX_NOISE_MSG];
        let n = hs.write_message(&[&ciphertext[..], &self.hello].concat(), &mut out)?;
        out.truncate(n);
        self.hs = Some(hs);
        self.got_first = true;
        Ok(out)
    }

    /// Handle message 3. On success the caller shows the joiner's name and
    /// the check code, asks the user to accept, and sends [`seal_accept`] or
    /// [`seal_decline`] over the returned session.
    ///
    /// The invite must still be valid: a handshake started just before the
    /// deadline cannot be finished after it.
    pub fn read_final(mut self, msg3: &[u8]) -> Result<(PairingResult, Session)> {
        if !self.got_first {
            return Err(Error::State("read_final before read_first"));
        }
        if self.is_expired() {
            return Err(Error::InviteExpired);
        }
        let mut hs = self.hs.take().ok_or(Error::State("pairing host already used"))?;
        let mut buf = vec![0u8; MAX_NOISE_MSG];
        let n = hs.read_message(msg3, &mut buf)?;
        if !hs.is_handshake_finished() {
            return Err(Error::State("handshake not finished"));
        }
        let peer_hello = Hello::decode(&buf[..n])?;
        let result = finish(&hs, peer_hello)?;
        let session = Session::new(hs.into_transport_mode()?, result.peer_static);
        Ok((result, session))
    }
}

fn decision_envelope(accepted: bool, pair_secret: Vec<u8>) -> Envelope {
    Envelope {
        body: Some(Body::PairDecision(PairDecision { accepted, pair_secret })),
    }
}

/// Host, after its user taps Accept: generate the pair secret and seal the
/// decision that carries it. Send the result framed, store the secret with
/// the peer, then close.
pub fn seal_accept(session: &mut Session) -> Result<(Vec<u8>, Zeroizing<[u8; 32]>)> {
    let secret = keys::random_bytes::<32>()?;
    let mut envelope = decision_envelope(true, secret.to_vec());
    let sealed = session.seal(&envelope);
    if let Some(Body::PairDecision(d)) = envelope.body.as_mut() {
        d.pair_secret.zeroize();
    }
    Ok((sealed?, secret))
}

/// Host, after its user taps Decline (or the prompt times out).
pub fn seal_decline(session: &mut Session) -> Result<Vec<u8>> {
    session.seal(&decision_envelope(false, Vec::new()))
}

/// Joiner: read the host's decision. `Some(secret)` means accepted: store the
/// peer with this secret. `None` means declined. Anything other than a
/// well-formed `PairDecision` is an error.
pub fn open_decision(session: &mut Session, ciphertext: &[u8]) -> Result<Option<Zeroizing<[u8; 32]>>> {
    let mut envelope = session.open(ciphertext)?;
    let Some(Body::PairDecision(d)) = envelope.body.as_mut() else {
        return Err(Error::Malformed("expected PairDecision"));
    };
    let raw = Zeroizing::new(std::mem::take(&mut d.pair_secret));
    if !d.accepted {
        return Ok(None);
    }
    let secret: [u8; 32] = raw
        .as_slice()
        .try_into()
        .map_err(|_| Error::Malformed("pair secret length"))?;
    Ok(Some(Zeroizing::new(secret)))
}

/// The phone that scanned the QR code (Noise initiator).
pub struct PairingJoiner {
    hs: snow::HandshakeState,
    kem: EphemeralKem,
    secret: Zeroizing<[u8; 32]>,
    hello: Vec<u8>,
}

impl PairingJoiner {
    /// Start pairing from a scanned invite; returns message 1 to send.
    pub fn start(identity: &StaticKeypair, invite: &PairingInvite, hello: &Hello) -> Result<(Self, Vec<u8>)> {
        let mut hs = snow::Builder::new(pattern()?)
            .local_private_key(identity.private_bytes())?
            .remote_public_key(&invite.host_static)?
            .prologue(PAIR_PROLOGUE)?
            .build_initiator()?;
        let kem = EphemeralKem::generate()?;
        let mut out = vec![0u8; MAX_NOISE_MSG];
        let n = hs.write_message(kem.public(), &mut out)?;
        out.truncate(n);
        Ok((
            Self {
                hs,
                kem,
                secret: invite.secret.clone(),
                hello: hello.encode_to_vec(),
            },
            out,
        ))
    }

    /// Handle the host's reply; returns message 3 to send, the result, and the
    /// session on which the host's `PairDecision` will arrive. Do not store
    /// the peer until [`open_decision`] returns the pair secret.
    pub fn read_reply(mut self, msg2: &[u8]) -> Result<(Vec<u8>, PairingResult, Session)> {
        let mut buf = vec![0u8; MAX_NOISE_MSG];
        let n = self.hs.read_message(msg2, &mut buf)?;
        let (ciphertext, host_hello) = hybrid::split(&buf[..n], hybrid::CIPHERTEXT_LEN)?;
        let host_hello = Hello::decode(host_hello)?;
        let psk = self.kem.finish(Purpose::Pairing, &self.secret, ciphertext)?;
        self.hs.set_psk(3, psk.as_ref())?;
        let mut out = vec![0u8; MAX_NOISE_MSG];
        let m = self.hs.write_message(&self.hello, &mut out)?;
        out.truncate(m);
        if !self.hs.is_handshake_finished() {
            return Err(Error::State("handshake not finished"));
        }
        let result = finish(&self.hs, host_hello)?;
        let session = Session::new(self.hs.into_transport_mode()?, result.peer_static);
        Ok((out, result, session))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn hello(name: &str) -> Hello {
        Hello {
            protocol_version: crate::PROTOCOL_VERSION,
            display_name: name.into(),
            ..Default::default()
        }
    }

    fn invite() -> PairingInvite {
        PairingInvite {
            version: 1,
            addrs: vec!["192.168.1.20".into(), "fd00::1".into()],
            port: 40123,
            host_static: [3u8; 32],
            secret: Zeroizing::new([5u8; 32]),
            name: "Ann's Pixel".into(),
            hotspot: None,
            session_port: None,
        }
    }

    #[test]
    fn invite_uri_round_trip() {
        let inv = invite();
        let parsed = PairingInvite::from_uri(&inv.to_uri()).unwrap();
        assert_eq!(parsed, inv);
    }

    #[test]
    fn invite_with_a_hotspot_round_trips() {
        for (security, passphrase) in [
            (HotspotSecurity::Wpa2, "correct horse&battery=staple"),
            (HotspotSecurity::Wpa3, "x"),
            (HotspotSecurity::Open, ""),
        ] {
            let inv = PairingInvite {
                addrs: vec!["192.168.49.1".into()],
                hotspot: Some(Hotspot {
                    ssid: "AndroidShare_1234 ☕".into(),
                    passphrase: Zeroizing::new(passphrase.into()),
                    security,
                }),
                session_port: Some(47470),
                ..invite()
            };
            let uri = inv.to_uri();
            assert!(!uri.contains("horse"), "the passphrase is encoded");
            assert_eq!(PairingInvite::from_uri(&uri).unwrap(), inv);
            assert!(!format!("{inv:?}").contains("horse"), "Debug hides the passphrase");
        }
    }

    #[test]
    fn invite_rejects_a_bad_hotspot() {
        let base = invite().to_uri();
        let ssid = B64.encode("net");
        let pass = B64.encode("secret12");
        for extra in [
            format!("&w={ssid}&wk={pass}"),                             // no security
            format!("&w={ssid}&wk={pass}&ws=wep"),                      // unknown security
            format!("&w={ssid}&ws=wpa2"),                               // no passphrase
            format!("&w={ssid}&wk={pass}&ws=open"),                     // open with a passphrase
            format!("&w=&wk={pass}&ws=wpa2"),                           // empty name
            format!("&w={}&wk={pass}&ws=wpa2", B64.encode([b'a'; 33])), // name too long
            format!("&w={}&wk={pass}&ws=wpa2", B64.encode("a\nb")),     // control character
            format!("&w={ssid}&wk={}&ws=wpa2", B64.encode([b'p'; 64])),
            format!("&w={ssid}&wk={}&ws=wpa2", B64.encode("short12")),
            format!("&w={ssid}&wk={}&ws=wpa2", B64.encode("pässword")),
            format!("&w={ssid}&wk={}&ws=wpa3", B64.encode([b'p'; 129])),
            "&sp=0".into(),
            "&sp=70000".into(),
        ] {
            assert!(PairingInvite::from_uri(&(base.clone() + &extra)).is_err(), "{extra}");
        }
        // Old builds' invites carry neither, and newer fields are ignored.
        let parsed = PairingInvite::from_uri(&(base + "&zz=1")).unwrap();
        assert_eq!((parsed.hotspot, parsed.session_port), (None, None));
    }

    #[test]
    fn invite_rejects_garbage() {
        for bad in [
            "https://example.com",
            "pairline://pair?v=2&a=1.2.3.4&p=1&s=AA&k=AA&n=",
            "pairline://pair?v=1&a=evil.example&p=1&s=AA&k=AA&n=",
            "pairline://pair?v=1&a=1.2.3.4&p=99999&s=AA&k=AA&n=",
        ] {
            assert!(PairingInvite::from_uri(bad).is_err(), "{bad}");
        }
    }

    #[test]
    fn qr_pairing_succeeds_and_both_sides_agree() {
        let host_id = StaticKeypair::generate().unwrap();
        let join_id = StaticKeypair::generate().unwrap();
        let (mut host, inv) = PairingHost::new(&host_id, vec!["10.0.0.2".into()], 4000, &hello("Ann")).unwrap();
        let inv = PairingInvite::from_uri(&inv.to_uri()).unwrap();

        let (joiner, m1) = PairingJoiner::start(&join_id, &inv, &hello("Bob")).unwrap();
        let m2 = host.read_first(&m1).unwrap();
        let (m3, j, mut js) = joiner.read_reply(&m2).unwrap();
        let (h, mut hs) = host.read_final(&m3).unwrap();

        assert_eq!(h.peer_static, join_id.public);
        assert_eq!(j.peer_static, host_id.public);
        assert_eq!(h.peer_hello.display_name, "Bob");
        assert_eq!(j.peer_hello.display_name, "Ann");
        assert_eq!(h.check_code, j.check_code);
        assert_eq!(h.check_code.len(), 6);

        let (c, host_secret) = seal_accept(&mut hs).unwrap();
        let joiner_secret = open_decision(&mut js, &c).unwrap().expect("accepted");
        assert_eq!(*host_secret, *joiner_secret);
        assert_ne!(*host_secret, [0u8; 32]);
    }

    fn handshake() -> (Session, Session) {
        let host_id = StaticKeypair::generate().unwrap();
        let join_id = StaticKeypair::generate().unwrap();
        let (mut host, inv) = PairingHost::new(&host_id, vec!["10.0.0.2".into()], 4000, &hello("Ann")).unwrap();
        let (joiner, m1) = PairingJoiner::start(&join_id, &inv, &hello("Bob")).unwrap();
        let m2 = host.read_first(&m1).unwrap();
        let (m3, _, js) = joiner.read_reply(&m2).unwrap();
        let (_, hs) = host.read_final(&m3).unwrap();
        (hs, js)
    }

    #[test]
    fn decline_carries_no_secret() {
        let (mut hs, mut js) = handshake();
        let c = seal_decline(&mut hs).unwrap();
        assert!(open_decision(&mut js, &c).unwrap().is_none());
    }

    #[test]
    fn pair_secrets_are_fresh() {
        let (mut hs1, _) = handshake();
        let (mut hs2, _) = handshake();
        let (_, a) = seal_accept(&mut hs1).unwrap();
        let (_, b) = seal_accept(&mut hs2).unwrap();
        assert_ne!(*a, *b);
    }

    #[test]
    fn malformed_decisions_are_rejected() {
        // Accepted, but the secret has the wrong length.
        let (mut hs, mut js) = handshake();
        let c = hs.seal(&decision_envelope(true, vec![1u8; 16])).unwrap();
        assert!(open_decision(&mut js, &c).is_err());

        // Not a PairDecision at all.
        let (mut hs, mut js) = handshake();
        let c = hs.seal(&Envelope::default()).unwrap();
        assert!(open_decision(&mut js, &c).is_err());
    }

    #[test]
    fn wrong_secret_fails_at_host() {
        let host_id = StaticKeypair::generate().unwrap();
        let join_id = StaticKeypair::generate().unwrap();
        let (mut host, mut inv) = PairingHost::new(&host_id, vec!["10.0.0.2".into()], 4000, &hello("Ann")).unwrap();
        inv.secret = Zeroizing::new([0u8; 32]); // attacker guessed the secret

        let (joiner, m1) = PairingJoiner::start(&join_id, &inv, &hello("Eve")).unwrap();
        let m2 = host.read_first(&m1).unwrap();
        let (m3, _, _) = joiner.read_reply(&m2).unwrap();
        assert!(host.read_final(&m3).is_err());
    }

    #[test]
    fn wrong_host_key_fails() {
        let host_id = StaticKeypair::generate().unwrap();
        let impostor = StaticKeypair::generate().unwrap();
        let join_id = StaticKeypair::generate().unwrap();
        // The joiner scanned the real host's QR but an impostor answers.
        let (_real, inv) = PairingHost::new(&host_id, vec!["10.0.0.2".into()], 4000, &hello("Ann")).unwrap();
        let (mut fake_host, _) = PairingHost::new(&impostor, vec!["10.0.0.3".into()], 4000, &hello("Mallory")).unwrap();

        let (_joiner, m1) = PairingJoiner::start(&join_id, &inv, &hello("Bob")).unwrap();
        assert!(fake_host.read_first(&m1).is_err());
    }

    #[test]
    fn expired_invite_cannot_finish() {
        let host_id = StaticKeypair::generate().unwrap();
        let join_id = StaticKeypair::generate().unwrap();
        let (mut host, inv) = PairingHost::new(&host_id, vec!["10.0.0.2".into()], 4000, &hello("Ann")).unwrap();
        let (joiner, m1) = PairingJoiner::start(&join_id, &inv, &hello("Bob")).unwrap();
        let m2 = host.read_first(&m1).unwrap();
        let (m3, _, _) = joiner.read_reply(&m2).unwrap();

        // The deadline passes between messages 1 and 3.
        let Some(past) = Instant::now().checked_sub(INVITE_TTL + Duration::from_secs(1)) else {
            return; // clock too close to its origin to backdate; nothing to test
        };
        host.created = past;
        assert!(matches!(host.read_final(&m3), Err(Error::InviteExpired)));
    }

    #[test]
    fn host_is_single_use() {
        let host_id = StaticKeypair::generate().unwrap();
        let join_id = StaticKeypair::generate().unwrap();
        let (mut host, inv) = PairingHost::new(&host_id, vec!["10.0.0.2".into()], 4000, &hello("Ann")).unwrap();
        assert!(
            host.read_first(b"garbage that is not a noise message at all......")
                .is_err()
        );
        let (_joiner, m1) = PairingJoiner::start(&join_id, &inv, &hello("Bob")).unwrap();
        assert!(host.read_first(&m1).is_err());
    }

    /// A joiner that scanned the invite but uses its bare secret as the PSK,
    /// with any prologue and message 1 payload.
    fn custom_joiner(inv: &PairingInvite, prologue: &[u8], payload: &[u8]) -> (snow::HandshakeState, Vec<u8>) {
        let id = StaticKeypair::generate().unwrap();
        let mut hs = snow::Builder::new(pattern().unwrap())
            .local_private_key(id.private_bytes())
            .unwrap()
            .remote_public_key(&inv.host_static)
            .unwrap()
            .psk(3, &inv.secret)
            .unwrap()
            .prologue(prologue)
            .unwrap()
            .build_initiator()
            .unwrap();
        let mut out = vec![0u8; MAX_NOISE_MSG];
        let n = hs.write_message(payload, &mut out).unwrap();
        out.truncate(n);
        (hs, out)
    }

    #[test]
    fn missing_or_invalid_kem_key_burns_the_invite() {
        let host_id = StaticKeypair::generate().unwrap();
        for payload in [vec![], vec![1; 1567], vec![1; 1569], vec![0xff; 1568]] {
            let (mut host, inv) = PairingHost::new(&host_id, vec!["10.0.0.2".into()], 4000, &hello("Ann")).unwrap();
            let (_, m1) = custom_joiner(&inv, PAIR_PROLOGUE, &payload);
            assert!(matches!(host.read_first(&m1), Err(Error::Malformed(_))));
            let join_id = StaticKeypair::generate().unwrap();
            let (_joiner, m1) = PairingJoiner::start(&join_id, &inv, &hello("Bob")).unwrap();
            assert!(matches!(host.read_first(&m1), Err(Error::State(_))));
        }
    }

    #[test]
    fn version_2_joiner_is_rejected() {
        let host_id = StaticKeypair::generate().unwrap();
        let (mut host, inv) = PairingHost::new(&host_id, vec!["10.0.0.2".into()], 4000, &hello("Ann")).unwrap();
        let (_, m1) = custom_joiner(&inv, b"pairline-pair-v2", &[]);
        assert!(matches!(host.read_first(&m1), Err(Error::Noise(_))));
    }

    /// The ML-KEM secret has to matter: knowing the invite secret alone must
    /// not be enough to finish.
    #[test]
    fn joiner_without_the_kem_secret_fails_at_host() {
        let host_id = StaticKeypair::generate().unwrap();
        let (mut host, inv) = PairingHost::new(&host_id, vec!["10.0.0.2".into()], 4000, &hello("Ann")).unwrap();
        let kem = EphemeralKem::generate().unwrap();
        let (mut hs, m1) = custom_joiner(&inv, PAIR_PROLOGUE, kem.public());
        let m2 = host.read_first(&m1).unwrap();
        let mut buf = vec![0u8; MAX_NOISE_MSG];
        hs.read_message(&m2, &mut buf).unwrap();
        let n = hs.write_message(&hello("Eve").encode_to_vec(), &mut buf).unwrap();
        assert!(host.read_final(&buf[..n]).is_err());
    }

    #[test]
    fn handshake_sizes_match_the_spec() {
        let host_id = StaticKeypair::generate().unwrap();
        let join_id = StaticKeypair::generate().unwrap();
        let h = hello("Ann");
        let (mut host, inv) = PairingHost::new(&host_id, vec!["10.0.0.2".into()], 4000, &h).unwrap();
        let (joiner, m1) = PairingJoiner::start(&join_id, &inv, &h).unwrap();
        assert_eq!(m1.len(), 48 + 1568);
        let m2 = host.read_first(&m1).unwrap();
        assert_eq!(m2.len(), 48 + 1568 + h.encoded_len());
        let (m3, _, _) = joiner.read_reply(&m2).unwrap();
        assert_eq!(m3.len(), 64 + h.encoded_len());
    }
}
