// SPDX-License-Identifier: MPL-2.0
//! Discovery tags: how paired phones recognise each other's DNS-SD adverts
//! without telling anyone else who they are (see docs/protocol.md).

use crate::keys::{KEY_LEN, device_id};
use blake2::{Blake2sMac256, digest::KeyInit, digest::Mac};

/// Bytes in one tag.
pub const TAG_LEN: usize = 8;

/// Tags change every this many seconds.
pub const WINDOW_SECS: u64 = 600;

/// The window a Unix time falls in.
pub fn window(unix_secs: u64) -> u64 {
    unix_secs / WINDOW_SECS
}

/// The tag `sender` publishes for the peer it shares `pair_secret` with:
/// the first [`TAG_LEN`] bytes of
/// `BLAKE2s-256-keyed(pair_secret, "discovery" || device_id(sender) || window_be)`.
///
/// The sender is part of the input, so the two phones of a pair publish
/// different tags and an observer can't link them by a shared value.
pub fn tag(pair_secret: &[u8; KEY_LEN], sender: &[u8; KEY_LEN], window: u64) -> [u8; TAG_LEN] {
    let mut mac = <Blake2sMac256 as KeyInit>::new_from_slice(pair_secret).expect("BLAKE2s accepts 32-byte keys");
    Mac::update(&mut mac, b"discovery");
    Mac::update(&mut mac, &device_id(sender));
    Mac::update(&mut mac, &window.to_be_bytes());
    let mut out = [0u8; TAG_LEN];
    out.copy_from_slice(&mac.finalize().into_bytes()[..TAG_LEN]);
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::keys::hex;

    #[test]
    fn known_answer() {
        // Computed independently with Python's hashlib.blake2s.
        let tag = tag(&[7; 32], &[9; 32], 2_964_000);
        assert_eq!(hex(&tag), KNOWN);
    }

    #[test]
    fn differs_by_direction_window_and_secret() {
        let (s, a, b) = ([1; 32], [2; 32], [3; 32]);
        let t = tag(&s, &a, 10);
        assert_ne!(t, tag(&s, &b, 10), "the two directions must differ");
        assert_ne!(t, tag(&s, &a, 11));
        assert_ne!(t, tag(&[4; 32], &a, 10));
        assert_eq!(t, tag(&s, &a, 10));
    }

    #[test]
    fn windows_are_ten_minutes() {
        assert_eq!(window(0), 0);
        assert_eq!(window(599), 0);
        assert_eq!(window(600), 1);
        assert_eq!(window(1_778_400_000), 2_964_000);
    }

    const KNOWN: &str = "e4ea4b6567f6096b";
}
