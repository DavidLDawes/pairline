// SPDX-License-Identifier: MPL-2.0

/// Errors from the protocol core.
#[derive(Debug, thiserror::Error)]
pub enum Error {
    /// A Noise handshake or transport operation failed. During a handshake
    /// this usually means a wrong key or wrong pairing secret.
    #[error("noise: {0}")]
    Noise(#[from] snow::Error),

    /// A frame or plaintext was larger than the protocol allows.
    #[error("message too large: {0} bytes")]
    TooLarge(usize),

    /// A pairing invite URI could not be parsed.
    #[error("invalid pairing invite: {0}")]
    InvalidInvite(&'static str),

    /// A protobuf message could not be decoded.
    #[error("decode: {0}")]
    Decode(#[from] prost::DecodeError),

    /// A peer presented a static key that is not in the paired-peer table.
    #[error("unknown peer")]
    UnknownPeer,
    /// Message 1 of a session was seen before, or is older than one that was.
    #[error("session already used")]
    Replayed,

    /// The pairing invite's time-to-live has passed.
    #[error("pairing invite expired")]
    InviteExpired,

    /// A peer sent a message that decrypted but isn't what the protocol
    /// expects at this point.
    #[error("malformed message: {0}")]
    Malformed(&'static str),

    /// A call was made in the wrong handshake state.
    #[error("unexpected call: {0}")]
    State(&'static str),

    /// The operating system's random number generator failed.
    #[error("random number generator failed")]
    Random,
}

pub type Result<T> = std::result::Result<T, Error>;
