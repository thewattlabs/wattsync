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

#![allow(clippy::manual_is_multiple_of)]
#![allow(clippy::manual_range_contains)]
#![allow(clippy::needless_range_loop)]
#![allow(clippy::useless_vec)]
#![allow(clippy::chunks_exact_to_as_chunks)]
#![allow(deprecated)]

use aes::cipher::{BlockCipherDecrypt, BlockCipherEncrypt, KeyInit};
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
        return Err(CryptoError::InvalidInput(
            "email and password required".into(),
        ));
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
        return Err(CryptoError::InvalidInput(
            "master key must be 16 bytes".into(),
        ));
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
        return Err(CryptoError::InvalidInput(
            "ECB data must be multiple of 16 bytes".into(),
        ));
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
        return Err(CryptoError::InvalidInput(
            "ECB data must be multiple of 16 bytes".into(),
        ));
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
        let mut ks = counter;
        cipher.encrypt_block((&mut ks).into());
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
        return Err(CryptoError::InvalidInput(
            "attribute key must be 16 bytes".into(),
        ));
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
        return Err(CryptoError::InvalidInput(
            "attribute key must be 16 bytes".into(),
        ));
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
        return Err(CryptoError::InvalidInput(
            "CBC data must be multiple of 16".into(),
        ));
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
        cipher.encrypt_block((&mut block).into());
        prev = block;
        result.extend_from_slice(&prev);
    }
    Ok(result)
}

