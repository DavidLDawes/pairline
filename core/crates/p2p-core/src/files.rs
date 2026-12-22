// SPDX-License-Identifier: MPL-2.0
//
//! File transfer: the limits every file message must meet, and the BLAKE3
//! hash that identifies a file's contents. The transfer itself (offers,
//! resuming, storage) is driven by the caller; see `docs/protocol.md`,
//! "Files".

use crate::proto::envelope::Body;
use crate::{Error, Result};

/// Offer IDs are UUIDv7s, like text message IDs, and are acknowledged the same way.
pub const OFFER_ID_LEN: usize = 16;
/// A BLAKE3-256 hash of the whole file.
pub const HASH_LEN: usize = 32;
/// Most file bytes in one `FileChunk`, leaving room for the envelope.
pub const MAX_CHUNK: usize = 60 * 1024;
/// Longest file name, in UTF-8 bytes. The name is only ever shown, never used as a path.
pub const MAX_NAME_BYTES: usize = 255;
/// Longest MIME type, in bytes (RFC 6838 allows 127 for each half).
pub const MAX_MIME_BYTES: usize = 255;
/// Longest `FileReject` reason, in UTF-8 bytes.
pub const MAX_REASON_BYTES: usize = 255;

/// Check a received file message against the limits above. Other messages pass.
pub fn check(body: &Body) -> Result<()> {
    match body {
        Body::FileOffer(o) => {
            id(&o.offer_id)?;
            ensure(o.blake3_hash.len() == HASH_LEN, "file hash must be 32 bytes")?;
            ensure(
                !o.name.is_empty() && o.name.len() <= MAX_NAME_BYTES,
                "bad file name length",
            )?;
            ensure(o.mime_type.len() <= MAX_MIME_BYTES, "MIME type too long")
        }
        Body::FileAccept(a) => id(&a.offer_id),
        Body::FileReject(r) => {
            id(&r.offer_id)?;
            ensure(r.reason.len() <= MAX_REASON_BYTES, "reason too long")
        }
        Body::FileChunk(c) => {
            id(&c.offer_id)?;
            ensure(!c.data.is_empty() && c.data.len() <= MAX_CHUNK, "bad chunk length")?;
            ensure(
                c.offset.checked_add(c.data.len() as u64).is_some(),
                "chunk offset overflows",
            )
        }
        Body::FileDone(d) => id(&d.offer_id),
        _ => Ok(()),
    }
}

fn id(offer_id: &[u8]) -> Result<()> {
    ensure(offer_id.len() == OFFER_ID_LEN, "offer ID must be 16 bytes")
}

fn ensure(ok: bool, what: &'static str) -> Result<()> {
    if ok { Ok(()) } else { Err(Error::Malformed(what)) }
}

/// BLAKE3-256 over a file fed in pieces.
#[derive(Default, Clone)]
pub struct FileHasher(blake3::Hasher);

impl FileHasher {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn update(&mut self, bytes: &[u8]) {
        self.0.update(bytes);
    }

    pub fn finish(&self) -> [u8; HASH_LEN] {
        *self.0.finalize().as_bytes()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::proto::{FileChunk, FileOffer, FileReject, Text};

    fn offer() -> FileOffer {
        FileOffer {
            offer_id: vec![1; 16],
            name: "photo.jpg".into(),
            size: 10,
            mime_type: "image/jpeg".into(),
            blake3_hash: vec![2; 32],
            sent_at_ms: 0,
        }
    }

    fn chunk(offset: u64, len: usize) -> Body {
        Body::FileChunk(FileChunk {
            offer_id: vec![1; 16],
            offset,
            data: vec![0; len],
        })
    }

    #[test]
    fn accepts_messages_within_limits() {
        check(&Body::FileOffer(offer())).unwrap();
        check(&chunk(0, MAX_CHUNK)).unwrap();
        check(&Body::Text(Text::default())).unwrap();
    }

    #[test]
    fn rejects_bad_ids_hashes_names_and_chunks() {
        let bad = [
            Body::FileOffer(FileOffer {
                offer_id: vec![1; 15],
                ..offer()
            }),
            Body::FileOffer(FileOffer {
                blake3_hash: vec![2; 31],
                ..offer()
            }),
            Body::FileOffer(FileOffer {
                name: String::new(),
                ..offer()
            }),
            Body::FileOffer(FileOffer {
                name: "x".repeat(MAX_NAME_BYTES + 1),
                ..offer()
            }),
            Body::FileOffer(FileOffer {
                mime_type: "x".repeat(MAX_MIME_BYTES + 1),
                ..offer()
            }),
            Body::FileReject(FileReject {
                offer_id: vec![1; 16],
                reason: "x".repeat(MAX_REASON_BYTES + 1),
            }),
            chunk(0, 0),
            chunk(0, MAX_CHUNK + 1),
            chunk(u64::MAX, 1),
        ];
        for body in bad {
            assert!(matches!(check(&body), Err(Error::Malformed(_))), "{body:?}");
        }
    }

    #[test]
    fn hash_matches_blake3_in_pieces() {
        // BLAKE3 of the empty input, from the reference test vectors.
        assert_eq!(FileHasher::new().finish()[..4], [0xaf, 0x13, 0x49, 0xb9],);
        let mut pieces = FileHasher::new();
        pieces.update(b"hello ");
        pieces.update(b"world");
        let mut whole = FileHasher::new();
        whole.update(b"hello world");
        assert_eq!(pieces.finish(), whole.finish());
        assert_ne!(pieces.finish(), FileHasher::new().finish());
    }
}
