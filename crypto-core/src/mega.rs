//! Mega.io cryptographic primitives.
//!
//! Implements the core crypto operations needed for Mega.io integration:
//! - PBKDF2-HMAC-SHA512 key derivation for login
//! - AES-128-ECB for key unwrapping (master key, node keys)
//! - AES-128-CTR for file content encryption/decryption
//! - AES- CBC for attribute encryption
//! - RSA key handling for key sharing
//! - TLV parsing for file attributes
//!
//! References:
//! - https://github.com/meganz/sdk (official C++ SDK)
//! - https://github.com/qgustavor/mega (megajs - JS implementation)
//! - https://mega.io/developers

use aes::cipher::{BlockDecrypt, BlockEncrypt, KeyInit};
use aes::Aes128;
use hmac::{Hmac, Mac};
use pbkdf2::pbkdf2_hmac;
use sha2::Sha512;
use zeroize::Zeroize;

use crate::error::CryptoError;

type HmacSha512 = Hmac<Sha512>;

/// Derive the Mega master key from email + password using PBKDF2-HMAC-SHA512.
/// The master key is 16 bytes (AES-128 key).
pub fn derive_master_key(email: &str, password: &str) -> Result<Vec<u8>, CryptoError> {
    if email.is_empty() || password.is_empty() {
        return Err(CryptoError::InvalidInput("email and password required".into()));
    }
    let salt = email.to_lowercase();
    let mut key = vec![0u8; 16];
    pbkdf2_hmac::<Sha512>(password.as_bytes(), salt.as_bytes(), 100_000, &mut key);
    Ok(key)
}

/// Derive the login hash from the master key (for API authentication).
/// Returns a base64-encoded hash.
pub fn derive_login_hash(master_key: &[u8], email: &str) -> Result<String, CryptoError> {
    if master_key.len() != 16 {
        return Err(CryptoError::InvalidInput("master key must be 16 bytes".into()));
    }
    let mut mac = HmacSha512::new_from_slice(master_key)
        .map_err(|_| CryptoError::InvalidInput("invalid HMAC key".into()))?;
    mac.update(email.to_lowercase().as_bytes());
    let hash = mac.finalize().into_bytes();
    // Take first 16 bytes and base64-encode
    Ok(base64_encode_urlsafe(&hash[..16]))
}

/// Encrypt/decrypt with AES-128-ECB (used for key wrapping in Mega).
/// Input must be a multiple of 16 bytes.
pub fn aes_ecb_encrypt(key: &[u8], data: &[u8]) -> Result<Vec<u8>, CryptoError> {
    if key.len() != 16 {
        return Err(CryptoError::InvalidInput("ECB key must be 16 bytes".into()));
    }
    if data.is_empty() || data.len() % 16 != 0 {
        return Err(CryptoError::InvalidInput("ECB data must be multiple of 16 bytes".into()));
    }
    let cipher = Aes128::new_from_slice(key)
        .map_err(|_| CryptoError::InvalidInput("invalid ECB key".into()))?;
    let mut result = data.to_vec();
    for chunk in result.chunks_exact_mut(16) {
        let block = aes::Block::from_mut_slice(chunk);
        cipher.encrypt_block(block);
    }
    Ok(result)
}

/// Decrypt with AES-128-ECB.
pub fn aes_ecb_decrypt(key: &[u8], data: &[u8]) -> Result<Vec<u8>, CryptoError> {
    if key.len() != 16 {
        return Err(CryptoError::InvalidInput("ECB key must be 16 bytes".into()));
    }
    if data.is_empty() || data.len() % 16 != 0 {
        return Err(CryptoError::InvalidInput("ECB data must be multiple of 16 bytes".into()));
    }
    let cipher = Aes128::new_from_slice(key)
        .map_err(|_| CryptoError::InvalidInput("invalid ECB key".into()))?;
    let mut result = data.to_vec();
    for chunk in result.chunks_exact_mut(16) {
        let block = aes::Block::from_mut_slice(chunk);
        cipher.decrypt_block(block);
    }
    Ok(result)
}

