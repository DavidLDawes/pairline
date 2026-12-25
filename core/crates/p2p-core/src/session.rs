// SPDX-License-Identifier: MPL-2.0
//
//! Sessions between already-paired peers.
//!
//! Every connection runs `Noise_IKpsk2_25519_ChaChaPoly_BLAKE2s` (the
//! WireGuard pattern), then switches to an encrypted transport. The PSK mixes
//! the pairing's `pair_secret` with a fresh ML-KEM-1024 secret (see
//! `hybrid`). Each session has fresh ephemeral keys of both kinds, so it is
//! forward secret, also against a later break of X25519.
//!
//! ```text
//!   initiator -> responder : e, es, s, ss      (ML-KEM public key, session number,
//!                                               proof, initiator Hello)
//!   responder -> initiator : ML-KEM ciphertext, then
//!                            e, ee, se, psk    (responder Hello)
//! ```
//!
//! The responder learns the initiator's static key from message 1, looks up
//! its pair secret, and only then sets the PSK. The ciphertext travels in
//! front of message 2, because the initiator needs it to read that message.
//!
//! Message 1 can be recorded and sent again, and a reply to it would tell
//! anyone, anywhere, which phone this is. So it carries a number that the
//! initiator raises for every session, and the responder answers only one
//! higher than any before. The number comes with a proof made from the pair
//! secret, so recordings from an earlier pairing are worthless and both sides
//! start counting afresh when they pair again.

use prost::Message;
use zeroize::Zeroizing;

use crate::hybrid::{self, EphemeralKem, Purpose};
use crate::keys::{self, KEY_LEN, StaticKeypair};
use crate::proto::{Envelope, Hello, envelope::Body};
use crate::{Error, Result, SUITE};

/// Noise prologue for sessions; bump on breaking changes.
pub const SESSION_PROLOGUE: &[u8] = b"pairline-session-v3";

/// Length of the session number in message 1, big-endian.
const NUMBER_LEN: usize = 8;
/// Length of the proof that follows it.
const PROOF_LEN: usize = 32;
/// Highest session number: what fits a signed 64-bit database column.
pub const MAX_SESSION_NUMBER: u64 = i64::MAX as u64;

/// What the proof in message 1 covers. The initiator's key is part of it, so
/// that its proof can't be sent back to it as someone else's.
fn proof_label(initiator: &[u8; KEY_LEN], number: u64, kem_public: &[u8]) -> Vec<u8> {
    [
        &b"pairline-session-v3 start"[..],
        initiator,
        &number.to_be_bytes(),
        kem_public,
    ]
    .concat()
}

/// Noise authentication tag length.
const TAG_LEN: usize = 16;
const MAX_NOISE_MSG: usize = 65_535;

/// Largest encoded `Envelope` that fits in one transport message.
pub const MAX_PLAINTEXT: usize = MAX_NOISE_MSG - TAG_LEN;

/// Longest `Close` reason, in UTF-8 bytes.
pub const MAX_CLOSE_REASON_BYTES: usize = 255;

/// Length of a message ID: a UUIDv7.
pub const MESSAGE_ID_LEN: usize = 16;
/// Most message IDs in one `Ack`.
pub const MAX_ACK_IDS: usize = 64;

/// Check a session message against its limits (docs/protocol.md, "Transport"
/// and "Files"). Messages without limits pass.
pub fn check(body: &Body) -> Result<()> {
    let ensure = |ok: bool, what| if ok { Ok(()) } else { Err(Error::Malformed(what)) };
    match body {
        Body::Text(t) => ensure(t.message_id.len() == MESSAGE_ID_LEN, "message ID must be 16 bytes"),
        Body::Ack(a) => {
            ensure(a.message_ids.len() <= MAX_ACK_IDS, "too many message IDs in one Ack")?;
            ensure(
                a.message_ids.iter().all(|id| id.len() == MESSAGE_ID_LEN),
                "message ID must be 16 bytes",
            )
        }
        Body::Close(c) => ensure(c.reason.len() <= MAX_CLOSE_REASON_BYTES, "close reason too long"),
        _ => crate::files::check(body),
    }
}

/// Send a `Rekey` after this many messages in one direction...
pub const REKEY_AFTER_MESSAGES: u64 = 1 << 20;
/// ...or this many plaintext bytes, whichever comes first.
pub const REKEY_AFTER_BYTES: u64 = 1 << 30;

