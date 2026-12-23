// SPDX-License-Identifier: MPL-2.0
//
//! Test helpers: run whole protocol flows in memory, through the same
//! framing a TCP socket would carry, delivered in awkward chunk sizes.

use p2p_core::framing::{FrameDecoder, encode_frame};
use p2p_core::keys::StaticKeypair;
use p2p_core::pairing::{self, PairingHost, PairingInvite, PairingJoiner, PairingResult};
use p2p_core::proto::Hello;
use p2p_core::{PROTOCOL_VERSION, Result};
use zeroize::Zeroizing;

/// A `Hello` with just a display name.
pub fn hello(name: &str) -> Hello {
    Hello {
        protocol_version: PROTOCOL_VERSION,
        display_name: name.into(),
        device_model: "test".into(),
        capabilities: vec![],
    }
}

/// Simulates one direction of a TCP stream: frames go in whole and come out
/// after being re-chunked into `chunk`-byte reads.
pub struct Pipe {
    chunk: usize,
    wire: Vec<u8>,
    decoder: FrameDecoder,
}

impl Pipe {
    pub fn new(chunk: usize) -> Self {
        Self {
            chunk: chunk.max(1),
            wire: Vec::new(),
            decoder: FrameDecoder::new(),
        }
    }

    pub fn send(&mut self, payload: &[u8]) -> Result<()> {
        self.wire.extend(encode_frame(payload)?);
        Ok(())
    }

    pub fn recv(&mut self) -> Option<Vec<u8>> {
        loop {
            if let Some(frame) = self.decoder.next_frame() {
                return Some(frame);
            }
            if self.wire.is_empty() {
                return None;
            }
            let n = self.chunk.min(self.wire.len());
            let bytes: Vec<u8> = self.wire.drain(..n).collect();
            self.decoder.push(&bytes);
        }
    }
}

/// Both sides' view after an accepted QR pairing.
pub struct Paired {
    pub host: PairingResult,
    pub joiner: PairingResult,
    /// The pair secret each side stores (equal on success).
    pub host_secret: Zeroizing<[u8; 32]>,
    pub joiner_secret: Zeroizing<[u8; 32]>,
}

/// Run a full QR pairing, including the host's accept decision, over
/// in-memory pipes. The invite goes through its URI form, as a QR would.
pub fn pair_in_memory(host_id: &StaticKeypair, joiner_id: &StaticKeypair, chunk: usize) -> Result<Paired> {
    let mut to_host = Pipe::new(chunk);
    let mut to_joiner = Pipe::new(chunk);

    let (mut host, invite) = PairingHost::new(host_id, vec!["192.168.1.20".into()], 40123, &hello("Host"))?;
    let scanned = PairingInvite::from_uri(&invite.to_uri())?;

    let (joiner, m1) = PairingJoiner::start(joiner_id, &scanned, &hello("Joiner"))?;
    to_host.send(&m1)?;
    let m2 = host.read_first(&to_host.recv().expect("m1"))?;
    to_joiner.send(&m2)?;
    let (m3, joined) = joiner.read_reply(&to_joiner.recv().expect("m2"))?;
    to_host.send(&m3)?;
    let (reveal, host_result, mut host_session) = host.read_final(&to_host.recv().expect("m3"))?;
    to_joiner.send(&reveal)?;
    let (joiner_result, mut joiner_session) = joined.read_reveal(&to_joiner.recv().expect("reveal"))?;

    // Both users compare check codes; the joiner's confirms and the host's accepts.
    assert_eq!(host_result.check_code, joiner_result.check_code);
    to_host.send(&pairing::seal_confirm(&mut joiner_session, true)?)?;
    assert!(pairing::open_confirm(
        &mut host_session,
        &to_host.recv().expect("confirm")
    )?);
    let (decision, host_secret) = pairing::seal_accept(&mut host_session)?;
    to_joiner.send(&decision)?;
    let joiner_secret =
        pairing::open_decision(&mut joiner_session, &to_joiner.recv().expect("decision"))?.expect("host accepted");

    Ok(Paired {
        host: host_result,
        joiner: joiner_result,
        host_secret,
        joiner_secret,
    })
}
