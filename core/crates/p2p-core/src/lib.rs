// SPDX-License-Identifier: MPL-2.0
//
//! Pairline protocol core.
//!
//! This crate is *sans-IO*: it never opens sockets, reads clocks for
//! networking, or touches storage. Callers feed it bytes and get back bytes to
//! send plus events. That keeps it testable on a laptop and portable to any
//! platform.
//!
//! - [`keys`]: static identity keys, device IDs, key derivation.
//! - [`framing`]: `u16` length-prefixed frames over a byte stream.
//! - [`pairing`]: first-time pairing (`Noise_XKpsk3`) from a QR invite.
//! - [`session`]: reconnecting paired peers (`Noise_IKpsk2`) and the
//!   encrypted transport that follows.
//! - [`files`]: limits for file messages, and the BLAKE3 file hash.
//! - `hybrid`: the ML-KEM-1024 secret both handshakes mix into their PSK.
//! - [`proto`]: generated wire messages (`proto/envelope.proto`).

pub mod discovery;
pub mod error;
pub mod files;
pub mod framing;
mod hybrid;
pub mod keys;
#[cfg(test)]
mod noise_vectors;
pub mod pairing;
pub mod session;

/// Generated from `proto/envelope.proto`.
pub mod proto {
    include!(concat!(env!("OUT_DIR"), "/pairline.v1.rs"));
}

pub use error::{Error, Result};

/// Wire protocol version carried in every `Hello`.
pub const PROTOCOL_VERSION: u32 = 1;

/// Noise suite shared by every handshake.
pub(crate) const SUITE: &str = "25519_ChaChaPoly_BLAKE2s";
