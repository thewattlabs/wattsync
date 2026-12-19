use aes_siv::aead::{AeadInPlace, KeyInit};
use aes_siv::{Aes256SivAead, Nonce};

use crate::error::CryptoError;

pub struct NameCipher {
    cipher: Aes256SivAead,
}

impl NameCipher {
    pub fn new(key: &[u8]) -> Result<Self, CryptoError> {
        let cipher = Aes256SivAead::new_from_slice(key).map_err(|_| {
            CryptoError::InvalidKeyLength {
                expected: 64,
                actual: key.len(),
            }
        })?;
        Ok(Self { cipher })
    }

    pub fn encrypt_name(&self, plaintext: &[u8]) -> Result<Vec<u8>, CryptoError> {
        let nonce = Nonce::from_slice(&[0u8; 16]);
        let mut buffer = plaintext.to_vec();
        self.cipher
            .encrypt_in_place(nonce, b"", &mut buffer)
            .map_err(|e| CryptoError::Encryption(format!("{e:?}")))?;
        Ok(buffer)
    }

    pub fn decrypt_name(&self, ciphertext: &[u8]) -> Result<Vec<u8>, CryptoError> {
        let nonce = Nonce::from_slice(&[0u8; 16]);
        let mut buffer = ciphertext.to_vec();
        self.cipher
            .decrypt_in_place(nonce, b"", &mut buffer)
            .map_err(|e| CryptoError::Decryption(format!("{e:?}")))?;
        Ok(buffer)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn test_key() -> Vec<u8> {
        (0u8..64).collect()
    }

    #[test]
    fn name_encryption_roundtrip() {
        let cipher = NameCipher::new(&test_key()).unwrap();
        let plaintext = b"secret document.pdf";
        let ciphertext = cipher.encrypt_name(plaintext).unwrap();
        assert_ne!(ciphertext, plaintext);
        let decrypted = cipher.decrypt_name(&ciphertext).unwrap();
        assert_eq!(decrypted, plaintext);
    }

    #[test]
    fn name_encryption_is_deterministic() {
        let cipher = NameCipher::new(&test_key()).unwrap();
        let a = cipher.encrypt_name(b"same name").unwrap();
        let b = cipher.encrypt_name(b"same name").unwrap();
        assert_eq!(a, b);
    }

    #[test]
    fn different_keys_produce_different_ciphertexts() {
        let a = NameCipher::new(&test_key()).unwrap();
        let other_key: Vec<u8> = (0u8..64).map(|i| i.wrapping_add(1)).collect();
        let b = NameCipher::new(&other_key).unwrap();
        assert_ne!(
            a.encrypt_name(b"same name").unwrap(),
            b.encrypt_name(b"same name").unwrap()
        );
    }

    #[test]
    fn tampered_ciphertext_fails_decryption() {
        let cipher = NameCipher::new(&test_key()).unwrap();
        let mut ciphertext = cipher.encrypt_name(b"important").unwrap();
        ciphertext[0] ^= 0xff;
        assert!(cipher.decrypt_name(&ciphertext).is_err());
    }

    #[test]
    fn wrong_key_length_is_rejected() {
        assert!(NameCipher::new(&[0u8; 32]).is_err());
    }
}
