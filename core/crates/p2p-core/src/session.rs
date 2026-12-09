// SPDX-License-Identifier: MPL-2.0
//
//! Sessions between already-paired peers.
//!
//! Every connection runs `Noise_IKpsk2_25519_ChaChaPoly_BLAKE2s` (the
//! WireGuard pattern) with the pairing's `pair_secret` as PSK, then switches
//! to an encrypted transport. Each session has fresh ephemeral keys, so it is
//! forward secret.
//!
//! ```text
//!   initiator -> responder : e, es, s, ss      (initiator Hello)
//!   responder -> initiator : e, ee, se, psk    (responder Hello)
//! ```
//!
//! The responder learns the initiator's static key from message 1, looks up
//! its pair secret, and only then sets the PSK.

use prost::Message;
use zeroize::Zeroizing;

use crate::keys::{KEY_LEN, StaticKeypair};
use crate::proto::{Envelope, Hello, envelope::Body};
use crate::{Error, Result, SUITE};

/// Noise prologue for sessions; bump on breaking changes.
pub const SESSION_PROLOGUE: &[u8] = b"pairline-session-v1";

/// Noise authentication tag length.
const TAG_LEN: usize = 16;
const MAX_NOISE_MSG: usize = 65_535;

/// Largest encoded `Envelope` that fits in one transport message.
pub const MAX_PLAINTEXT: usize = MAX_NOISE_MSG - TAG_LEN;

/// Send a `Rekey` after this many messages in one direction...
pub const REKEY_AFTER_MESSAGES: u64 = 1 << 20;
/// ...or this many plaintext bytes, whichever comes first.
pub const REKEY_AFTER_BYTES: u64 = 1 << 30;

fn pattern() -> Result<snow::params::NoiseParams> {
    format!("Noise_IKpsk2_{SUITE}").parse().map_err(Error::Noise)
}

/// Connecting side of a session handshake.
pub struct SessionInitiator {
    hs: snow::HandshakeState,
}

impl SessionInitiator {
    /// Begin a session with a paired peer; returns message 1 to send.
    pub fn start(
        identity: &StaticKeypair,
        peer_static: &[u8; KEY_LEN],
        pair_secret: &[u8; 32],
        hello: &Hello,
    ) -> Result<(Self, Vec<u8>)> {
        let mut hs = snow::Builder::new(pattern()?)
            .local_private_key(identity.private_bytes())?
            .remote_public_key(peer_static)?
            .psk(2, pair_secret)?
            .prologue(SESSION_PROLOGUE)?
            .build_initiator()?;
        let mut out = vec![0u8; MAX_NOISE_MSG];
        let n = hs.write_message(&hello.encode_to_vec(), &mut out)?;
        out.truncate(n);
        Ok((Self { hs }, out))
    }

    /// Handle the responder's reply; returns the live session and its Hello.
    pub fn read_reply(mut self, msg2: &[u8]) -> Result<(Session, Hello)> {
        let mut buf = vec![0u8; MAX_NOISE_MSG];
        let n = self.hs.read_message(msg2, &mut buf)?;
        let peer_hello = Hello::decode(&buf[..n])?;
        let peer_static = remote_static(&self.hs)?;
        Ok((Session::new(self.hs.into_transport_mode()?, peer_static), peer_hello))
    }
}

/// Accepted connection after a successful [`respond`].
pub struct Accepted {
    /// Message 2 to send back.
    pub reply: Vec<u8>,
    pub session: Session,
    pub peer_hello: Hello,
}

/// Accept an incoming session.
///
/// `lookup` maps the initiator's static key to its pair secret. Unknown keys
/// return [`Error::UnknownPeer`]; the caller should close the socket without
/// replying.
pub fn respond(
    identity: &StaticKeypair,
    msg1: &[u8],
    hello: &Hello,
    lookup: impl FnOnce(&[u8; KEY_LEN]) -> Option<Zeroizing<[u8; 32]>>,
) -> Result<Accepted> {
    let mut hs = snow::Builder::new(pattern()?)
        .local_private_key(identity.private_bytes())?
        .prologue(SESSION_PROLOGUE)?
        .build_responder()?;
    let mut buf = vec![0u8; MAX_NOISE_MSG];
    let n = hs.read_message(msg1, &mut buf)?;
    let peer_static = remote_static(&hs)?;
    let psk = lookup(&peer_static).ok_or(Error::UnknownPeer)?;
    hs.set_psk(2, psk.as_ref())?;
    let peer_hello = Hello::decode(&buf[..n])?;

    let mut reply = vec![0u8; MAX_NOISE_MSG];
    let m = hs.write_message(&hello.encode_to_vec(), &mut reply)?;
    reply.truncate(m);
    Ok(Accepted {
        reply,
        session: Session::new(hs.into_transport_mode()?, peer_static),
        peer_hello,
    })
}

fn remote_static(hs: &snow::HandshakeState) -> Result<[u8; KEY_LEN]> {
    hs.get_remote_static()
        .ok_or(Error::State("no remote static"))?
        .try_into()
        .map_err(|_| Error::State("remote static length"))
}

/// An established, encrypted session.
pub struct Session {
    ts: snow::TransportState,
    peer_static: [u8; KEY_LEN],
    sent_msgs: u64,
    sent_bytes: u64,
}

