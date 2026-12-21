// SPDX-License-Identifier: MPL-2.0
//
//! Post-quantum half of the hybrid handshakes: ML-KEM-1024 (FIPS 203).
//!
//! `snow` has no ML-KEM support, so both handshakes mix the KEM secret into
//! the pre-shared key (PSK) they already use:
//!
//! ```text
//!   psk = keyed-BLAKE2s-256(base, label || shared secret || public key || ciphertext)
//! ```
//!
//! `base` is the invite secret (pairing) or the pair secret (sessions), and
//! everything after `label` has a fixed length. Whoever starts the handshake
//! makes a fresh key pair for it and drops it afterwards. Reading recorded
//! traffic then takes `base`, a break of ML-KEM *and* a break of X25519.
//!
//! The public key and ciphertext need no authentication of their own: changing
//! either changes the PSK, so the handshake fails.

use blake2::{Blake2sMac256, digest::KeyInit, digest::Mac};
use ml_kem::kem::{Decapsulate, KeyExport, TryKeyInit};
use ml_kem::ml_kem_1024::{Ciphertext, DecapsulationKey, EncapsulationKey};
use zeroize::{Zeroize, Zeroizing};

use crate::{Error, Result, keys};

/// Length of an ML-KEM-1024 public (encapsulation) key.
pub(crate) const PUBLIC_KEY_LEN: usize = 1568;
/// Length of an ML-KEM-1024 ciphertext.
pub(crate) const CIPHERTEXT_LEN: usize = 1568;

/// Domain separation between the two handshakes.
#[derive(Clone, Copy)]
pub(crate) enum Purpose {
    Pairing,
    Session,
}

impl Purpose {
    fn label(self) -> &'static [u8] {
        match self {
            Purpose::Pairing => b"pairline-pair-v3 psk",
            Purpose::Session => b"pairline-session-v2 psk",
        }
    }
}

type Psk = Zeroizing<[u8; 32]>;

/// A one-handshake ML-KEM key pair. The private half is wiped on drop.
pub(crate) struct EphemeralKem {
    private: DecapsulationKey,
    public: Vec<u8>,
}

impl EphemeralKem {
    pub(crate) fn generate() -> Result<Self> {
        Ok(Self::from_seed(&*keys::random_bytes::<64>()?))
    }

    fn from_seed(seed: &[u8; 64]) -> Self {
        let mut seed = ml_kem::Seed::from(*seed);
        let private = DecapsulationKey::from_seed(seed);
        seed.as_mut_slice().zeroize();
        let public = private.encapsulation_key().to_bytes().to_vec();
        Self { private, public }
    }

    /// The public key to send.
    pub(crate) fn public(&self) -> &[u8] {
        &self.public
    }

    /// Work out the PSK from the peer's ciphertext. A tampered ciphertext
    /// isn't an error here: it gives an unrelated PSK (ML-KEM's implicit
    /// rejection), and the Noise handshake then fails.
    pub(crate) fn finish(self, purpose: Purpose, base: &[u8; 32], ciphertext: &[u8]) -> Result<Psk> {
        let ct = Ciphertext::try_from(ciphertext).map_err(|_| Error::Malformed("ML-KEM ciphertext length"))?;
        let mut shared = self.private.decapsulate(&ct);
        let psk = mix(purpose, base, &shared, &self.public, ciphertext);
        shared.as_mut_slice().zeroize();
        Ok(psk)
    }
}

/// The answering side: returns the ciphertext to send and the PSK.
///
/// Rejects public keys that are the wrong length or not validly encoded.
pub(crate) fn respond(purpose: Purpose, base: &[u8; 32], public: &[u8]) -> Result<(Vec<u8>, Psk)> {
    respond_with(purpose, base, public, &*keys::random_bytes::<32>()?)
}

fn respond_with(purpose: Purpose, base: &[u8; 32], public: &[u8], random: &[u8; 32]) -> Result<(Vec<u8>, Psk)> {
    let key = EncapsulationKey::new_from_slice(public).map_err(|_| Error::Malformed("ML-KEM public key"))?;
    let mut m = ml_kem::B32::from(*random);
    let (ct, mut shared) = key.encapsulate_deterministic(&m);
    m.as_mut_slice().zeroize();
    let psk = mix(purpose, base, &shared, public, &ct);
    shared.as_mut_slice().zeroize();
    Ok((ct.to_vec(), psk))
}