/// Encrypt file content with AES-128-CTR.
/// The key is 32 bytes: first 16 bytes are the AES key, last 16 bytes contain the nonce/counter.
/// Mega uses the second 16 bytes as the initial counter block (big-endian increment).
pub fn aes_ctr_encrypt(key: &[u8], data: &[u8]) -> Result<Vec<u8>, CryptoError> {
    if key.len() != 32 {
        return Err(CryptoError::InvalidInput("CTR key must be 32 bytes".into()));
    }
    let aes_key = &key[..16];
    let counter_init = &key[16..];
    let cipher = Aes128::new_from_slice(aes_key)
        .map_err(|_| CryptoError::InvalidInput("invalid CTR key".into()))?;
    let mut result = Vec::with_capacity(data.len());
    let mut counter = [0u8; 16];
    counter.copy_from_slice(counter_init);
    for chunk in data.chunks(16) {
        let mut keystream = aes::Block::from(counter);
        cipher.encrypt_block(&mut keystream);
        let ks: [u8; 16] = keystream.into();
        for (i, &byte) in chunk.iter().enumerate() {
            result.push(byte ^ ks[i]);
        }
        increment_counter(&mut counter);
    }
    Ok(result)
}

/// Decrypt file content with AES-128-CTR (same operation as encrypt for CTR mode).
pub fn aes_ctr_decrypt(key: &[u8], data: &[u8]) -> Result<Vec<u8>, CryptoError> {
    aes_ctr_encrypt(key, data)
}

fn increment_counter(counter: &mut [u8; 16]) {
    for i in (0..16).rev() {
        counter[i] = counter[i].wrapping_add(1);
        if counter[i] != 0 {
            break;
        }
    }
}

/// Encrypt attributes with AES-128-CBC using a zero IV.
/// Input is padded to a multiple of 16 bytes with zeros.
pub fn encrypt_attributes(key: &[u8], plaintext: &[u8]) -> Result<Vec<u8>, CryptoError> {
    if key.len() != 16 {
        return Err(CryptoError::InvalidInput("attribute key must be 16 bytes".into()));
    }
    let mut padded = plaintext.to_vec();
    let pad_len = 16 - (padded.len() % 16);
    if pad_len < 16 {
        padded.extend_from_slice(&vec![0u8; pad_len]);
    }
    // Add a full block of zeros if already aligned (Mega convention)
    if padded.len() == plaintext.len() {
        padded.extend_from_slice(&vec![0u8; 16]);
    }
    // Prefix with "MEGA" magic
    let mut prefixed = b"MEGA".to_vec();
    prefixed.extend_from_slice(&padded);
    // Pad to multiple of 16
    while prefixed.len() % 16 != 0 {
        prefixed.push(0);
    }
    aes_cbc_encrypt(key, &prefixed)
}

/// Decrypt attributes with AES-128-CBC.
pub fn decrypt_attributes(key: &[u8], ciphertext: &[u8]) -> Result<Vec<u8>, CryptoError> {
    if key.len() != 16 {
        return Err(CryptoError::InvalidInput("attribute key must be 16 bytes".into()));
    }
    let decrypted = aes_cbc_decrypt(key, ciphertext)?;
    if decrypted.len() < 4 || &decrypted[..4] != b"MEGA" {
        return Err(CryptoError::InvalidInput("invalid attribute magic".into()));
    }
    // Strip trailing zeros
    let mut end = decrypted.len();
    while end > 4 && decrypted[end - 1] == 0 {
        end -= 1;
    }
    Ok(decrypted[4..end].to_vec())
}

/// AES-128-CBC encryption with zero IV.
fn aes_cbc_encrypt(key: &[u8], data: &[u8]) -> Result<Vec<u8>, CryptoError> {
    if data.len() % 16 != 0 {
        return Err(CryptoError::InvalidInput("CBC data must be multiple of 16".into()));
    }
    let cipher = Aes128::new_from_slice(key)
        .map_err(|_| CryptoError::InvalidInput("invalid CBC key".into()))?;
    let mut result = Vec::with_capacity(data.len());
    let mut prev = [0u8; 16];
    for chunk in data.chunks_exact(16) {
        let mut block = [0u8; 16];
        for i in 0..16 {
            block[i] = chunk[i] ^ prev[i];
        }
        let mut enc = aes::Block::from(block);
        cipher.encrypt_block(&mut enc);
        prev = enc.into();
        result.extend_from_slice(&prev);
    }
    Ok(result)
}

