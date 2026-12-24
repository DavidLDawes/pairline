// SPDX-License-Identifier: MPL-2.0
//
//! Kotlin (and later Swift) bindings for the protocol core, via UniFFI.
//!
//! Everything crossing the boundary is plain bytes, strings and small
//! records. Kotlin owns sockets and storage; it passes received frame
//! payloads in and writes returned bytes out (framed with [`encode_frame`]).

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

use p2p_core::discovery;
use p2p_core::files;
use p2p_core::framing;
use p2p_core::keys::{self, StaticKeypair};
use p2p_core::pairing::{self, HotspotSecurity, PairingInvite};
use p2p_core::proto::{self, Envelope, envelope::Body};
use p2p_core::session::{self, Session};
use zeroize::{Zeroize, Zeroizing};

mod internet;

uniffi::setup_scaffolding!();

/// Errors surfaced to Kotlin.
#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum CoreError {
    #[error("handshake or decryption failed: {detail}")]
    Crypto { detail: String },
    #[error("invalid input: {detail}")]
    Invalid { detail: String },
    #[error("unknown peer")]
    UnknownPeer,
    #[error("pairing invite expired")]
    InviteExpired,
    #[error("called in the wrong state: {detail}")]
    State { detail: String },
}

impl From<p2p_core::Error> for CoreError {
    fn from(e: p2p_core::Error) -> Self {
        use p2p_core::Error as E;
        match e {
            E::Noise(_) => Self::Crypto { detail: e.to_string() },
            E::UnknownPeer => Self::UnknownPeer,
            E::InviteExpired => Self::InviteExpired,
            E::State(s) => Self::State { detail: s.into() },
            other => Self::Invalid {
                detail: other.to_string(),
            },
        }
    }
}

type R<T> = Result<T, CoreError>;

fn state(detail: &str) -> CoreError {
    CoreError::State { detail: detail.into() }
}

fn key32(bytes: &[u8], what: &str) -> R<[u8; 32]> {
    bytes.try_into().map_err(|_| CoreError::Invalid {
        detail: format!("{what} must be 32 bytes"),
    })
}

// ---------- identity ----------

/// A device's static key pair. Kotlin wraps `private_key` with an Android
/// Keystore key before storing it, and clears the array after use. Functions
/// that take an `Identity` wipe their copy of `private_key` once it is
/// loaded (the transfer buffers UniFFI uses are outside our control).
#[derive(uniffi::Record)]
pub struct Identity {
    pub public_key: Vec<u8>,
    pub private_key: Vec<u8>,
}

impl Identity {
    /// Load the key pair, wiping this copy of the private key.
    fn into_keypair(mut self) -> R<StaticKeypair> {
        let keypair = StaticKeypair::from_parts(&self.private_key, &self.public_key);
        self.private_key.zeroize();
        Ok(keypair?)
    }
}

/// Generate this install's long-term identity.
#[uniffi::export]
pub fn generate_identity() -> R<Identity> {
    let kp = StaticKeypair::generate()?;
    Ok(Identity {
        public_key: kp.public.to_vec(),
        private_key: kp.private_bytes().to_vec(),
    })
}

/// The identity with this private key, working out the public key. Wipes its
/// copy of the private key; the caller wipes the result's.
#[uniffi::export]
pub fn identity_from_private_key(private_key: Vec<u8>) -> R<Identity> {
    let private_key = Zeroizing::new(private_key);
    let kp = StaticKeypair::from_private(&private_key)?;
    Ok(Identity {
        public_key: kp.public.to_vec(),
        private_key: kp.private_bytes().to_vec(),
    })
}

/// 16-byte device ID for a static public key.
#[uniffi::export]
pub fn device_id(public_key: Vec<u8>) -> R<Vec<u8>> {
    Ok(keys::device_id(&key32(&public_key, "public key")?).to_vec())
}

// ---------- discovery ----------

/// The discovery window (10 minutes) a Unix time falls in.
#[uniffi::export]
pub fn discovery_window(unix_secs: u64) -> u64 {
    discovery::window(unix_secs)
}

