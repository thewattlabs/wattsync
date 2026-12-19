use chacha20poly1305::aead::{Aead, KeyInit};
use chacha20poly1305::{XChaCha20Poly1305, XNonce};
use rand::RngCore;

use crate::error::CryptoError;

pub const NONCE_LENGTH: usize = 24;
pub const TAG_LENGTH: usize = 16;

pub struct ContentCipher {
    cipher: XChaCha20Poly1305,
}

impl ContentCipher {
    pub fn new(key: &[u8]) -> Result<Self, CryptoError> {
        let cipher = XChaCha20Poly1305::new_from_slice(key).map_err(|_| {
            CryptoError::InvalidKeyLength {
                expected: 32,
                actual: key.len(),
            }
        })?;
        Ok(Self { cipher })
    }

    pub fn encrypt(&self, plaintext: &[u8]) -> Result<Vec<u8>, CryptoError> {
        let mut nonce_bytes = [0u8; NONCE_LENGTH];
        rand::rngs::OsRng.fill_bytes(&mut nonce_bytes);
        let nonce = XNonce::from_slice(&nonce_bytes);
        let ciphertext = self
            .cipher
            .encrypt(nonce, plaintext)
            .map_err(|e| CryptoError::Encryption(format!("{e:?}")))?;
        let mut out = Vec::with_capacity(NONCE_LENGTH + ciphertext.len());
        out.extend_from_slice(&nonce_bytes);
        out.extend_from_slice(&ciphertext);
        Ok(out)
    }

    pub fn decrypt(&self, data: &[u8]) -> Result<Vec<u8>, CryptoError> {
        if data.len() < NONCE_LENGTH + TAG_LENGTH {
            return Err(CryptoError::InvalidCiphertext(format!(
                "expected at least {} bytes, got {}",
                NONCE_LENGTH + TAG_LENGTH,
                data.len()
            )));
        }
        let (nonce, ciphertext) = data.split_at(NONCE_LENGTH);
        self.cipher
            .decrypt(XNonce::from_slice(nonce), ciphertext)
            .map_err(|e| CryptoError::Decryption(format!("{e:?}")))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn test_key() -> Vec<u8> {
        (0u8..32).collect()
    }

    #[test]
    fn content_encryption_roundtrip() {
        let cipher = ContentCipher::new(&test_key()).unwrap();
        let plaintext = b"file contents".repeat(1000);
        let ciphertext = cipher.encrypt(&plaintext).unwrap();
        assert_ne!(ciphertext[NONCE_LENGTH..].to_vec(), plaintext);
        let decrypted = cipher.decrypt(&ciphertext).unwrap();
        assert_eq!(decrypted, plaintext);
    }

    #[test]
    fn encryptions_use_random_nonces() {
        let cipher = ContentCipher::new(&test_key()).unwrap();
        let a = cipher.encrypt(b"same plaintext").unwrap();
        let b = cipher.encrypt(b"same plaintext").unwrap();
        assert_ne!(a, b);
    }

    #[test]
    fn tampered_ciphertext_fails_decryption() {
        let cipher = ContentCipher::new(&test_key()).unwrap();
        let mut ciphertext = cipher.encrypt(b"important").unwrap();
        let last = ciphertext.len() - 1;
        ciphertext[last] ^= 0xff;
        assert!(cipher.decrypt(&ciphertext).is_err());
    }

    #[test]
    fn too_short_input_is_rejected() {
        let cipher = ContentCipher::new(&test_key()).unwrap();
        assert!(cipher.decrypt(&[0u8; 10]).is_err());
    }

    #[test]
    fn wrong_key_length_is_rejected() {
        assert!(ContentCipher::new(&[0u8; 16]).is_err());
    }
}