/// Split a payload into its fixed-length ML-KEM part and the rest.
pub(crate) fn split(payload: &[u8], len: usize) -> Result<(&[u8], &[u8])> {
    payload
        .split_at_checked(len)
        .ok_or(Error::Malformed("ML-KEM part missing"))
}

fn mix(purpose: Purpose, base: &[u8; 32], shared: &[u8], public: &[u8], ciphertext: &[u8]) -> Psk {
    let mut mac = <Blake2sMac256 as KeyInit>::new_from_slice(base).expect("BLAKE2s accepts 32-byte keys");
    for part in [purpose.label(), shared, public, ciphertext] {
        Mac::update(&mut mac, part);
    }
    let mut out = Zeroizing::new([0u8; 32]);
    out.copy_from_slice(&mac.finalize().into_bytes());
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    const BASE: [u8; 32] = [5; 32];

    #[test]
    fn both_sides_agree() {
        let kem = EphemeralKem::generate().unwrap();
        assert_eq!(kem.public().len(), PUBLIC_KEY_LEN);
        let (ct, theirs) = respond(Purpose::Session, &BASE, kem.public()).unwrap();
        assert_eq!(ct.len(), CIPHERTEXT_LEN);
        assert_eq!(*kem.finish(Purpose::Session, &BASE, &ct).unwrap(), *theirs);
    }

    #[test]
    fn every_input_changes_the_psk() {
        let psk = |purpose, base: &[u8; 32], ct_flip: usize| {
            let kem = EphemeralKem::from_seed(&[1; 64]);
            let (mut ct, _) = respond_with(Purpose::Session, &BASE, kem.public(), &[2; 32]).unwrap();
            if let Some(b) = ct.get_mut(ct_flip) {
                *b ^= 1;
            }
            *kem.finish(purpose, base, &ct).unwrap()
        };
        let good = psk(Purpose::Session, &BASE, usize::MAX);
        assert_ne!(good, psk(Purpose::Pairing, &BASE, usize::MAX));
        assert_ne!(good, psk(Purpose::Session, &[6; 32], usize::MAX));
        assert_ne!(good, psk(Purpose::Session, &BASE, 0));
        assert_ne!(good, psk(Purpose::Session, &BASE, CIPHERTEXT_LEN - 1));
    }

    /// Expected values computed with OpenSSL 3.5's ML-KEM-1024 and Python's
    /// `hashlib.blake2s`. Each covers the shared secret, key and ciphertext.
    #[test]
    fn matches_independent_implementation() {
        let kem = EphemeralKem::from_seed(&std::array::from_fn(|i| i as u8));
        let (ct, session) = respond_with(Purpose::Session, &BASE, kem.public(), &[7; 32]).unwrap();
        let (_, pairing) = respond_with(Purpose::Pairing, &BASE, kem.public(), &[7; 32]).unwrap();
        assert_eq!(
            keys::hex(&*session),
            "c4f65d3e3db31f070d74db54a3f935647deafe1c0292c1db2b72600001326288"
        );
        assert_eq!(
            keys::hex(&*pairing),
            "d92aaebebf71d96fb1a401ba919eb3922cc4048c35d1442ead79ebc74b6c3074"
        );
        assert_eq!(*kem.finish(Purpose::Session, &BASE, &ct).unwrap(), *session);
    }

    #[test]
    fn malformed_input_is_rejected() {
        let kem = EphemeralKem::generate().unwrap();
        let short = &kem.public()[1..];
        let long = [kem.public(), &[0]].concat();
        // Coefficients of 0xfff are not reduced modulo q = 3329.
        let unreduced = [0xff; PUBLIC_KEY_LEN];
        for bad in [&[][..], short, &long, &unreduced] {
            assert!(matches!(
                respond(Purpose::Pairing, &BASE, bad),
                Err(Error::Malformed(_))
            ));
        }
        for len in [0, CIPHERTEXT_LEN - 1, CIPHERTEXT_LEN + 1] {
            let kem = EphemeralKem::generate().unwrap();
            assert!(kem.finish(Purpose::Pairing, &BASE, &vec![0; len]).is_err());
        }
    }
}