/// The 8-byte tag the phone with `sender_public_key` publishes, in `window`,
/// for the peer it shares `pair_secret` with. Wipes its copy of the secret.
#[uniffi::export]
pub fn discovery_tag(pair_secret: Vec<u8>, sender_public_key: Vec<u8>, window: u64) -> R<Vec<u8>> {
    let pair_secret = Zeroizing::new(pair_secret);
    let secret = Zeroizing::new(key32(&pair_secret, "pair secret")?);
    Ok(discovery::tag(&secret, &key32(&sender_public_key, "public key")?, window).to_vec())
}

// ---------- framing ----------

/// Prefix a payload with its `u16` length for writing to a socket.
#[uniffi::export]
pub fn encode_frame(payload: Vec<u8>) -> R<Vec<u8>> {
    Ok(framing::encode_frame(&payload)?)
}

/// Reassembles frames from socket reads.
#[derive(uniffi::Object, Default)]
pub struct FrameDecoder {
    inner: Mutex<framing::FrameDecoder>,
}

#[uniffi::export]
impl FrameDecoder {
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::new(Self::default())
    }

    pub fn push(&self, bytes: Vec<u8>) {
        self.inner.lock().expect("poisoned").push(&bytes);
    }

    pub fn next_frame(&self) -> Option<Vec<u8>> {
        self.inner.lock().expect("poisoned").next_frame()
    }
}

// ---------- hello / peers ----------

/// The `Hello` each side sends during a handshake.
#[derive(uniffi::Record, Clone)]
pub struct PeerHello {
    pub display_name: String,
    pub device_model: String,
    pub protocol_version: u32,
}

impl From<&PeerHello> for proto::Hello {
    fn from(h: &PeerHello) -> Self {
        proto::Hello {
            protocol_version: p2p_core::PROTOCOL_VERSION,
            display_name: h.display_name.clone(),
            device_model: h.device_model.clone(),
            capabilities: vec![],
        }
    }
}

impl From<proto::Hello> for PeerHello {
    fn from(h: proto::Hello) -> Self {
        Self {
            display_name: h.display_name,
            device_model: h.device_model,
            protocol_version: h.protocol_version,
        }
    }
}

/// The other device, once the pairing handshake completes: show its name and
/// the check code. It isn't paired until the host accepts; the pair secret
/// comes with that decision.
#[derive(uniffi::Record)]
pub struct PairingCandidate {
    pub peer_static: Vec<u8>,
    pub check_code: String,
    pub hello: PeerHello,
}

impl From<pairing::PairingResult> for PairingCandidate {
    fn from(r: pairing::PairingResult) -> Self {
        Self {
            peer_static: r.peer_static.to_vec(),
            check_code: r.check_code,
            hello: r.peer_hello.into(),
        }
    }
}

/// The host's decision, ready to send.
#[derive(uniffi::Record)]
pub struct HostDecision {
    /// Send this framed, then close the connection.
    pub message: Vec<u8>,
    /// On Accept: the new pair secret, to store with the peer. Null on Decline.
    pub pair_secret: Option<Vec<u8>>,
}

// ---------- pairing ----------

/// How a hotspot is secured.
#[derive(uniffi::Enum, Clone, Copy, Debug, PartialEq, Eq)]
pub enum WifiSecurity {
    Open,
    /// WPA2-Personal, also for WPA2/WPA3 transition mode.
    Wpa2,
    /// WPA3-Personal (SAE) only.
    Wpa3,
}

impl From<WifiSecurity> for HotspotSecurity {
    fn from(s: WifiSecurity) -> Self {
        match s {
            WifiSecurity::Open => Self::Open,
            WifiSecurity::Wpa2 => Self::Wpa2,
            WifiSecurity::Wpa3 => Self::Wpa3,
        }
    }
}

impl From<HotspotSecurity> for WifiSecurity {
    fn from(s: HotspotSecurity) -> Self {
        match s {
            HotspotSecurity::Open => Self::Open,
            HotspotSecurity::Wpa2 => Self::Wpa2,
            HotspotSecurity::Wpa3 => Self::Wpa3,
        }
    }
}

/// The host's hotspot, carried in an invite. The passphrase is empty for an
/// open network.
#[derive(uniffi::Record, Clone)]
pub struct WifiHotspot {
    pub ssid: String,
    pub passphrase: String,
    pub security: WifiSecurity,
}

impl std::fmt::Debug for WifiHotspot {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("WifiHotspot")
            .field("ssid", &self.ssid)
            .field("security", &self.security)
            .finish_non_exhaustive()
    }
}

