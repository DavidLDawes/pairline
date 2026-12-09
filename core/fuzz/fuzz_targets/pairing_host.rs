// SPDX-License-Identifier: MPL-2.0
#![no_main]
// Untrusted bytes arriving at a pairing host must never panic.
use libfuzzer_sys::fuzz_target;
use p2p_core::keys::StaticKeypair;
use p2p_core::pairing::PairingHost;
use p2p_core::proto::Hello;

fuzz_target!(|data: &[u8]| {
    let id = StaticKeypair::generate().unwrap();
    let (mut host, _invite) = PairingHost::new(&id, vec!["10.0.0.1".into()], 1, &Hello::default()).unwrap();
    let (first, rest) = data.split_at(data.len() / 2);
    if host.read_first(first).is_ok() {
        let _ = host.read_final(rest);
    }
});