/// AES-128-CBC decryption with zero IV.
fn aes_cbc_decrypt(key: &[u8], data: &[u8]) -> Result<Vec<u8>, CryptoError> {
    if data.len() % 16 != 0 {
        return Err(CryptoError::InvalidInput(
            "CBC data must be multiple of 16".into(),
        ));
    }
    let cipher = Aes128::new_from_slice(key)
        .map_err(|_| CryptoError::InvalidInput("invalid CBC key".into()))?;
    let mut result = Vec::with_capacity(data.len());
    let mut prev = [0u8; 16];
    for chunk in data.chunks_exact(16) {
        let mut block_bytes = [0u8; 16];
        block_bytes.copy_from_slice(chunk);
        let saved = block_bytes;
        cipher.decrypt_block((&mut block_bytes).into());
        let decrypted = block_bytes;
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
    base64_decode_urlsafe(data).or_else(|_| base64_decode(data))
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

// ============================================================================
// RSA key sharing (for Mega shared nodes)
// Implemented with num-bigint since the `rsa` crate was removed due to
// RUSTSEC-2023-0071. Uses simplified RSA without OAEP padding, matching
// Mega's legacy key sharing format.
// ============================================================================

use num_bigint::{BigInt, BigUint, Sign};
use num_traits::{One, Zero};

/// RSA key pair for Mega key sharing.
pub struct MegaRsaKeyPair {
    pub n: BigUint,
    pub e: BigUint,
    pub d: BigUint,
    pub p: BigUint,
    pub q: BigUint,
}

/// RSA public key (n, e) for sharing.
pub struct MegaRsaPublicKey {
    pub n: BigUint,
    pub e: BigUint,
}

impl MegaRsaKeyPair {
    /// Extract the public key component.
    pub fn public_key(&self) -> MegaRsaPublicKey {
        MegaRsaPublicKey {
            n: self.n.clone(),
            e: self.e.clone(),
        }
    }

    /// Serialize private key components as Mega format: p, q, d as base64url.
    pub fn serialize_private(&self) -> String {
        let p_bytes = self.p.to_bytes_be();
        let q_bytes = self.q.to_bytes_be();
        let d_bytes = self.d.to_bytes_be();
        let mut result = Vec::new();
        result.extend_from_slice(&(p_bytes.len() as u16).to_be_bytes());
        result.extend_from_slice(&p_bytes);
        result.extend_from_slice(&(q_bytes.len() as u16).to_be_bytes());
        result.extend_from_slice(&q_bytes);
        result.extend_from_slice(&(d_bytes.len() as u16).to_be_bytes());
        result.extend_from_slice(&d_bytes);
        base64_encode_urlsafe(&result)
    }

    /// Serialize public key as Mega format: n, e as base64url.
    pub fn serialize_public(&self) -> String {
        let n_bytes = self.n.to_bytes_be();
        let e_bytes = self.e.to_bytes_be();
        let mut result = Vec::new();
        result.extend_from_slice(&(n_bytes.len() as u16).to_be_bytes());
        result.extend_from_slice(&n_bytes);
        result.extend_from_slice(&(e_bytes.len() as u16).to_be_bytes());
        result.extend_from_slice(&e_bytes);
        base64_encode_urlsafe(&result)
    }
}

/// Generate an RSA key pair for Mega key sharing.
/// Uses e=65537. For testing, use smaller bit sizes (512+).
/// Note: Prime generation with Miller-Rabin is slow for large keys.
/// Production use should use a dedicated RSA library.
pub fn generate_rsa_keypair(bits: usize) -> Result<MegaRsaKeyPair, CryptoError> {
    if bits < 256 || bits > 4096 {
        return Err(CryptoError::InvalidInput(
            "RSA bits must be 256-4096".into(),
        ));
    }
    let e = BigUint::from(65537u32);

    let p = generate_prime(bits / 2)?;
    let q = generate_prime(bits / 2)?;
    if p == q {
        return generate_rsa_keypair(bits); // Retry with new primes
    }

    let n = &p * &q;
    let phi = (&p - BigUint::one()) * (&q - BigUint::one());

    let d = mod_inverse(&e, &phi)
        .ok_or_else(|| CryptoError::Kdf("e is not invertible mod phi".into()))?;

    Ok(MegaRsaKeyPair { n, e, d, p, q })
}

/// Encrypt data with RSA public key.
/// Input is treated as a big-endian integer.
pub fn rsa_encrypt(public_key: &MegaRsaPublicKey, data: &[u8]) -> Result<Vec<u8>, CryptoError> {
    let m = BigUint::from_bytes_be(data);
    if m >= public_key.n {
        return Err(CryptoError::InvalidInput(
            "message too large for RSA key".into(),
        ));
    }
    let c = m.modpow(&public_key.e, &public_key.n);
    let result = c.to_bytes_be();
    let key_bytes = (public_key.n.bits() as usize).div_ceil(8);
    if result.len() < key_bytes {
        let mut padded = vec![0u8; key_bytes - result.len()];
        padded.extend_from_slice(&result);
        Ok(padded)
    } else {
        Ok(result)
    }
}

/// Decrypt data with RSA private key.
pub fn rsa_decrypt(keypair: &MegaRsaKeyPair, data: &[u8]) -> Result<Vec<u8>, CryptoError> {
    let c = BigUint::from_bytes_be(data);
    if c >= keypair.n {
        return Err(CryptoError::InvalidInput(
            "ciphertext too large for RSA key".into(),
        ));
    }
    let m = c.modpow(&keypair.d, &keypair.n);
    Ok(m.to_bytes_be())
}

/// Parse a Mega-format RSA public key from base64url.
pub fn parse_rsa_public_key(data: &str) -> Result<MegaRsaPublicKey, CryptoError> {
    let bytes = base64_decode_urlsafe(data)?;
    if bytes.len() < 4 {
        return Err(CryptoError::InvalidInput("RSA public key too short".into()));
    }
    let n_len = u16::from_be_bytes([bytes[0], bytes[1]]) as usize;
    if bytes.len() < 2 + n_len + 2 {
        return Err(CryptoError::InvalidInput("RSA public key truncated".into()));
    }
    let n = BigUint::from_bytes_be(&bytes[2..2 + n_len]);
    let e_len_pos = 2 + n_len;
    let e_len = u16::from_be_bytes([bytes[e_len_pos], bytes[e_len_pos + 1]]) as usize;
    if bytes.len() < e_len_pos + 2 + e_len {
        return Err(CryptoError::InvalidInput("RSA public key truncated".into()));
    }
    let e = BigUint::from_bytes_be(&bytes[e_len_pos + 2..e_len_pos + 2 + e_len]);
    Ok(MegaRsaPublicKey { n, e })
}

/// Parse a Mega-format RSA private key from base64url.
pub fn parse_rsa_private_key(data: &str) -> Result<MegaRsaKeyPair, CryptoError> {
    let bytes = base64_decode_urlsafe(data)?;
    if bytes.len() < 6 {
        return Err(CryptoError::InvalidInput(
            "RSA private key too short".into(),
        ));
    }
    let mut offset = 2;
    let p_len = u16::from_be_bytes([bytes[0], bytes[1]]) as usize;
    if bytes.len() < offset + p_len + 2 {
        return Err(CryptoError::InvalidInput(
            "RSA private key truncated".into(),
        ));
    }
    let p = BigUint::from_bytes_be(&bytes[offset..offset + p_len]);
    offset += p_len;
    let q_len = u16::from_be_bytes([bytes[offset], bytes[offset + 1]]) as usize;
    offset += 2;
    if bytes.len() < offset + q_len + 2 {
        return Err(CryptoError::InvalidInput(
            "RSA private key truncated".into(),
        ));
    }
    let q = BigUint::from_bytes_be(&bytes[offset..offset + q_len]);
    offset += q_len;
    let d_len = u16::from_be_bytes([bytes[offset], bytes[offset + 1]]) as usize;
    offset += 2;
    if bytes.len() < offset + d_len {
        return Err(CryptoError::InvalidInput(
            "RSA private key truncated".into(),
        ));
    }
    let d = BigUint::from_bytes_be(&bytes[offset..offset + d_len]);
    let n = &p * &q;
    let e = BigUint::from(65537u32);
    Ok(MegaRsaKeyPair { n, e, d, p, q })
}

/// Encrypt a node key for sharing with another user's RSA public key.
pub fn share_node_key(
    node_key: &[u8],
    recipient_public_key: &MegaRsaPublicKey,
) -> Result<String, CryptoError> {
    let encrypted = rsa_encrypt(recipient_public_key, node_key)?;
    Ok(base64_encode_urlsafe(&encrypted))
}

/// Decrypt a shared node key using our RSA private key.
pub fn unshare_node_key(
    encrypted_key: &str,
    keypair: &MegaRsaKeyPair,
) -> Result<Vec<u8>, CryptoError> {
    let encrypted = base64_decode_urlsafe(encrypted_key)?;
    rsa_decrypt(keypair, &encrypted)
}

// --- Prime generation and modular arithmetic helpers ---

fn generate_prime(bits: usize) -> Result<BigUint, CryptoError> {
    use rand::RngCore;
    let mut rng = rand::rngs::OsRng;
    let bytes_needed = bits.div_ceil(8);
    for _ in 0..500 {
        let mut candidate_bytes = vec![0u8; bytes_needed];
        rng.try_fill_bytes(&mut candidate_bytes)
            .map_err(|e| CryptoError::Kdf(format!("randomness failed: {e}")))?;
        candidate_bytes[0] |= 0x80;
        let last = candidate_bytes.len() - 1;
        candidate_bytes[last] |= 1;
        let candidate = BigUint::from_bytes_be(&candidate_bytes);
        if is_probable_prime(&candidate, 10) {
            return Ok(candidate);
        }
    }
    Err(CryptoError::Kdf("failed to generate prime".into()))
}

fn is_probable_prime(n: &BigUint, rounds: usize) -> bool {
    if n < &BigUint::from(2u32) {
        return false;
    }
    if n == &BigUint::from(2u32) || n == &BigUint::from(3u32) {
        return true;
    }
    if n % BigUint::from(2u32) == BigUint::zero() {
        return false;
    }

    let one = BigUint::one();
    let two = BigUint::from(2u32);
    let n_minus_one = n - &one;
    let mut d = n_minus_one.clone();
    let mut r = 0usize;
    while &d % &two == BigUint::zero() {
        d /= &two;
        r += 1;
    }

    use rand::RngCore;
    let mut rng = rand::rngs::OsRng;
    'outer: for _ in 0..rounds {
        let n_bytes = n.to_bytes_be();
        let mut a_bytes = vec![0u8; n_bytes.len()];
        if rng.try_fill_bytes(&mut a_bytes).is_err() {
            return false;
        }
        let a = BigUint::from_bytes_be(&a_bytes) % (n - BigUint::from(3u32)) + &two;

        let mut x = a.modpow(&d, n);
        if x == one || x == n_minus_one {
            continue;
        }
        for _ in 0..r.saturating_sub(1) {
            x = (&x * &x) % n;
            if x == n_minus_one {
                continue 'outer;
            }
        }
        return false;
    }
    true
}

fn mod_inverse(a: &BigUint, m: &BigUint) -> Option<BigUint> {
    let a_int = BigInt::from_biguint(Sign::Plus, a.clone());
    let m_int = BigInt::from_biguint(Sign::Plus, m.clone());
    let (g, x, _) = extended_gcd_int(&a_int, &m_int);
    if g != BigInt::from(1) {
        None
    } else {
        let result = ((x % &m_int) + &m_int) % &m_int;
        result.to_biguint()
    }
}

fn extended_gcd_int(a: &BigInt, b: &BigInt) -> (BigInt, BigInt, BigInt) {
    if b.is_zero() {
        return (a.clone(), BigInt::from(1), BigInt::from(0));
    }
    let (g, x, y) = extended_gcd_int(b, &(a % b));
    let q = a / b;
    (g, y.clone(), x - q * y)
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
        let attrs = vec![(1u16, b"filename.txt".to_vec()), (2u16, vec![0u8; 32])];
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

    #[test]
    fn test_rsa_keypair_generation() {
        // Use 512-bit keys for fast testing
        let keypair = generate_rsa_keypair(512).unwrap();
        assert!(keypair.n.bits() >= 511);
        assert_eq!(keypair.e, BigUint::from(65537u32));
        assert!(!keypair.d.is_zero());
        assert!(!keypair.p.is_zero());
        assert!(!keypair.q.is_zero());
        assert_eq!(keypair.n, &keypair.p * &keypair.q);
    }

    #[test]
    fn test_rsa_encrypt_decrypt_roundtrip() {
        let keypair = generate_rsa_keypair(512).unwrap();
        let public_key = keypair.public_key();
        let message = b"hello";
        let encrypted = rsa_encrypt(&public_key, message).unwrap();
        assert_ne!(encrypted, message);
        let decrypted = rsa_decrypt(&keypair, &encrypted).unwrap();
        assert_eq!(decrypted, message);
    }

    #[test]
    fn test_rsa_serialize_parse_public_key() {
        let keypair = generate_rsa_keypair(512).unwrap();
        let serialized = keypair.serialize_public();
        let parsed = parse_rsa_public_key(&serialized).unwrap();
        assert_eq!(parsed.n, keypair.n);
        assert_eq!(parsed.e, keypair.e);
    }

    #[test]
    fn test_rsa_serialize_parse_private_key() {
        let keypair = generate_rsa_keypair(512).unwrap();
        let serialized = keypair.serialize_private();
        let parsed = parse_rsa_private_key(&serialized).unwrap();
        assert_eq!(parsed.n, keypair.n);
        assert_eq!(parsed.d, keypair.d);
        assert_eq!(parsed.p, keypair.p);
        assert_eq!(parsed.q, keypair.q);
    }

    #[test]
    fn test_rsa_share_unshare_node_key() {
        let keypair = generate_rsa_keypair(512).unwrap();
        let public_key = keypair.public_key();
        let node_key = generate_node_key().unwrap();

        let shared = share_node_key(&node_key, &public_key).unwrap();
        let unshared = unshare_node_key(&shared, &keypair).unwrap();
        assert_eq!(unshared, node_key);
    }

    #[test]
    fn test_rsa_encrypt_rejects_oversized_message() {
        let keypair = generate_rsa_keypair(512).unwrap();
        let public_key = keypair.public_key();
        // Message larger than the modulus
        let large_message = vec![0xFFu8; 128];
        assert!(rsa_encrypt(&public_key, &large_message).is_err());
    }

    #[test]
    fn test_rsa_parse_rejects_invalid_data() {
        assert!(parse_rsa_public_key("invalid").is_err());
        assert!(parse_rsa_public_key("").is_err());
        assert!(parse_rsa_private_key("invalid").is_err());
        assert!(parse_rsa_private_key("").is_err());
    }
}