/// Fields of a scanned invite worth knowing before connecting.
#[derive(uniffi::Record)]
pub struct InviteInfo {
    pub host_name: String,
    pub addrs: Vec<String>,
    pub port: u16,
    /// Join this network first.
    pub hotspot: Option<WifiHotspot>,
    /// The host's session listener, for connecting after pairing.
    pub session_port: Option<u16>,
}

/// Whether `text` is exactly an IPv4 or IPv6 address, with no zone.
#[uniffi::export]
pub fn is_ip_address(text: String) -> bool {
    text.parse::<std::net::IpAddr>().is_ok()
}

/// Whether an invite may name this address: a private or link-local one.
#[uniffi::export]
pub fn is_invite_address(text: String) -> bool {
    pairing::is_invite_address(&text)
}

/// Parse a scanned QR payload without starting a handshake.
#[uniffi::export]
pub fn parse_invite(uri: String) -> R<InviteInfo> {
    let inv = PairingInvite::from_uri(&uri)?;
    Ok(InviteInfo {
        host_name: inv.name.clone(),
        addrs: inv.addrs.clone(),
        port: inv.port,
        hotspot: inv.hotspot.as_ref().map(|h| WifiHotspot {
            ssid: h.ssid.clone(),
            passphrase: h.passphrase.to_string(),
            security: h.security.into(),
        }),
        session_port: inv.session_port,
    })
}

/// The phone showing the QR code.
#[derive(uniffi::Object)]
pub struct PairingHost {
    host: Mutex<Option<pairing::PairingHost>>,
    session: Mutex<Option<Session>>,
    /// The joiner's user has said that the check codes match.
    confirmed: AtomicBool,
    invite_uri: String,
}

#[uniffi::export]
impl PairingHost {
    /// Start hosting on `addrs`:`port` (the listener Kotlin already opened).
    /// With a `hotspot`, the invite tells the joiner to join it first, and
    /// `session_port` where to connect once paired.
    #[uniffi::constructor(default(hotspot = None, session_port = None))]
    pub fn new(
        identity: Identity,
        addrs: Vec<String>,
        port: u16,
        hello: PeerHello,
        hotspot: Option<WifiHotspot>,
        session_port: Option<u16>,
    ) -> R<Arc<Self>> {
        let (host, mut invite) = pairing::PairingHost::new(&identity.into_keypair()?, addrs, port, &(&hello).into())?;
        invite.hotspot = hotspot.map(|h| pairing::Hotspot {
            ssid: h.ssid,
            passphrase: Zeroizing::new(h.passphrase),
            security: h.security.into(),
        });
        invite.session_port = session_port;
        // Check here what the joiner would check, so a bad hotspot fails now.
        PairingInvite::from_uri(&invite.to_uri())?;
        Ok(Arc::new(Self {
            host: Mutex::new(Some(host)),
            session: Mutex::new(None),
            confirmed: AtomicBool::new(false),
            invite_uri: invite.to_uri(),
        }))
    }

    /// The string to render as a QR code.
    pub fn invite_uri(&self) -> String {
        self.invite_uri.clone()
    }

    pub fn is_expired(&self) -> bool {
        self.host
            .lock()
            .expect("poisoned")
            .as_ref()
            .is_none_or(|h| h.is_expired())
    }

    /// Handle message 1; returns message 2.
    pub fn read_first(&self, message: Vec<u8>) -> R<Vec<u8>> {
        let mut guard = self.host.lock().expect("poisoned");
        let host = guard.as_mut().ok_or_else(|| state("host finished"))?;
        Ok(host.read_first(&message)?)
    }

    /// Handle message 3. Send the reply at once, show the candidate's name and
    /// check code, and read the joiner's answer with [`Self::read_confirm`];
    /// then call [`Self::decide`].
    pub fn read_final(&self, message: Vec<u8>) -> R<PairingReply> {
        let host = self
            .host
            .lock()
            .expect("poisoned")
            .take()
            .ok_or_else(|| state("host finished"))?;
        let (reveal, result, session) = host.read_final(&message)?;
        *self.session.lock().expect("poisoned") = Some(session);
        Ok(PairingReply {
            message: reveal,
            peer: result.into(),
        })
    }

