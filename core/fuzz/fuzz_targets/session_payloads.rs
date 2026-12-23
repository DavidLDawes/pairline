// SPDX-License-Identifier: MPL-2.0
#![no_main]
// Session handshakes with a paired but hostile peer. Random bytes never get
// past Noise's authentication, so put them inside a genuine message 1, with and
// without a valid proof in front of the Hello, to reach the ML-KEM and Hello
// parsing. Then feed them to the initiator as a reply.
use std::sync::LazyLock;

use libfuzzer_sys::fuzz_target;
use p2p_core::keys::{StaticKeypair, derive};
use p2p_core::proto::Hello;
use p2p_core::session::{SESSION_PROLOGUE, SessionInitiator, respond};

static KEYS: LazyLock<[StaticKeypair; 2]> = LazyLock::new(|| std::array::from_fn(|_| StaticKeypair::generate().unwrap()));

/// ML-KEM public key and session number, which the proof covers.
const PROVEN: usize = 1568 + 8;

fuzz_target!(|data: &[u8]| {
    let [me, peer] = &*KEYS;
    let hello = Hello::default();

    receive(me, peer, data, &hello);
    if let Some((proven, rest)) = data.split_at_checked(PROVEN) {
        let (kem, number) = proven.split_at(1568);
        let label = [&b"pairline-session-v3 start"[..], &peer.public[..], number, kem].concat();
        let proof = derive(&[3; 32], &label);
        receive(me, peer, &[proven, proof.as_ref(), rest].concat(), &hello);
    }

    let (initiator, _) = SessionInitiator::start(me, &peer.public, &[3; 32], 1, &hello).unwrap();
    assert!(initiator.read_reply(data).is_err());
});

/// Give `me` a message 1 from `peer` with this payload.
fn receive(me: &StaticKeypair, peer: &StaticKeypair, payload: &[u8], hello: &Hello) {
    let mut hs = snow::Builder::new("Noise_IKpsk2_25519_ChaChaPoly_BLAKE2s".parse().unwrap())
        .local_private_key(peer.private_bytes())
        .unwrap()
        .remote_public_key(&me.public)
        .unwrap()
        .prologue(SESSION_PROLOGUE)
        .unwrap()
        .build_initiator()
        .unwrap();
    let mut msg1 = vec![0u8; 65_535];
    if let Ok(n) = hs.write_message(payload, &mut msg1) {
        let _ = respond(me, &msg1[..n], hello, |_| Some([3; 32].into()), |_, _| true);
    }
}
