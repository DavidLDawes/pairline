// SPDX-License-Identifier: MPL-2.0
//
//! Stream framing: each frame is `u16 big-endian length || payload`.
//!
//! A payload is one Noise message, so it is at most [`MAX_FRAME`] bytes, the
//! Noise message limit.

use crate::{Error, Result};

/// Largest payload a frame can carry (the Noise message limit).
pub const MAX_FRAME: usize = 65_535;

/// Prefix `payload` with its length.
pub fn encode_frame(payload: &[u8]) -> Result<Vec<u8>> {
    let len = u16::try_from(payload.len()).map_err(|_| Error::TooLarge(payload.len()))?;
    let mut out = Vec::with_capacity(2 + payload.len());
    out.extend_from_slice(&len.to_be_bytes());
    out.extend_from_slice(payload);
    Ok(out)
}

/// Reassembles frames from arbitrary chunks of a byte stream.
#[derive(Debug, Default)]
pub struct FrameDecoder {
    buf: Vec<u8>,
}

impl FrameDecoder {
    pub fn new() -> Self {
        Self::default()
    }

    /// Append bytes read from the socket.
    pub fn push(&mut self, bytes: &[u8]) {
        self.buf.extend_from_slice(bytes);
    }

    /// Take the next complete frame's payload, if one is buffered.
    pub fn next_frame(&mut self) -> Option<Vec<u8>> {
        if self.buf.len() < 2 {
            return None;
        }
        let len = u16::from_be_bytes([self.buf[0], self.buf[1]]) as usize;
        if self.buf.len() < 2 + len {
            return None;
        }
        let payload = self.buf[2..2 + len].to_vec();
        self.buf.drain(..2 + len);
        Some(payload)
    }

    /// Bytes buffered but not yet returned as a frame.
    pub fn buffered(&self) -> usize {
        self.buf.len()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trip_across_split_reads() {
        let a = encode_frame(b"hello").unwrap();
        let b = encode_frame(&[7u8; 300]).unwrap();
        let stream: Vec<u8> = a.iter().chain(b.iter()).copied().collect();

        let mut dec = FrameDecoder::new();
        let mut frames = Vec::new();
        for chunk in stream.chunks(3) {
            dec.push(chunk);
            while let Some(f) = dec.next_frame() {
                frames.push(f);
            }
        }
        assert_eq!(frames, vec![b"hello".to_vec(), vec![7u8; 300]]);
        assert_eq!(dec.buffered(), 0);
    }

    #[test]
    fn rejects_oversized_payload() {
        assert!(matches!(
            encode_frame(&vec![0u8; MAX_FRAME + 1]),
            Err(Error::TooLarge(_))
        ));
        assert!(encode_frame(&vec![0u8; MAX_FRAME]).is_ok());
    }
}