pub(crate) fn pattern() -> Result<snow::params::NoiseParams> {
    format!("Noise_IKpsk2_{SUITE}").parse().map_err(Error::Noise)
}

/// Connecting side of a session handshake.
pub struct SessionInitiator {
    hs: snow::HandshakeState,
    kem: EphemeralKem,
    pair_secret: Zeroizing<[u8; 32]>,
}

impl SessionInitiator {
    /// Begin a session with a paired peer; returns message 1 to send.
    ///
    /// `number` must be higher than for any session started with this peer
    /// since they paired, whether or not it came about: store it first. The
    /// first is 1.
    pub fn start(
        identity: &StaticKeypair,
        peer_static: &[u8; KEY_LEN],
        pair_secret: &[u8; 32],
        number: u64,
        hello: &Hello,
    ) -> Result<(Self, Vec<u8>)> {
        if number == 0 || number > MAX_SESSION_NUMBER {
            return Err(Error::State("session number out of range"));
        }
        let mut hs = snow::Builder::new(pattern()?)
            .local_private_key(identity.private_bytes())?
            .remote_public_key(peer_static)?
            .prologue(SESSION_PROLOGUE)?
            .build_initiator()?;
        let kem = EphemeralKem::generate()?;
        let proof = keys::derive(pair_secret, &proof_label(&identity.public, number, kem.public()));
        let payload = [
            kem.public(),
            &number.to_be_bytes(),
            proof.as_ref(),
            &hello.encode_to_vec(),
        ]
        .concat();
        let mut out = vec![0u8; MAX_NOISE_MSG];
        let n = hs.write_message(&payload, &mut out)?;
        out.truncate(n);
        let pair_secret = Zeroizing::new(*pair_secret);
        Ok((Self { hs, kem, pair_secret }, out))
    }

    /// Handle the responder's reply; returns the live session and its Hello.
    pub fn read_reply(mut self, reply: &[u8]) -> Result<(Session, Hello)> {
        let (ciphertext, msg2) = hybrid::split(reply, hybrid::CIPHERTEXT_LEN)?;
        let psk = self.kem.finish(Purpose::Session, &self.pair_secret, ciphertext)?;
        self.hs.set_psk(2, psk.as_ref())?;
        let mut buf = vec![0u8; MAX_NOISE_MSG];
        let n = self.hs.read_message(msg2, &mut buf)?;
        let peer_hello = Hello::decode(&buf[..n])?;
        let peer_static = remote_static(&self.hs)?;
        Ok((Session::new(self.hs.into_transport_mode()?, peer_static), peer_hello))
    }
}

/// Accepted connection after a successful [`respond`].
pub struct Accepted {
    /// The reply to send back: ML-KEM ciphertext and message 2, in one frame.
    pub reply: Vec<u8>,
    pub session: Session,
    pub peer_hello: Hello,
}

