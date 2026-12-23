// SPDX-License-Identifier: MPL-2.0
//
//! Long-term identity keys and key derivation.

use blake2::{Blake2s256, Blake2sMac256, Digest, digest::KeyInit, digest::Mac};
use snow::params::DHChoice;
use snow::resolvers::{CryptoResolver, DefaultResolver};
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

    /// Rebuild a key pair from its private key alone.
    pub fn from_private(private: &[u8]) -> Result<Self> {
        if private.len() != KEY_LEN {
            return Err(Error::State("key length"));
        }
        let mut dh = DefaultResolver
            .resolve_dh(&DHChoice::Curve25519)
            .ok_or(Error::State("no X25519"))?;
        dh.set(private);
        let keypair = Self::from_parts(private, dh.pubkey());
        // snow doesn't wipe its copy.
        dh.set(&[0; KEY_LEN]);
        keypair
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

/// Whether `value` is [`derive`]'s for `key` and `label`, in constant time.
pub(crate) fn is_derived(key: &[u8; 32], label: &[u8], value: &[u8; 32]) -> bool {
    let mut mac = <Blake2sMac256 as KeyInit>::new_from_slice(key).expect("BLAKE2s accepts 32-byte keys");
    Mac::update(&mut mac, label);
    mac.verify_slice(value).is_ok()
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
    fn public_key_follows_from_the_private_one() {
        let a = StaticKeypair::generate().unwrap();
        assert_eq!(StaticKeypair::from_private(a.private_bytes()).unwrap().public, a.public);
        assert!(StaticKeypair::from_private(&[1; 31]).is_err());
        // RFC 7748, section 6.1: Alice's keys.
        let bytes = |s: &str| -> Vec<u8> {
            (0..s.len())
                .step_by(2)
                .map(|i| u8::from_str_radix(&s[i..i + 2], 16).unwrap())
                .collect()
        };
        let private = bytes("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a");
        let public = bytes("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a");
        assert_eq!(StaticKeypair::from_private(&private).unwrap().public.to_vec(), public);
    }

    #[test]
    fn derive_is_label_separated() {
        let k = [9u8; 32];
        assert_ne!(*derive(&k, b"pair-secret"), *derive(&k, b"check-code"));
        assert_eq!(*derive(&k, b"x"), *derive(&k, b"x"));
    }
}