    /// Read the joiner's one message after the handshake: whether its user
    /// says the check codes match.
    pub fn read_confirm(&self, ciphertext: Vec<u8>) -> R<bool> {
        let mut session = self.session.lock().expect("poisoned");
        let matches = pairing::open_confirm(session.as_mut().ok_or_else(|| state("no session"))?, &ciphertext)?;
        self.confirmed.store(matches, Ordering::SeqCst);
        Ok(matches)
    }

    /// Encrypt the user's Accept/Decline decision. On Accept this generates
    /// the pair secret to store with the peer; the joiner's user must have
    /// confirmed the check code first.
    pub fn decide(&self, accepted: bool) -> R<HostDecision> {
        if accepted && !self.confirmed.load(Ordering::SeqCst) {
            return Err(state("the joiner hasn't confirmed the check code"));
        }
        let mut session = self
            .session
            .lock()
            .expect("poisoned")
            .take()
            .ok_or_else(|| state("no session"))?;
        if accepted {
            let (message, secret) = pairing::seal_accept(&mut session)?;
            Ok(HostDecision {
                message,
                pair_secret: Some(secret.to_vec()),
            })
        } else {
            Ok(HostDecision {
                message: pairing::seal_decline(&mut session)?,
                pair_secret: None,
            })
        }
    }
}

/// The phone that scanned the QR code.
#[derive(uniffi::Object)]
pub struct PairingJoiner {
    joiner: Mutex<Option<pairing::PairingJoiner>>,
    joined: Mutex<Option<pairing::PairingJoined>>,
    session: Mutex<Option<Session>>,
    first_message: Vec<u8>,
}

/// The host's `PairReveal`, to send at once, plus the tentative peer.
#[derive(uniffi::Record)]
pub struct PairingReply {
    pub message: Vec<u8>,
    pub peer: PairingCandidate,
}

#[uniffi::export]
impl PairingJoiner {
    #[uniffi::constructor]
    pub fn new(identity: Identity, invite_uri: String, hello: PeerHello) -> R<Arc<Self>> {
        let invite = PairingInvite::from_uri(&invite_uri)?;
        let (joiner, m1) = pairing::PairingJoiner::start(&identity.into_keypair()?, &invite, &(&hello).into())?;
        Ok(Arc::new(Self {
            joiner: Mutex::new(Some(joiner)),
            joined: Mutex::new(None),
            session: Mutex::new(None),
            first_message: m1,
        }))
    }

    /// Message 1, to send right after connecting.
    pub fn first_message(&self) -> Vec<u8> {
        self.first_message.clone()
    }

    /// Handle message 2; returns message 3.
    pub fn read_reply(&self, message: Vec<u8>) -> R<Vec<u8>> {
        let joiner = self
            .joiner
            .lock()
            .expect("poisoned")
            .take()
            .ok_or_else(|| state("joiner finished"))?;
        let (m3, joined) = joiner.read_reply(&message)?;
        *self.joined.lock().expect("poisoned") = Some(joined);
        Ok(m3)
    }

    /// Handle the host's answer to message 3. Show the check code and ask the
    /// user whether the other phone shows the same; do not store the peer yet.
    pub fn read_reveal(&self, ciphertext: Vec<u8>) -> R<PairingCandidate> {
        let joined = self
            .joined
            .lock()
            .expect("poisoned")
            .take()
            .ok_or_else(|| state("no handshake"))?;
        let (result, session) = joined.read_reveal(&ciphertext)?;
        *self.session.lock().expect("poisoned") = Some(session);
        Ok(result.into())
    }

    /// Encrypt this phone's user's answer about the check codes.
    pub fn confirm(&self, codes_match: bool) -> R<Vec<u8>> {
        let mut session = self.session.lock().expect("poisoned");
        let session = session.as_mut().ok_or_else(|| state("no session"))?;
        Ok(pairing::seal_confirm(session, codes_match)?)
    }

    /// Handle the host's decision. A non-null result means accepted: store
    /// the peer with this pair secret, if this phone's user confirmed the
    /// check code. Null means declined.
    pub fn read_decision(&self, ciphertext: Vec<u8>) -> R<Option<Vec<u8>>> {
        let mut session = self
            .session
            .lock()
            .expect("poisoned")
            .take()
            .ok_or_else(|| state("no session"))?;
        Ok(pairing::open_decision(&mut session, &ciphertext)?.map(|s| s.to_vec()))
    }
}

// ---------- sessions ----------