/// AES-128-CBC decryption with zero IV.
fn aes_cbc_decrypt(key: &[u8], data: &[u8]) -> Result<Vec<u8>, CryptoError> {
    if data.len() % 16 != 0 {
        return Err(CryptoError::InvalidInput("CBC data must be multiple of 16".into()));
    }
    let cipher = Aes128::new_from_slice(key)
        .map_err(|_| CryptoError::InvalidInput("invalid CBC key".into()))?;
    let mut result = Vec::with_capacity(data.len());
    let mut prev = [0u8; 16];
    for chunk in data.chunks_exact(16) {
        let mut block_bytes = [0u8; 16];
        block_bytes.copy_from_slice(chunk);
        let saved = block_bytes;
        let mut block = aes::Block::from(block_bytes);
        cipher.decrypt_block(&mut block);
        let decrypted: [u8; 16] = block.into();
        for i in 0..16 {
            result.push(decrypted[i] ^ prev[i]);
        }
        prev = saved;
    }
    Ok(result)
}

/// Unwrap a node key encrypted with AES-ECB.
/// Mega node keys are 32 bytes (for files) or 16 bytes (for folders).
pub fn unwrap_node_key(encrypted_key: &[u8], master_key: &[u8]) -> Result<Vec<u8>, CryptoError> {
    aes_ecb_decrypt(master_key, encrypted_key)
}

/// Generate a random node key (32 bytes for files: 16-byte AES key + 16-byte nonce/counter).
pub fn generate_node_key() -> Result<Vec<u8>, CryptoError> {
    let mut key = vec![0u8; 32];
    fill_random(&mut key)?;
    Ok(key)
}

/// Generate a random 16-byte key.
pub fn generate_random_key() -> Result<Vec<u8>, CryptoError> {
    let mut key = vec![0u8; 16];
    fill_random(&mut key)?;
    Ok(key)
}

/// Base64 encode with Mega's URL-safe alphabet (no padding, - and _ instead of + and /).
pub fn base64_encode_urlsafe(data: &[u8]) -> String {
    use base64::Engine;
    base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(data)
}

/// Base64 decode with Mega's URL-safe alphabet.
pub fn base64_decode_urlsafe(data: &str) -> Result<Vec<u8>, CryptoError> {
    use base64::Engine;
    base64::engine::general_purpose::URL_SAFE_NO_PAD
        .decode(data)
        .map_err(|e| CryptoError::InvalidInput(format!("base64 decode: {e}")))
}

/// Standard base64 encode.
pub fn base64_encode(data: &[u8]) -> String {
    use base64::Engine;
    base64::engine::general_purpose::STANDARD.encode(data)
}

/// Standard base64 decode.
pub fn base64_decode(data: &str) -> Result<Vec<u8>, CryptoError> {
    use base64::Engine;
    base64::engine::general_purpose::STANDARD
        .decode(data)
        .map_err(|e| CryptoError::InvalidInput(format!("base64 decode: {e}")))
}

/// Convert Mega base64 to bytes (handles both standard and URL-safe).
pub fn mega_base64_decode(data: &str) -> Result<Vec<u8>, CryptoError> {
    base64_decode_urlsafe(data)
        .or_else(|_| base64_decode(data))
}

/// Convert bytes to Mega base64 (URL-safe).
pub fn mega_base64_encode(data: &[u8]) -> String {
    base64_encode_urlsafe(data)
}

/// Parse a Mega TLV (Type-Length-Value) attribute string.
/// Returns a map of attribute type to value.
pub fn parse_tlv(data: &[u8]) -> Result<Vec<(u16, Vec<u8>)>, CryptoError> {
    let mut result = Vec::new();
    let mut offset = 0;
    while offset + 4 <= data.len() {
        let attr_type = u16::from_be_bytes([data[offset], data[offset + 1]]);
        let length = u16::from_be_bytes([data[offset + 2], data[offset + 3]]) as usize;
        offset += 4;
        if offset + length > data.len() {
            return Err(CryptoError::InvalidInput("TLV length exceeds data".into()));
        }
        result.push((attr_type, data[offset..offset + length].to_vec()));
        offset += length;
        // Align to 4-byte boundary
        while offset % 4 != 0 && offset < data.len() {
            offset += 1;
        }
    }
    Ok(result)
}

/// Build a Mega TLV attribute string.
pub fn build_tlv(attributes: &[(u16, Vec<u8>)]) -> Vec<u8> {
    let mut result = Vec::new();
    for (attr_type, value) in attributes {
        result.extend_from_slice(&attr_type.to_be_bytes());
        result.extend_from_slice(&(value.len() as u16).to_be_bytes());
        result.extend_from_slice(value);
        while result.len() % 4 != 0 {
            result.push(0);
        }
    }
    result
}

