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

// ============================================================================
// SRP-6a (Secure Remote Password) client implementation
// The group parameters (N, g, s) are provided by the server during auth.
// ============================================================================

use num_bigint::BigUint;
use num_traits::{One, Zero};

/// SRP-6a client session.
pub struct SrpClient {
    n: BigUint,
    g: BigUint,
    k: BigUint,
    a: BigUint,
    pub a_pub: BigUint,
}

impl SrpClient {
    /// Create a new SRP client with server-provided group parameters.
    ///
    /// # Arguments
    /// * `modulus_hex` - The SRP group modulus N (hex-encoded, from server)
    /// * `generator` - The generator g (typically 2)
    pub fn new(modulus_hex: &str, generator: u32) -> Result<Self, CryptoError> {
        let n = BigUint::parse_bytes(modulus_hex.as_bytes(), 16)
            .ok_or_else(|| CryptoError::InvalidInput("invalid SRP modulus".into()))?;
        if n.is_zero() {
            return Err(CryptoError::InvalidInput("SRP modulus is zero".into()));
        }
        let g = BigUint::from(generator);
        // k = H(N | PAD(g)) — for SRP-6a with SHA-256
        let n_bytes = n.to_bytes_be();
        let g_bytes = g.to_bytes_be();
        let mut k_input = n_bytes.clone();
        let pad_len = n_bytes.len().saturating_sub(g_bytes.len());
        k_input.extend_from_slice(&vec![0u8; pad_len]);
        k_input.extend_from_slice(&g_bytes);
        let k_hash = sha256(&k_input);
        let k = BigUint::from_bytes_be(&k_hash);
        // Generate random private key a (32 bytes)
        let mut a_bytes = vec![0u8; 32];
        fill_random(&mut a_bytes)?;
        let a = BigUint::from_bytes_be(&a_bytes);
        let a_pub = g.modpow(&a, &n);
        Ok(Self { n, g, k, a, a_pub })
    }

    /// Get the client public key A as bytes.
    pub fn public_key_bytes(&self) -> Vec<u8> {
        self.a_pub.to_bytes_be()
    }

    /// Compute the session key and client proof.
    ///
    /// # Arguments
    /// * `username` - The username (email)
    /// * `password` - The password
    /// * `salt` - The salt from the server (s)
    /// * `server_public_key` - The server public key (B)
    ///
    /// # Returns
    /// * `(session_key, client_proof)` - The shared session key K and client proof M1
    pub fn compute_session(
        &self,
        username: &str,
        password: &str,
        salt: &[u8],
        server_public_key: &[u8],
    ) -> Result<(Vec<u8>, Vec<u8>), CryptoError> {
        let b = BigUint::from_bytes_be(server_public_key);
        if b.is_zero() || b >= self.n {
            return Err(CryptoError::InvalidInput("invalid server public key".into()));
        }
        // x = H(s | H(username:password))
        let up = format!("{}:{}", username, password);
        let up_hash = sha256(up.as_bytes());
        let mut x_input = salt.to_vec();
        x_input.extend_from_slice(&up_hash);
        let x_hash = sha256(&x_input);
        let x = BigUint::from_bytes_be(&x_hash);
        // u = H(PAD(A) | PAD(B))
        let a_bytes = self.a_pub.to_bytes_be();
        let b_bytes = b.to_bytes_be();
        let pad_len = self.n.to_bytes_be().len();
        let mut u_input = vec![0u8; pad_len.saturating_sub(a_bytes.len())];
        u_input.extend_from_slice(&a_bytes);
        u_input.extend_from_slice(&vec![0u8; pad_len.saturating_sub(b_bytes.len())]);
        u_input.extend_from_slice(&b_bytes);
        let u_hash = sha256(&u_input);
        let u = BigUint::from_bytes_be(&u_hash);
        if u.is_zero() {
            return Err(CryptoError::InvalidInput("SRP u is zero".into()));
        }
        // S = (B - k * g^x) ^ (a + u * x) mod N
        let gx = self.g.modpow(&x, &self.n);
        let kgx = (&self.k * &gx) % &self.n;
        let base = if b >= kgx {
            (b - kgx) % &self.n
        } else {
            (&b + &self.n - kgx) % &self.n
        };
        let exponent = &self.a + &u * &x;
        let s = base.modpow(&exponent, &self.n);
        let s_bytes = s.to_bytes_be();
        // K = H(S)
        let session_key = sha256(&s_bytes);
        // M1 = H(H(N) XOR H(g) | H(username) | s | A | B | K)
        let n_hash = sha256(&self.n.to_bytes_be());
        let g_hash = sha256(&self.g.to_bytes_be());
        let xor_hash: Vec<u8> = n_hash.iter().zip(g_hash.iter()).map(|(a, b)| a ^ b).collect();
        let username_hash = sha256(username.as_bytes());
        let mut m1_input = xor_hash;
        m1_input.extend_from_slice(&username_hash);
        m1_input.extend_from_slice(salt);
        m1_input.extend_from_slice(&a_bytes);
        m1_input.extend_from_slice(&b_bytes);
        m1_input.extend_from_slice(&session_key);
        let client_proof = sha256(&m1_input);
        Ok((session_key, client_proof))
    }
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