/// Kotlin's paired-peer table, queried when a peer connects.
#[uniffi::export(with_foreign)]
pub trait PeerStore: Send + Sync {
    /// The stored pair secret for `peer_static`, or null if not paired.
    fn pair_secret(&self, peer_static: Vec<u8>) -> Option<Vec<u8>>;

    /// The peer opens its session `number`. If that is higher than the last
    /// one stored for it, store it and return true, in one step; otherwise
    /// return false, and it gets no answer. Pairing starts again from 0.
    fn is_new_session(&self, peer_static: Vec<u8>, number: i64) -> bool;
}

/// An incoming message, decoded.
#[derive(uniffi::Enum)]
pub enum Incoming {
    Text {
        message_id: Vec<u8>,
        body: String,
        sent_at_ms: i64,
    },
    Ack {
        message_ids: Vec<Vec<u8>>,
    },
    Ping {
        nonce: u64,
    },
    Pong {
        nonce: u64,
    },
    Rekey,
    /// The other phone is closing the session; see `docs/protocol.md` for the reasons.
    Close {
        reason: String,
    },
    /// The other phone has deleted the pairing; it closes the session next.
    Unpair,
    /// Checked against the limits in `p2p_core::files`, like every file message.
    FileOffer {
        offer_id: Vec<u8>,
        name: String,
        size: u64,
        mime_type: String,
        blake3_hash: Vec<u8>,
        sent_at_ms: i64,
    },
    FileAccept {
        offer_id: Vec<u8>,
        resume_offset: u64,
    },
    FileReject {
        offer_id: Vec<u8>,
        reason: String,
    },
    FileChunk {
        offer_id: Vec<u8>,
        offset: u64,
        data: Vec<u8>,
    },
    FileDone {
        offer_id: Vec<u8>,
    },
    /// What the other phone's user has chosen for this one.
    Preferences {
        refuses_files: bool,
    },
    /// Messages that have no place in a session (`Hello`, `PairDecision`), or
    /// that a newer build added.
    Other,
}

impl From<Envelope> for Incoming {
    fn from(e: Envelope) -> Self {
        match e.body {
            Some(Body::Text(t)) => Self::Text {
                message_id: t.message_id,
                body: t.body,
                sent_at_ms: t.sent_at_ms,
            },
            Some(Body::Ack(a)) => Self::Ack {
                message_ids: a.message_ids,
            },
            Some(Body::Ping(p)) => Self::Ping { nonce: p.nonce },
            Some(Body::Pong(p)) => Self::Pong { nonce: p.nonce },
            Some(Body::Rekey(_)) => Self::Rekey,
            Some(Body::Close(c)) => Self::Close { reason: c.reason },
            Some(Body::Unpair(_)) => Self::Unpair,
            Some(Body::FileOffer(o)) => Self::FileOffer {
                offer_id: o.offer_id,
                name: o.name,
                size: o.size,
                mime_type: o.mime_type,
                blake3_hash: o.blake3_hash,
                sent_at_ms: o.sent_at_ms,
            },
            Some(Body::FileAccept(a)) => Self::FileAccept {
                offer_id: a.offer_id,
                resume_offset: a.resume_offset,
            },
            Some(Body::FileReject(r)) => Self::FileReject {
                offer_id: r.offer_id,
                reason: r.reason,
            },
            Some(Body::FileChunk(c)) => Self::FileChunk {
                offer_id: c.offer_id,
                offset: c.offset,
                data: c.data,
            },
            Some(Body::FileDone(d)) => Self::FileDone { offer_id: d.offer_id },
            Some(Body::Preferences(p)) => Self::Preferences {
                refuses_files: p.refuses_files,
            },
            _ => Self::Other,
        }
    }
}

/// Connecting side of a session handshake.
#[derive(uniffi::Object)]
pub struct SessionInitiator {
    inner: Mutex<Option<session::SessionInitiator>>,
    first_message: Vec<u8>,
}

#[uniffi::export]
impl SessionInitiator {
    /// `number` must be higher than for any session started with this peer
    /// since pairing: raise the stored one first. The first is 1.
    #[uniffi::constructor]
    pub fn new(
        identity: Identity,
        peer_static: Vec<u8>,
        pair_secret: Vec<u8>,
        number: i64,
        hello: PeerHello,
    ) -> R<Arc<Self>> {
        let pair_secret = Zeroizing::new(pair_secret);
        let secret = Zeroizing::new(key32(&pair_secret, "pair secret")?);
        let (init, m1) = session::SessionInitiator::start(
            &identity.into_keypair()?,
            &key32(&peer_static, "peer key")?,
            &secret,
            number.try_into().map_err(|_| state("session number out of range"))?,
            &(&hello).into(),
        )?;
        Ok(Arc::new(Self {
            inner: Mutex::new(Some(init)),
            first_message: m1,
        }))
    }

