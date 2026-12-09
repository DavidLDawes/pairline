// SPDX-License-Identifier: MPL-2.0
#![no_main]
use libfuzzer_sys::fuzz_target;
use p2p_core::framing::FrameDecoder;

fuzz_target!(|data: &[u8]| {
    let mut dec = FrameDecoder::new();
    for chunk in data.chunks(5) {
        dec.push(chunk);
        while let Some(frame) = dec.next_frame() {
            assert!(frame.len() <= p2p_core::framing::MAX_FRAME);
        }
    }
});