    #[test]
    fn test_srp_client_creation() {
        // Use a small test prime for fast testing
        let modulus = "EEAF0AB9ADB38DD69C33F80AFA8FC5E86072618775FF3C0B9EA2306C0DF1052DD926DBD7D0F62F5D1781E0200A0C63C4B9CC5F63D9A8F9F9DC3C4E4F9C4F4A4F8B0B4A4F9C4F4A4F8B0B4A4F9C4F4A4F8B0B4A4F9C4F4A4F8B0B4A4F9C4F4A4F8B0B4A4F9C4F4A4F8B0B4A4F9C4F4A4F8B0B";
        let client = SrpClient::new(modulus, 2);
        assert!(client.is_ok());
        let client = client.unwrap();
        assert!(!client.public_key_bytes().is_empty());
    }

    #[test]
    fn test_srp_client_rejects_invalid_modulus() {
        assert!(SrpClient::new("not-hex", 2).is_err());
        assert!(SrpClient::new("0", 2).is_err());
    }

    #[test]
    fn test_srp_session_computation() {
        // Use a small test prime for fast testing
        let modulus = "EEAF0AB9ADB38DD69C33F80AFA8FC5E86072618775FF3C0B9EA2306C0DF1052DD926DBD7D0F62F5D1781E0200A0C63C4B9CC5F63D9A8F9F9DC3C4E4F9C4F4A4F8B0B4A4F9C4F4A4F8B0B4A4F9C4F4A4F8B0B4A4F9C4F4A4F8B0B4A4F9C4F4A4F8B0B4A4F9C4F4A4F8B0B";
        let client = SrpClient::new(modulus, 2).unwrap();
        let salt = b"test-salt-12345";
        // Simulate a server public key (in real usage, this comes from the server)
        let server_pub = client.public_key_bytes();
        let result = client.compute_session("user@test.com", "password", salt, &server_pub);
        assert!(result.is_ok());
        let (session_key, proof) = result.unwrap();
        assert_eq!(session_key.len(), 32);
        assert_eq!(proof.len(), 32);
    }

    #[test]
    fn test_srp_rejects_zero_server_key() {
        let modulus = "EEAF0AB9ADB38DD69C33F80AFA8FC5E86072618775FF3C0B9EA2306C0DF1052DD926DBD7D0F62F5D1781E0200A0C63C4B9CC5F63D9A8F9F9DC3C4E4F9C4F4A4F8B0B4A4F9C4F4A4F8B0B4A4F9C4F4A4F8B0B4A4F9C4F4A4F8B0B4A4F9C4F4A4F8B0B4A4F9C4F4A4F8B0B";
        let client = SrpClient::new(modulus, 2).unwrap();
        let result = client.compute_session("user@test.com", "password", b"salt", &[0u8; 32]);
        assert!(result.is_err());
    }
}