    pub fn first_message(&self) -> Vec<u8> {
        self.first_message.clone()
    }

    pub fn read_reply(&self, message: Vec<u8>) -> R<Arc<SecureSession>> {
        let init = self
            .inner
            .lock()
            .expect("poisoned")
            .take()
            .ok_or_else(|| state("initiator finished"))?;
        let (session, hello) = init.read_reply(&message)?;
        Ok(Arc::new(SecureSession::new(session, hello.into())))
    }
}

/// Result of accepting an incoming connection.
#[derive(uniffi::Record)]
pub struct AcceptedSession {
    /// Message 2, to send back framed.
    pub reply: Vec<u8>,
    pub session: Arc<SecureSession>,
}

/// Accept an incoming session's first message.
#[uniffi::export]
pub fn accept_session(
    identity: Identity,
    message: Vec<u8>,
    hello: PeerHello,
    peers: Arc<dyn PeerStore>,
) -> R<AcceptedSession> {
    let lookup = |pk: &[u8; 32]| {
        peers
            .pair_secret(pk.to_vec())
            .map(Zeroizing::new)
            .and_then(|s| <[u8; 32]>::try_from(s.as_slice()).ok())
            .map(Zeroizing::new)
    };
    let is_new = |pk: &[u8; 32], number: u64| {
        i64::try_from(number).is_ok_and(|number| peers.is_new_session(pk.to_vec(), number))
    };
    let accepted = session::respond(&identity.into_keypair()?, &message, &(&hello).into(), lookup, is_new)?;
    Ok(AcceptedSession {
        reply: accepted.reply,
        session: Arc::new(SecureSession::new(accepted.session, accepted.peer_hello.into())),
    })
}

/// An established session.
#[derive(uniffi::Object)]
pub struct SecureSession {
    inner: Mutex<Session>,
    peer_hello: PeerHello,
}

impl SecureSession {
    fn new(session: Session, peer_hello: PeerHello) -> Self {
        Self {
            inner: Mutex::new(session),
            peer_hello,
        }
    }

    fn seal(&self, body: Body) -> R<Vec<u8>> {
        Ok(self
            .inner
            .lock()
            .expect("poisoned")
            .seal(&Envelope { body: Some(body) })?)
    }
}

#[uniffi::export]
impl SecureSession {
    pub fn peer_static(&self) -> Vec<u8> {
        self.inner.lock().expect("poisoned").peer_static().to_vec()
    }

    pub fn peer_hello(&self) -> PeerHello {
        self.peer_hello.clone()
    }

    pub fn seal_text(&self, message_id: Vec<u8>, body: String, sent_at_ms: i64) -> R<Vec<u8>> {
        self.seal_checked(Body::Text(proto::Text {
            message_id,
            body,
            sent_at_ms,
        }))
    }

    pub fn seal_ack(&self, message_ids: Vec<Vec<u8>>) -> R<Vec<u8>> {
        self.seal_checked(Body::Ack(proto::Ack { message_ids }))
    }

    pub fn seal_ping(&self, nonce: u64) -> R<Vec<u8>> {
        self.seal(Body::Ping(proto::Ping { nonce }))
    }

    pub fn seal_pong(&self, nonce: u64) -> R<Vec<u8>> {
        self.seal(Body::Pong(proto::Pong { nonce }))
    }

    /// Rotates the outgoing key after sealing; send it before anything else.
    pub fn seal_rekey(&self) -> R<Vec<u8>> {
        self.seal(Body::Rekey(proto::Rekey {}))
    }

    /// Send this, then close. `reason` is at most 255 bytes
    /// (`p2p_core::session::MAX_CLOSE_REASON_BYTES`).
    pub fn seal_close(&self, reason: String) -> R<Vec<u8>> {
        self.seal_checked(Body::Close(proto::Close { reason }))
    }

