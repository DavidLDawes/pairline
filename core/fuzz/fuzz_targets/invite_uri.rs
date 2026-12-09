// SPDX-License-Identifier: MPL-2.0
#![no_main]
use libfuzzer_sys::fuzz_target;
use p2p_core::pairing::PairingInvite;

fuzz_target!(|data: &[u8]| {
    if let Ok(s) = std::str::from_utf8(data) {
        if let Ok(inv) = PairingInvite::from_uri(s) {
            // Anything we accept must survive a round trip.
            assert_eq!(PairingInvite::from_uri(&inv.to_uri()).unwrap(), inv);
        }
    }
});