/// Compute SHA-256 hash.
pub fn sha256(data: &[u8]) -> Vec<u8> {
    use sha2::{Digest, Sha256};
    let mut hasher = Sha256::new();
    hasher.update(data);
    hasher.finalize().to_vec()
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
    fn test_derive_master_key() {
        let key = derive_master_key("test@example.com", "password").unwrap();
        assert_eq!(key.len(), 16);
        // Same inputs produce same output
        let key2 = derive_master_key("test@example.com", "password").unwrap();
        assert_eq!(key, key2);
        // Case-insensitive email
        let key3 = derive_master_key("TEST@example.com", "password").unwrap();
        assert_eq!(key, key3);
        // Different password produces different output
        let key4 = derive_master_key("test@example.com", "different").unwrap();
        assert_ne!(key, key4);
    }

    #[test]
    fn test_derive_master_key_rejects_empty() {
        assert!(derive_master_key("", "password").is_err());
        assert!(derive_master_key("test@example.com", "").is_err());
    }

    #[test]
    fn test_aes_ecb_roundtrip() {
        let key = [0x42u8; 16];
        let plaintext = b"0123456789ABCDEF0123456789ABCDEF";
        let encrypted = aes_ecb_encrypt(&key, plaintext).unwrap();
        assert_eq!(encrypted.len(), plaintext.len());
        assert_ne!(encrypted, plaintext);
        let decrypted = aes_ecb_decrypt(&key, &encrypted).unwrap();
        assert_eq!(decrypted, plaintext);
    }

    #[test]
    fn test_aes_ecb_rejects_bad_length() {
        let key = [0x42u8; 16];
        assert!(aes_ecb_encrypt(&key, b"short").is_err());
        assert!(aes_ecb_encrypt(&[0u8; 8], b"0123456789ABCDEF").is_err());
    }

    #[test]
    fn test_aes_ctr_roundtrip() {
        let key = generate_node_key().unwrap();
        let plaintext = b"Hello, Mega.io! This is a test of CTR mode encryption.";
        let encrypted = aes_ctr_encrypt(&key, plaintext).unwrap();
        assert_eq!(encrypted.len(), plaintext.len());
        assert_ne!(encrypted, plaintext);
        let decrypted = aes_ctr_decrypt(&key, &encrypted).unwrap();
        assert_eq!(decrypted, plaintext);
    }

    #[test]
    fn test_aes_ctr_empty() {
        let key = generate_node_key().unwrap();
        let encrypted = aes_ctr_encrypt(&key, b"").unwrap();
        assert_eq!(encrypted.len(), 0);
        let decrypted = aes_ctr_decrypt(&key, &encrypted).unwrap();
        assert_eq!(decrypted.len(), 0);
    }

    #[test]
    fn test_attributes_roundtrip() {
        let key = [0x42u8; 16];
        let attrs = br#"{"n":"filename.txt"}"#;
        let encrypted = encrypt_attributes(&key, attrs).unwrap();
        let decrypted = decrypt_attributes(&key, &encrypted).unwrap();
        assert_eq!(decrypted, attrs);
    }

    #[test]
    fn test_base64_urlsafe_roundtrip() {
        let data = b"hello world";
        let encoded = base64_encode_urlsafe(data);
        let decoded = base64_decode_urlsafe(&encoded).unwrap();
        assert_eq!(decoded, data);
    }

    #[test]
    fn test_tlv_roundtrip() {
        let attrs = vec![
            (1u16, b"filename.txt".to_vec()),
            (2u16, vec![0u8; 32]),
        ];
        let encoded = build_tlv(&attrs);
        let decoded = parse_tlv(&encoded).unwrap();
        assert_eq!(decoded.len(), 2);
        assert_eq!(decoded[0].0, 1);
        assert_eq!(decoded[0].1, b"filename.txt");
        assert_eq!(decoded[1].0, 2);
        assert_eq!(decoded[1].1, vec![0u8; 32]);
    }

    #[test]
    fn test_generate_node_key_unique() {
        let k1 = generate_node_key().unwrap();
        let k2 = generate_node_key().unwrap();
        assert_eq!(k1.len(), 32);
        assert_eq!(k2.len(), 32);
        assert_ne!(k1, k2);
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