    /// This phone has deleted the pairing. Send this, then close.
    pub fn seal_unpair(&self) -> R<Vec<u8>> {
        self.seal(Body::Unpair(proto::Unpair {}))
    }

    /// Tell the other phone whether this one's user refuses files from it.
    pub fn seal_preferences(&self, refuses_files: bool) -> R<Vec<u8>> {
        self.seal(Body::Preferences(proto::Preferences { refuses_files }))
    }

    pub fn seal_file_offer(
        &self,
        offer_id: Vec<u8>,
        name: String,
        size: u64,
        mime_type: String,
        blake3_hash: Vec<u8>,
        sent_at_ms: i64,
    ) -> R<Vec<u8>> {
        self.seal_checked(Body::FileOffer(proto::FileOffer {
            offer_id,
            name,
            size,
            mime_type,
            blake3_hash,
            sent_at_ms,
        }))
    }

    pub fn seal_file_accept(&self, offer_id: Vec<u8>, resume_offset: u64) -> R<Vec<u8>> {
        self.seal_checked(Body::FileAccept(proto::FileAccept {
            offer_id,
            resume_offset,
        }))
    }

    pub fn seal_file_reject(&self, offer_id: Vec<u8>, reason: String) -> R<Vec<u8>> {
        self.seal_checked(Body::FileReject(proto::FileReject { offer_id, reason }))
    }

    /// `data` is at most 60 KiB (`p2p_core::files::MAX_CHUNK`).
    pub fn seal_file_chunk(&self, offer_id: Vec<u8>, offset: u64, data: Vec<u8>) -> R<Vec<u8>> {
        self.seal_checked(Body::FileChunk(proto::FileChunk { offer_id, offset, data }))
    }

    pub fn seal_file_done(&self, offer_id: Vec<u8>) -> R<Vec<u8>> {
        self.seal_checked(Body::FileDone(proto::FileDone { offer_id }))
    }

    pub fn should_rekey(&self) -> bool {
        self.inner.lock().expect("poisoned").should_rekey()
    }

    /// Decrypt one received frame payload. A message outside the limits
    /// (`p2p_core::session::check`) is an error, like any other malformed one.
    pub fn open(&self, ciphertext: Vec<u8>) -> R<Incoming> {
        let envelope = self.inner.lock().expect("poisoned").open(&ciphertext)?;
        if let Some(body) = &envelope.body {
            session::check(body)?;
        }
        Ok(envelope.into())
    }
}

impl SecureSession {
    /// Never send what the other phone would refuse.
    fn seal_checked(&self, body: Body) -> R<Vec<u8>> {
        session::check(&body)?;
        self.seal(body)
    }
}

// ---------- files ----------

/// BLAKE3-256 over a file, fed in pieces of any size.
#[derive(uniffi::Object, Default)]
pub struct FileHasher {
    inner: Mutex<files::FileHasher>,
}