/// Accept an incoming session.
///
/// `lookup` maps the initiator's static key to its pair secret. `is_new` gets
/// that key and the session number: if it is higher than the last one stored
/// for this peer, it stores it and returns true, in one step. Pairing again
/// sets the stored one back to 0.
///
/// After any error the caller should close the socket without replying, at a
/// time that doesn't depend on how long this took: a message meant for another
/// phone fails sooner than a repeat ([`Error::Replayed`]) or one with another
/// secret ([`Error::UnknownPeer`]), and all should look the same from outside.
pub fn respond(
    identity: &StaticKeypair,
    msg1: &[u8],
    hello: &Hello,
    lookup: impl FnOnce(&[u8; KEY_LEN]) -> Option<Zeroizing<[u8; 32]>>,
    is_new: impl FnOnce(&[u8; KEY_LEN], u64) -> bool,
) -> Result<Accepted> {
    let mut hs = snow::Builder::new(pattern()?)
        .local_private_key(identity.private_bytes())?
        .prologue(SESSION_PROLOGUE)?
        .build_responder()?;
    let mut buf = vec![0u8; MAX_NOISE_MSG];
    let n = hs.read_message(msg1, &mut buf)?;
    let peer_static = remote_static(&hs)?;
    let pair_secret = lookup(&peer_static).ok_or(Error::UnknownPeer)?;
    let (kem_public, rest) = hybrid::split(&buf[..n], hybrid::PUBLIC_KEY_LEN)?;
    let (number, rest) = rest
        .split_first_chunk::<NUMBER_LEN>()
        .ok_or(Error::Malformed("session number missing"))?;
    let (proof, peer_hello) = rest
        .split_first_chunk::<PROOF_LEN>()
        .ok_or(Error::Malformed("proof missing"))?;
    let number = u64::from_be_bytes(*number);
    if !keys::is_derived(&pair_secret, &proof_label(&peer_static, number, kem_public), proof) {
        return Err(Error::UnknownPeer);
    }
    let peer_hello = Hello::decode(peer_hello)?;
    if number == 0 || number > MAX_SESSION_NUMBER || !is_new(&peer_static, number) {
        return Err(Error::Replayed);
    }
    let (mut reply, psk) = hybrid::respond(Purpose::Session, &pair_secret, kem_public)?;
    hs.set_psk(2, psk.as_ref())?;

    let start = reply.len();
    reply.resize(MAX_NOISE_MSG, 0);
    let m = hs.write_message(&hello.encode_to_vec(), &mut reply[start..])?;
    reply.truncate(start + m);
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

    #[test]
    fn message_ids_are_limited() {
        use crate::proto::Ack;
        let text = |n: usize| {
            Body::Text(Text {
                message_id: vec![1; n],
                body: "hi".into(),
                sent_at_ms: 1,
            })
        };
        assert!(check(&text(16)).is_ok());
        for n in [0, 15, 17, 60_000] {
            assert!(matches!(check(&text(n)), Err(Error::Malformed(_))), "{n} bytes");
        }
        let ack = |ids: usize, n: usize| {
            Body::Ack(Ack {
                message_ids: vec![vec![1; n]; ids],
            })
        };
        assert!(check(&ack(0, 0)).is_ok());
        assert!(check(&ack(MAX_ACK_IDS, 16)).is_ok());
        assert!(check(&ack(MAX_ACK_IDS + 1, 16)).is_err());
        assert!(check(&ack(1, 0)).is_err());
        assert!(check(&ack(1, 17)).is_err());
    }

    #[test]
    fn close_reasons_are_limited() {
        use crate::proto::{Close, Unpair};
        let close = |n: usize| Body::Close(Close { reason: "x".repeat(n) });
        assert!(check(&close(MAX_CLOSE_REASON_BYTES)).is_ok());
        assert!(matches!(
            check(&close(MAX_CLOSE_REASON_BYTES + 1)),
            Err(Error::Malformed(_))
        ));
        assert!(check(&Body::Unpair(Unpair {})).is_ok());
        // File messages are still checked.
        let reject = Body::FileReject(crate::proto::FileReject {
            offer_id: vec![0; 3],
            reason: String::new(),
        });
        assert!(check(&reject).is_err());
    }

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
        let (init, m1) = SessionInitiator::start(&a, &b.public, &secret, 7, &hello("A")).unwrap();
        let acc = respond(
            &b,
            &m1,
            &hello("B"),
            |k| (k == &a.public).then(|| Zeroizing::new(secret)),
            |k, number| k == &a.public && number == 7,
        )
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
        let (_init, m1) = SessionInitiator::start(&a, &b.public, &[1u8; 32], 1, &hello("A")).unwrap();
        let err = respond(&b, &m1, &hello("B"), |_| None, never).err().unwrap();
        assert!(matches!(err, Error::UnknownPeer));
    }

    #[test]
    fn wrong_pair_secret_fails() {
        let a = StaticKeypair::generate().unwrap();
        let b = StaticKeypair::generate().unwrap();
        let (_init, m1) = SessionInitiator::start(&a, &b.public, &[1u8; 32], 1, &hello("A")).unwrap();
        // No reply, and the number isn't stored: it could lock the real peer out.
        let result = respond(&b, &m1, &hello("B"), |_| Some(Zeroizing::new([2u8; 32])), never);
        assert!(matches!(result, Err(Error::UnknownPeer)));
    }

    /// For handshakes that must fail before the number counts.
    fn never(_: &[u8; KEY_LEN], _: u64) -> bool {
        panic!("the session number was used");
    }

    fn always(_: &[u8; KEY_LEN], _: u64) -> bool {
        true
    }

    #[test]
    fn repeated_and_older_first_messages_get_no_reply() {
        let a = StaticKeypair::generate().unwrap();
        let b = StaticKeypair::generate().unwrap();
        let start = |number| {
            SessionInitiator::start(&a, &b.public, &SECRET, number, &hello("A"))
                .unwrap()
                .1
        };
        let mut last = 0;
        let mut receive = |m1: &[u8]| {
            respond(&b, m1, &hello("B"), secret, |_, number| {
                let new = number > last;
                last = last.max(number);
                new
            })
        };
        let (first, second, late) = (start(1), start(2), start(3));
        assert!(receive(&first).is_ok());
        assert!(matches!(receive(&first), Err(Error::Replayed)));
        assert!(receive(&start(MAX_SESSION_NUMBER / 2)).is_ok());
        // Neither did these arrive before, but they are older.
        assert!(matches!(receive(&second), Err(Error::Replayed)));
        assert!(matches!(receive(&late), Err(Error::Replayed)));
        assert!(SessionInitiator::start(&a, &b.public, &SECRET, 0, &hello("A")).is_err());
        assert!(SessionInitiator::start(&a, &b.public, &SECRET, u64::MAX, &hello("A")).is_err());
    }

    /// Someone with only a phone's private key can read what is sent to it,
    /// the proof included, but not use it under another number or key.
    #[test]
    fn proofs_cannot_be_reused() {
        let a = StaticKeypair::generate().unwrap();
        let b = StaticKeypair::generate().unwrap();
        let kem = EphemeralKem::generate().unwrap();
        let payload = |number: u64, proof: &[u8; 32]| {
            [kem.public(), &number.to_be_bytes(), proof, &hello("A").encode_to_vec()].concat()
        };
        let proof = keys::derive(&SECRET, &proof_label(&a.public, 5, kem.public()));
        let good = message_1(&a, &b, SESSION_PROLOGUE, &payload(5, &proof));
        assert!(respond(&b, &good, &hello("B"), secret, always).is_ok());
        let renumbered = message_1(&a, &b, SESSION_PROLOGUE, &payload(6, &proof));
        assert!(matches!(
            respond(&b, &renumbered, &hello("B"), secret, never),
            Err(Error::UnknownPeer)
        ));
        // Sent back to its maker by whoever holds the other phone's key.
        let reflected = message_1(&b, &a, SESSION_PROLOGUE, &payload(5, &proof));
        assert!(matches!(
            respond(&a, &reflected, &hello("A"), secret, never),
            Err(Error::UnknownPeer)
        ));
    }

    /// Expected value computed with Python's `hashlib.blake2s`.
    #[test]
    fn proof_matches_independent_implementation() {
        let label = proof_label(&[1; 32], 258, &[2; hybrid::PUBLIC_KEY_LEN]);
        let proof = keys::derive(&[5; 32], &label);
        assert_eq!(
            keys::hex(&*proof),
            "0e381688a794a2141c315e149eb6e9d599688602f07ac517e5f2aacc88c680d1"
        );
        assert!(keys::is_derived(&[5; 32], &label, &proof));
        assert!(!keys::is_derived(&[6; 32], &label, &proof));
    }

    const SECRET: [u8; 32] = [42; 32];

    fn secret(_: &[u8; KEY_LEN]) -> Option<Zeroizing<[u8; 32]>> {
        Some(Zeroizing::new(SECRET))
    }

    /// Message 1 from a genuine peer, with any prologue and payload.
    fn message_1(a: &StaticKeypair, b: &StaticKeypair, prologue: &[u8], payload: &[u8]) -> Vec<u8> {
        let mut hs = snow::Builder::new(pattern().unwrap())
            .local_private_key(a.private_bytes())
            .unwrap()
            .remote_public_key(&b.public)
            .unwrap()
            .prologue(prologue)
            .unwrap()
            .build_initiator()
            .unwrap();
        let mut out = vec![0u8; MAX_NOISE_MSG];
        let n = hs.write_message(payload, &mut out).unwrap();
        out.truncate(n);
        out
    }

    #[test]
    fn handshake_sizes_match_the_spec() {
        let a = StaticKeypair::generate().unwrap();
        let b = StaticKeypair::generate().unwrap();
        let h = hello("A");
        let (_, m1) = SessionInitiator::start(&a, &b.public, &SECRET, 1, &h).unwrap();
        assert_eq!(m1.len(), 96 + 1568 + 8 + 32 + h.encoded_len());
        let acc = respond(&b, &m1, &h, secret, always).unwrap();
        assert_eq!(acc.reply.len(), 1568 + 48 + h.encoded_len());
    }

    #[test]
    fn tampered_reply_is_rejected() {
        let a = StaticKeypair::generate().unwrap();
        let b = StaticKeypair::generate().unwrap();
        // First and last byte of the ciphertext, then of message 2.
        for at in [0, 1567, 1568, usize::MAX] {
            let (init, m1) = SessionInitiator::start(&a, &b.public, &SECRET, 1, &hello("A")).unwrap();
            let mut reply = respond(&b, &m1, &hello("B"), secret, always).unwrap().reply;
            let at = at.min(reply.len() - 1);
            reply[at] ^= 1;
            assert!(init.read_reply(&reply).is_err(), "byte {at}");
        }
        for len in [0, 1567, 1568] {
            let (init, m1) = SessionInitiator::start(&a, &b.public, &SECRET, 1, &hello("A")).unwrap();
            let reply = respond(&b, &m1, &hello("B"), secret, always).unwrap().reply;
            assert!(init.read_reply(&reply[..len]).is_err(), "length {len}");
        }
    }

    #[test]
    fn ciphertext_from_another_handshake_is_rejected() {
        let a = StaticKeypair::generate().unwrap();
        let b = StaticKeypair::generate().unwrap();
        let reply = |m1: &[u8]| respond(&b, m1, &hello("B"), secret, always).unwrap().reply;
        let (init, m1) = SessionInitiator::start(&a, &b.public, &SECRET, 1, &hello("A")).unwrap();
        let mut mixed = reply(&m1);
        mixed[..1568].copy_from_slice(&reply(&m1)[..1568]);
        assert!(init.read_reply(&mixed).is_err());
    }

    #[test]
    fn missing_or_invalid_kem_key_is_rejected() {
        let a = StaticKeypair::generate().unwrap();
        let b = StaticKeypair::generate().unwrap();
        let plain_hello = hello("A").encode_to_vec();
        for payload in [
            plain_hello,
            vec![],
            vec![1; 1567],
            vec![1; 1568],
            vec![1; 1568 + 8 + 31],
        ] {
            let m1 = message_1(&a, &b, SESSION_PROLOGUE, &payload);
            let err = respond(&b, &m1, &hello("B"), secret, never).err().unwrap();
            assert!(matches!(err, Error::Malformed(_)), "{err}");
        }
        // A key that is no valid ML-KEM key, from a peer that knows the secret.
        let bad = [0xff; hybrid::PUBLIC_KEY_LEN];
        let proof = keys::derive(&SECRET, &proof_label(&a.public, 1, &bad));
        let payload = [&bad[..], &1u64.to_be_bytes(), proof.as_ref()].concat();
        let m1 = message_1(&a, &b, SESSION_PROLOGUE, &payload);
        let err = respond(&b, &m1, &hello("B"), secret, always).err().unwrap();
        assert!(matches!(err, Error::Malformed(_)), "{err}");
    }

    #[test]
    fn peers_of_older_versions_are_rejected() {
        let a = StaticKeypair::generate().unwrap();
        let b = StaticKeypair::generate().unwrap();
        for prologue in [&b"pairline-session-v1"[..], b"pairline-session-v2"] {
            let m1 = message_1(&a, &b, prologue, &hello("A").encode_to_vec());
            assert!(matches!(
                respond(&b, &m1, &hello("B"), secret, never),
                Err(Error::Noise(_))
            ));
        }
    }

    /// The ML-KEM secret has to matter: a responder that knows the pair
    /// secret but skips the KEM must not be able to complete a handshake.
    #[test]
    fn reply_without_the_kem_secret_is_rejected() {
        let a = StaticKeypair::generate().unwrap();
        let b = StaticKeypair::generate().unwrap();
        let (init, m1) = SessionInitiator::start(&a, &b.public, &SECRET, 1, &hello("A")).unwrap();
        let mut hs = snow::Builder::new(pattern().unwrap())
            .local_private_key(b.private_bytes())
            .unwrap()
            .psk(2, &SECRET)
            .unwrap()
            .prologue(SESSION_PROLOGUE)
            .unwrap()
            .build_responder()
            .unwrap();
        let mut buf = vec![0u8; MAX_NOISE_MSG];
        hs.read_message(&m1, &mut buf).unwrap();
        let mut reply = vec![0u8; MAX_NOISE_MSG];
        let n = hs
            .write_message(&hello("B").encode_to_vec(), &mut reply[1568..])
            .unwrap();
        reply.truncate(1568 + n);
        assert!(init.read_reply(&reply).is_err());
    }
}
