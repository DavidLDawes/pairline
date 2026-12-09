// SPDX-License-Identifier: MPL-2.0
//
//! Long-term identity keys and key derivation.

use blake2::{Blake2s256, Blake2sMac256, Digest, digest::KeyInit, digest::Mac};
use zeroize::Zeroizing;

use crate::{Error, Result, SUITE};

/// Length of an X25519 key.
pub const KEY_LEN: usize = 32;

/// A device's long-term X25519 static key pair (its Noise `s`).
///
/// The private half is zeroed on drop. Callers persist it only after wrapping
/// it with an Android Keystore key.
#[derive(Clone)]
pub struct StaticKeypair {
    pub public: [u8; KEY_LEN],
    private: Zeroizing<[u8; KEY_LEN]>,
}

impl StaticKeypair {
    /// Generate a fresh key pair from the OS random number generator.
    pub fn generate() -> Result<Self> {
        let params = format!("Noise_XX_{SUITE}").parse().map_err(Error::Noise)?;
        let kp = snow::Builder::new(params).generate_keypair()?;
        Self::from_parts(&kp.private, &kp.public)
    }

    /// Rebuild a key pair from stored bytes.
    pub fn from_parts(private: &[u8], public: &[u8]) -> Result<Self> {
        let private: [u8; KEY_LEN] = private.try_into().map_err(|_| Error::State("key length"))?;
        let public: [u8; KEY_LEN] = public.try_into().map_err(|_| Error::State("key length"))?;
        Ok(Self {
            public,
            private: Zeroizing::new(private),
        })
    }

    /// The private key, for wrapping and storage.
    pub fn private_bytes(&self) -> &[u8; KEY_LEN] {
        &self.private
    }

    /// This device's ID.
    pub fn device_id(&self) -> [u8; 16] {
        device_id(&self.public)
    }
}

impl std::fmt::Debug for StaticKeypair {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("StaticKeypair")
            .field("device_id", &hex(&self.device_id()))
            .finish_non_exhaustive()
    }
}

/// Device ID: the first 16 bytes of BLAKE2s(static public key).
pub fn device_id(public: &[u8; KEY_LEN]) -> [u8; 16] {
    let digest = Blake2s256::digest(public);
    let mut id = [0u8; 16];
    id.copy_from_slice(&digest[..16]);
    id
}

/// Keyed BLAKE2s-256: derive a labelled 32-byte value from `key`.
pub fn derive(key: &[u8], label: &[u8]) -> Zeroizing<[u8; 32]> {
    let mut mac = <Blake2sMac256 as KeyInit>::new_from_slice(key).expect("BLAKE2s accepts keys up to 32 bytes");
    Mac::update(&mut mac, label);
    let mut out = Zeroizing::new([0u8; 32]);
    out.copy_from_slice(&mac.finalize().into_bytes());
    out
}

/// Fill a buffer from the OS random number generator.
pub fn random_bytes<const N: usize>() -> Result<Zeroizing<[u8; N]>> {
    let mut out = Zeroizing::new([0u8; N]);
    getrandom::fill(out.as_mut()).map_err(|_| Error::Random)?;
    Ok(out)
}

pub(crate) fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn generated_keys_differ_and_round_trip() {
        let a = StaticKeypair::generate().unwrap();
        let b = StaticKeypair::generate().unwrap();
        assert_ne!(a.public, b.public);
        let a2 = StaticKeypair::from_parts(a.private_bytes(), &a.public).unwrap();
        assert_eq!(a2.public, a.public);
        assert_eq!(a.device_id(), device_id(&a.public));
    }

    #[test]
    fn derive_is_label_separated() {
        let k = [9u8; 32];
        assert_ne!(*derive(&k, b"pair-secret"), *derive(&k, b"check-code"));
        assert_eq!(*derive(&k, b"x"), *derive(&k, b"x"));
    }
}