#[uniffi::export]
impl FileHasher {
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::new(Self::default())
    }

    pub fn update(&self, bytes: Vec<u8>) {
        self.inner.lock().expect("poisoned").update(&bytes);
    }

    /// The 32-byte hash of everything given so far.
    pub fn finish(&self) -> Vec<u8> {
        self.inner.lock().expect("poisoned").finish().to_vec()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    struct OnePeer(Vec<u8>, Vec<u8>);
    impl PeerStore for OnePeer {
        fn pair_secret(&self, peer_static: Vec<u8>) -> Option<Vec<u8>> {
            (peer_static == self.0).then(|| self.1.clone())
        }

        fn is_new_session(&self, _: Vec<u8>, number: i64) -> bool {
            number == 1
        }
    }

    fn hello(name: &str) -> PeerHello {
        PeerHello {
            display_name: name.into(),
            device_model: "test".into(),
            protocol_version: 1,
        }
    }

    #[test]
    fn ffi_pair_then_chat() {
        let ann = generate_identity().unwrap();
        let bob = generate_identity().unwrap();
        let ann_pub = ann.public_key.clone();
        let bob_pub = bob.public_key.clone();
        let bob_again = Identity {
            public_key: bob.public_key.clone(),
            private_key: bob.private_key.clone(),
        };
        let ann_again = Identity {
            public_key: ann.public_key.clone(),
            private_key: ann.private_key.clone(),
        };

        let hotspot = WifiHotspot {
            ssid: "AndroidShare_7".into(),
            passphrase: "x7k2m9p4q8w3e5r".into(),
            security: WifiSecurity::Wpa2,
        };
        let host = PairingHost::new(
            ann,
            vec!["10.0.0.2".into()],
            4000,
            hello("Ann"),
            Some(hotspot.clone()),
            Some(47470),
        )
        .unwrap();
        let info = parse_invite(host.invite_uri()).unwrap();
        assert_eq!(info.host_name, "Ann");
        let got = info.hotspot.expect("hotspot");
        assert_eq!(
            (got.ssid, got.passphrase, got.security),
            (hotspot.ssid, hotspot.passphrase, hotspot.security)
        );
        assert_eq!(info.session_port, Some(47470));
        let bad = WifiHotspot {
            ssid: String::new(),
            passphrase: "secret12".into(),
            security: WifiSecurity::Wpa2,
        };
        let none = generate_identity().unwrap();
        assert!(PairingHost::new(none, vec!["10.0.0.2".into()], 4000, hello("Ann"), Some(bad), None).is_err());
        let joiner = PairingJoiner::new(bob, host.invite_uri(), hello("Bob")).unwrap();
        let m2 = host.read_first(joiner.first_message()).unwrap();
        let m3 = joiner.read_reply(m2).unwrap();
        let reply = host.read_final(m3).unwrap();
        let joiner_view = joiner.read_reveal(reply.message).unwrap();
        assert_eq!(reply.peer.check_code, joiner_view.check_code);
        // The host can't accept before the joiner's user has confirmed.
        assert!(host.decide(true).is_err());
        assert!(host.read_confirm(joiner.confirm(true).unwrap()).unwrap());
        let decision = host.decide(true).unwrap();
        let host_secret = decision.pair_secret.expect("accepted");
        let joiner_secret = joiner.read_decision(decision.message).unwrap().expect("accepted");
        assert_eq!(host_secret, joiner_secret);

        let init = SessionInitiator::new(bob_again, ann_pub, joiner_secret, 1, hello("Bob")).unwrap();
        let store = Arc::new(OnePeer(bob_pub, host_secret));
        let acc = accept_session(ann_again, init.first_message(), hello("Ann"), store).unwrap();
        let bob_session = init.read_reply(acc.reply).unwrap();
        assert_eq!(bob_session.peer_hello().display_name, "Ann");

        let c = bob_session.seal_text(vec![1; 16], "hi Ann".into(), 5).unwrap();
        match acc.session.open(c).unwrap() {
            Incoming::Text { body, .. } => assert_eq!(body, "hi Ann"),
            _ => panic!("expected text"),
        }

        // A file, in one chunk.
        let hasher = FileHasher::new();
        hasher.update(b"file bytes".to_vec());
        let hash = hasher.finish();
        let offer = bob_session
            .seal_file_offer(vec![2; 16], "a.txt".into(), 10, "text/plain".into(), hash.clone(), 6)
            .unwrap();
        match acc.session.open(offer).unwrap() {
            Incoming::FileOffer {
                name,
                size,
                blake3_hash,
                sent_at_ms,
                ..
            } => {
                assert_eq!((name.as_str(), size, sent_at_ms), ("a.txt", 10, 6));
                assert_eq!(blake3_hash, hash);
            }
            _ => panic!("expected an offer"),
        }
        let accept = acc.session.seal_file_accept(vec![2; 16], 0).unwrap();
        assert!(matches!(
            bob_session.open(accept).unwrap(),
            Incoming::FileAccept { resume_offset: 0, .. }
        ));
        let chunk = bob_session
            .seal_file_chunk(vec![2; 16], 0, b"file bytes".to_vec())
            .unwrap();
        match acc.session.open(chunk).unwrap() {
            Incoming::FileChunk { offset, data, .. } => assert_eq!((offset, data.as_slice()), (0, &b"file bytes"[..])),
            _ => panic!("expected a chunk"),
        }
        let done = bob_session.seal_file_done(vec![2; 16]).unwrap();
        assert!(matches!(acc.session.open(done).unwrap(), Incoming::FileDone { .. }));

        // Nothing over the limits goes out.
        assert!(
            bob_session
                .seal_file_chunk(vec![2; 16], 0, vec![0; files::MAX_CHUNK + 1])
                .is_err()
        );
        assert!(bob_session.seal_file_done(vec![2; 15]).is_err());
    }
}
