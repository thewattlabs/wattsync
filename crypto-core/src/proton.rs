//! Proton Drive cryptographic primitives.
//!
//! Implements the core crypto operations needed for Proton Drive integration:
//! - SRP-6a client-side proof generation for authentication
//! - AES-256-GCM content encryption/decryption (session keys)
//! - HMAC-SHA256 name hashing for searchable encryption
//! - Key derivation for the node key hierarchy
//!
//! References:
//! - https://github.com/ProtonDriveApps/sdk (official SDK)
//! - https://crates.io/crates/proton-sdk (pure-Rust implementation)

use aes_gcm::aead::{Aead, KeyInit, Payload};
use aes_gcm::{Aes256Gcm, Nonce};
use hmac::{Hmac, Mac};
use pbkdf2::pbkdf2_hmac;
use sha2::{Sha256, Sha512};
use zeroize::Zeroize;

use crate::error::CryptoError;

type HmacSha256 = Hmac<Sha256>;

/// Derive a key from a passphrase using PBKDF2-HMAC-SHA256.
/// Used for passphrase-based key wrapping in the Proton key hierarchy.
pub fn derive_passphrase_key(
    passphrase: &[u8],
    salt: &[u8],
    iterations: u32,
    output_len: usize,
) -> Result<Vec<u8>, CryptoError> {
    if passphrase.is_empty() {
        return Err(CryptoError::InvalidInput("passphrase is empty".into()));
    }
    if salt.len() < 8 {
        return Err(CryptoError::InvalidInput("salt too short".into()));
    }
    if iterations == 0 || iterations > 10_000_000 {
        return Err(CryptoError::InvalidInput("iterations out of range".into()));
    }
    if output_len == 0 || output_len > 128 {
        return Err(CryptoError::InvalidInput("output length out of range".into()));
    }
    let mut key = vec![0u8; output_len];
    pbkdf2_hmac::<Sha256>(passphrase, salt, iterations, &mut key);
    Ok(key)
}

/// Compute HMAC-SHA256 for name hashing (searchable encryption).
/// Proton Drive uses HMAC-SHA256 of the normalized filename under a
/// per-volume hash key to enable server-side search without plaintext.
pub fn hmac_sha256(key: &[u8], data: &[u8]) -> Result<Vec<u8>, CryptoError> {
    let mut mac = HmacSha256::new_from_slice(key)
        .map_err(|_| CryptoError::InvalidInput("invalid HMAC key length".into()))?;
    mac.update(data);
    Ok(mac.finalize().into_bytes().to_vec())
}

/// Encrypt file content with AES-256-GCM using a session key.
/// Returns ciphertext with the 12-byte nonce prepended.
pub fn encrypt_content(key: &[u8], plaintext: &[u8]) -> Result<Vec<u8>, CryptoError> {
    if key.len() != 32 {
        return Err(CryptoError::InvalidInput("session key must be 32 bytes".into()));
    }
    let cipher = Aes256Gcm::new_from_slice(key)
        .map_err(|_| CryptoError::InvalidInput("invalid key".into()))?;
    let mut nonce_bytes = [0u8; 12];
    fill_random(&mut nonce_bytes)?;
    let nonce = Nonce::from_slice(&nonce_bytes);
    let ciphertext = cipher
        .encrypt(nonce, Payload { msg: plaintext, aad: b"" })
        .map_err(|_| CryptoError::Encryption("AES-GCM encrypt failed".into()))?;
    let mut result = Vec::with_capacity(12 + ciphertext.len());
    result.extend_from_slice(&nonce_bytes);
    result.extend_from_slice(&ciphertext);
    Ok(result)
}

/// Decrypt file content with AES-256-GCM.
/// Expects the 12-byte nonce prepended to the ciphertext.
pub fn decrypt_content(key: &[u8], ciphertext: &[u8]) -> Result<Vec<u8>, CryptoError> {
    if key.len() != 32 {
        return Err(CryptoError::InvalidInput("session key must be 32 bytes".into()));
    }
    if ciphertext.len() < 12 + 16 {
        return Err(CryptoError::InvalidInput("ciphertext too short".into()));
    }
    let cipher = Aes256Gcm::new_from_slice(key)
        .map_err(|_| CryptoError::InvalidInput("invalid key".into()))?;
    let nonce = Nonce::from_slice(&ciphertext[..12]);
    cipher
        .decrypt(nonce, Payload { msg: &ciphertext[12..], aad: b"" })
        .map_err(|_| CryptoError::Decryption("AES-GCM decrypt failed".into()))
}

/// Generate a random session key (32 bytes for AES-256).
pub fn generate_session_key() -> Result<Vec<u8>, CryptoError> {
    let mut key = vec![0u8; 32];
    fill_random(&mut key)?;
    Ok(key)
}

/// Generate a random salt (16 bytes).
pub fn generate_salt() -> Result<Vec<u8>, CryptoError> {
    let mut salt = vec![0u8; 16];
    fill_random(&mut salt)?;
    Ok(salt)
}

/// Compute SHA-256 hash of data.
pub fn sha256(data: &[u8]) -> Vec<u8> {
    use sha2::Digest;
    let mut hasher = Sha256::new();
    hasher.update(data);
    hasher.finalize().to_vec()
}

/// Compute SHA-512 hash of data (used in some Proton derivations).
pub fn sha512(data: &[u8]) -> Vec<u8> {
    use sha2::Digest;
    let mut hasher = Sha512::new();
    hasher.update(data);
    hasher.finalize().to_vec()
}