impl Session {
    pub(crate) fn new(ts: snow::TransportState, peer_static: [u8; KEY_LEN]) -> Self {
        Self {
            ts,
            peer_static,
            sent_msgs: 0,
            sent_bytes: 0,
        }
    }

    /// The authenticated peer's static key.
    pub fn peer_static(&self) -> &[u8; KEY_LEN] {
        &self.peer_static
    }

    /// Encrypt one envelope. Frame the result with
    /// [`crate::framing::encode_frame`] before writing it to the socket.
    ///
    /// Sending a `Rekey` envelope rotates the outgoing key right after it.
    pub fn seal(&mut self, envelope: &Envelope) -> Result<Vec<u8>> {
        let plaintext = Zeroizing::new(envelope.encode_to_vec());
        if plaintext.len() > MAX_PLAINTEXT {
            return Err(Error::TooLarge(plaintext.len()));
        }
        let mut out = vec![0u8; plaintext.len() + TAG_LEN];
        let n = self.ts.write_message(&plaintext, &mut out)?;
        out.truncate(n);
        if matches!(envelope.body, Some(Body::Rekey(_))) {
            self.ts.rekey_outgoing();
            self.sent_msgs = 0;
            self.sent_bytes = 0;
        } else {
            self.sent_msgs += 1;
            self.sent_bytes += plaintext.len() as u64;
        }
        Ok(out)
    }

    /// Decrypt one frame payload. Receiving a `Rekey` envelope rotates the
    /// incoming key right after it.
    pub fn open(&mut self, ciphertext: &[u8]) -> Result<Envelope> {
        let mut buf = Zeroizing::new(vec![0u8; ciphertext.len()]);
        let n = self.ts.read_message(ciphertext, &mut buf)?;
        let envelope = Envelope::decode(&buf[..n])?;
        if matches!(envelope.body, Some(Body::Rekey(_))) {
            self.ts.rekey_incoming();
        }
        Ok(envelope)
    }

    /// True when the caller should send a `Rekey` envelope next.
    pub fn should_rekey(&self) -> bool {
        self.sent_msgs >= REKEY_AFTER_MESSAGES || self.sent_bytes >= REKEY_AFTER_BYTES
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::proto::{Rekey, Text};

    fn hello(name: &str) -> Hello {
        Hello {
            protocol_version: crate::PROTOCOL_VERSION,
            display_name: name.into(),
            ..Default::default()
        }
    }

    fn text(body: &str) -> Envelope {
        Envelope {
            body: Some(Body::Text(Text {
                message_id: vec![1; 16],
                body: body.into(),
                sent_at_ms: 1,
            })),
        }
    }

    fn connect() -> (Session, Session) {
        let a = StaticKeypair::generate().unwrap();
        let b = StaticKeypair::generate().unwrap();
        let secret = [42u8; 32];
        let (init, m1) = SessionInitiator::start(&a, &b.public, &secret, &hello("A")).unwrap();
        let acc = respond(&b, &m1, &hello("B"), |k| {
            (k == &a.public).then(|| Zeroizing::new(secret))
        })
        .unwrap();
        assert_eq!(acc.peer_hello.display_name, "A");
        let (sa, hb) = init.read_reply(&acc.reply).unwrap();
        assert_eq!(hb.display_name, "B");
        assert_eq!(sa.peer_static(), &b.public);
        assert_eq!(acc.session.peer_static(), &a.public);
        (sa, acc.session)
    }

    #[test]
    fn messages_flow_both_ways() {
        let (mut a, mut b) = connect();
        let c = a.seal(&text("hi")).unwrap();
        assert_eq!(b.open(&c).unwrap(), text("hi"));
        let c = b.seal(&text("hello back")).unwrap();
        assert_eq!(a.open(&c).unwrap(), text("hello back"));
    }

    #[test]
    fn rekey_keeps_both_sides_in_step() {
        let (mut a, mut b) = connect();
        let rekey = Envelope {
            body: Some(Body::Rekey(Rekey {})),
        };
        let c = a.seal(&rekey).unwrap();
        b.open(&c).unwrap();
        let c = a.seal(&text("after rekey")).unwrap();
        assert_eq!(b.open(&c).unwrap(), text("after rekey"));
    }

    #[test]
    fn tampered_ciphertext_is_rejected() {
        let (mut a, mut b) = connect();
        let mut c = a.seal(&text("hi")).unwrap();
        c[0] ^= 1;
        assert!(b.open(&c).is_err());
    }

    #[test]
    fn unknown_peer_is_rejected() {
        let a = StaticKeypair::generate().unwrap();
        let b = StaticKeypair::generate().unwrap();
        let (_init, m1) = SessionInitiator::start(&a, &b.public, &[1u8; 32], &hello("A")).unwrap();
        let err = respond(&b, &m1, &hello("B"), |_| None).err().unwrap();
        assert!(matches!(err, Error::UnknownPeer));
    }

    #[test]
    fn wrong_pair_secret_fails() {
        let a = StaticKeypair::generate().unwrap();
        let b = StaticKeypair::generate().unwrap();
        let (init, m1) = SessionInitiator::start(&a, &b.public, &[1u8; 32], &hello("A")).unwrap();
        let acc = respond(&b, &m1, &hello("B"), |_| Some(Zeroizing::new([2u8; 32]))).unwrap();
        assert!(init.read_reply(&acc.reply).is_err());
    }
}
