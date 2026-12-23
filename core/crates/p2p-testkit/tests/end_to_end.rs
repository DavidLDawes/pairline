// SPDX-License-Identifier: MPL-2.0
//
// Pair two devices, then reconnect them as a paired session and exchange
// messages, all through framed, re-chunked byte streams.

use p2p_core::keys::StaticKeypair;
use p2p_core::proto::{Envelope, Text, envelope::Body};
use p2p_core::session::{SessionInitiator, respond};
use p2p_testkit::{Pipe, hello, pair_in_memory};
use zeroize::Zeroizing;

fn text(body: &str) -> Envelope {
    Envelope {
        body: Some(Body::Text(Text {
            message_id: vec![7; 16],
            body: body.into(),
            sent_at_ms: 1_765_000_000_000,
        })),
    }
}

#[test]
fn pair_then_reconnect_and_chat() {
    for chunk in [1, 7, 4096] {
        let ann = StaticKeypair::generate().unwrap();
        let bob = StaticKeypair::generate().unwrap();
        let paired = pair_in_memory(&ann, &bob, chunk).unwrap();
        assert_eq!(paired.host.peer_static, bob.public);
        assert_eq!(paired.joiner.peer_static, ann.public);
        assert_eq!(*paired.host_secret, *paired.joiner_secret);

        // Later: Bob connects to Ann using what each stored at pairing.
        let mut to_ann = Pipe::new(chunk);
        let mut to_bob = Pipe::new(chunk);
        let bob_secret = paired.joiner_secret.clone();
        let (init, m1) = SessionInitiator::start(&bob, &ann.public, &bob_secret, 1, &hello("Bob")).unwrap();
        to_ann.send(&m1).unwrap();

        let ann_peers = [(bob.public, paired.host_secret.clone())];
        let accepted = respond(
            &ann,
            &to_ann.recv().unwrap(),
            &hello("Ann"),
            |k| {
                ann_peers
                    .iter()
                    .find(|(pk, _)| pk == k)
                    .map(|(_, s)| Zeroizing::new(**s))
            },
            |k, number| k == &bob.public && number == 1,
        )
        .unwrap();
        to_bob.send(&accepted.reply).unwrap();
        let (mut bob_session, ann_hello) = init.read_reply(&to_bob.recv().unwrap()).unwrap();
        let mut ann_session = accepted.session;
        assert_eq!(ann_hello.display_name, "Ann");

        for i in 0..50 {
            let msg = text(&format!("message {i}"));
            to_ann.send(&bob_session.seal(&msg).unwrap()).unwrap();
            assert_eq!(ann_session.open(&to_ann.recv().unwrap()).unwrap(), msg);
            to_bob.send(&ann_session.seal(&msg).unwrap()).unwrap();
            assert_eq!(bob_session.open(&to_bob.recv().unwrap()).unwrap(), msg);
        }
    }
}

#[test]
fn stranger_cannot_open_a_session() {
    let ann = StaticKeypair::generate().unwrap();
    let bob = StaticKeypair::generate().unwrap();
    let eve = StaticKeypair::generate().unwrap();
    let paired = pair_in_memory(&ann, &bob, 64).unwrap();

    // Eve knows Ann's public key but was never paired.
    let (_init, m1) = SessionInitiator::start(&eve, &ann.public, &[0u8; 32], 1, &hello("Eve")).unwrap();
    let ann_peers = [(bob.public, paired.host_secret.clone())];
    let result = respond(
        &ann,
        &m1,
        &hello("Ann"),
        |k| {
            ann_peers
                .iter()
                .find(|(pk, _)| pk == k)
                .map(|(_, s)| Zeroizing::new(**s))
        },
        |_, _| panic!("a stranger got as far as the session number"),
    );
    assert!(result.is_err());
}