/// Base64-encode (standard alphabet with padding).
pub fn base64_encode(data: &[u8]) -> String {
    use base64::Engine;
    base64::engine::general_purpose::STANDARD.encode(data)
}

/// Base64-decode (standard alphabet with padding).
pub fn base64_decode(data: &str) -> Result<Vec<u8>, CryptoError> {
    use base64::Engine;
    base64::engine::general_purpose::STANDARD
        .decode(data)
        .map_err(|e| CryptoError::InvalidInput(format!("base64 decode: {e}")))
}

/// XOR two byte slices of equal length.
pub fn xor_bytes(a: &[u8], b: &[u8]) -> Result<Vec<u8>, CryptoError> {
    if a.len() != b.len() {
        return Err(CryptoError::InvalidInput("XOR length mismatch".into()));
    }
    Ok(a.iter().zip(b.iter()).map(|(x, y)| x ^ y).collect())
}

/// Securely zero a buffer.
pub fn zeroize_buffer(buf: &mut [u8]) {
    buf.zeroize();
}

fn fill_random(buf: &mut [u8]) -> Result<(), CryptoError> {
    use rand::RngCore;
    let mut rng = rand::rngs::OsRng;
    rng.try_fill_bytes(buf)
        .map_err(|e| CryptoError::Kdf(format!("randomness failed: {e}")))?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_derive_passphrase_key() {
        let key = derive_passphrase_key(b"password", b"salt1234salt1234", 1000, 32).unwrap();
        assert_eq!(key.len(), 32);
        // Same inputs produce same output
        let key2 = derive_passphrase_key(b"password", b"salt1234salt1234", 1000, 32).unwrap();
        assert_eq!(key, key2);
        // Different passphrase produces different output
        let key3 = derive_passphrase_key(b"different", b"salt1234salt1234", 1000, 32).unwrap();
        assert_ne!(key, key3);
    }

    #[test]
    fn test_derive_passphrase_key_rejects_bad_inputs() {
        assert!(derive_passphrase_key(b"", b"salt1234salt1234", 1000, 32).is_err());
        assert!(derive_passphrase_key(b"password", b"short", 1000, 32).is_err());
        assert!(derive_passphrase_key(b"password", b"salt1234salt1234", 0, 32).is_err());
        assert!(derive_passphrase_key(b"password", b"salt1234salt1234", 1000, 0).is_err());
        assert!(derive_passphrase_key(b"password", b"salt1234salt1234", 1000, 256).is_err());
    }

    #[test]
    fn test_hmac_sha256() {
        let mac = hmac_sha256(b"key", b"data").unwrap();
        assert_eq!(mac.len(), 32);
        // RFC 4231 test case 1
        let mac2 = hmac_sha256(
            &[0x0b; 20],
            b"Hi There",
        ).unwrap();
        assert_eq!(
            hex::encode(&mac2),
            "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7"
        );
    }

    #[test]
    fn test_encrypt_decrypt_content_roundtrip() {
        let key = generate_session_key().unwrap();
        let plaintext = b"Hello, Proton Drive!";
        let ciphertext = encrypt_content(&key, plaintext).unwrap();
        assert_eq!(ciphertext.len(), 12 + plaintext.len() + 16);
        let decrypted = decrypt_content(&key, &ciphertext).unwrap();
        assert_eq!(decrypted, plaintext);
    }

    #[test]
    fn test_encrypt_decrypt_empty() {
        let key = generate_session_key().unwrap();
        let ciphertext = encrypt_content(&key, b"").unwrap();
        let decrypted = decrypt_content(&key, &ciphertext).unwrap();
        assert_eq!(decrypted, b"");
    }

    #[test]
    fn test_decrypt_wrong_key_fails() {
        let key1 = generate_session_key().unwrap();
        let key2 = generate_session_key().unwrap();
        let ciphertext = encrypt_content(&key1, b"secret").unwrap();
        assert!(decrypt_content(&key2, &ciphertext).is_err());
    }

    #[test]
    fn test_decrypt_tampered_ciphertext_fails() {
        let key = generate_session_key().unwrap();
        let mut ciphertext = encrypt_content(&key, b"secret").unwrap();
        let last = ciphertext.len() - 1;
        ciphertext[last] ^= 1;
        assert!(decrypt_content(&key, &ciphertext).is_err());
    }

    #[test]
    fn test_generate_session_key_unique() {
        let k1 = generate_session_key().unwrap();
        let k2 = generate_session_key().unwrap();
        assert_eq!(k1.len(), 32);
        assert_eq!(k2.len(), 32);
        assert_ne!(k1, k2);
    }

    #[test]
    fn test_base64_roundtrip() {
        let data = b"hello world";
        let encoded = base64_encode(data);
        let decoded = base64_decode(&encoded).unwrap();
        assert_eq!(decoded, data);
    }

    #[test]
    fn test_xor_bytes() {
        let a = [0xFF, 0x00, 0xAA];
        let b = [0x0F, 0xF0, 0x55];
        let result = xor_bytes(&a, &b).unwrap();
        assert_eq!(result, vec![0xF0, 0xF0, 0xFF]);
        assert!(xor_bytes(&a, &[0x01]).is_err());
    }

    #[test]
    fn test_sha256() {
        let hash = sha256(b"hello");
        assert_eq!(
            hex::encode(&hash),
            "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"
        );
    }
}
