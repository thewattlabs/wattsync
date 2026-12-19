use aes_gcm::aead::{Aead, KeyInit, Payload};
use aes_gcm::{Aes256Gcm, Nonce};
use rand::RngCore;

use crate::error::CryptoError;

pub const HEADER_LEN: usize = 68;
pub const CHUNK_CLEARTEXT_LEN: usize = 32 * 1024;
pub const CHUNK_CIPHERTEXT_LEN: usize = CHUNK_CLEARTEXT_LEN + 12 + 16;
const NONCE_LEN: usize = 12;
const TAG_LEN: usize = 16;

fn gcm_encrypt(
    key: &[u8],
    nonce: &[u8; NONCE_LEN],
    plaintext: &[u8],
    aad: &[u8],
) -> Result<Vec<u8>, CryptoError> {
    let cipher =
        Aes256Gcm::new_from_slice(key).map_err(|e| CryptoError::Kdf(format!("gcm key: {e}")))?;
    cipher
        .encrypt(
            Nonce::from_slice(nonce),
            Payload {
                msg: plaintext,
                aad,
            },
        )
        .map_err(|e| CryptoError::Encryption(format!("{e}")))
}

fn gcm_decrypt(
    key: &[u8],
    nonce: &[u8; NONCE_LEN],
    ciphertext: &[u8],
    aad: &[u8],
) -> Result<Vec<u8>, CryptoError> {
    let cipher =
        Aes256Gcm::new_from_slice(key).map_err(|e| CryptoError::Kdf(format!("gcm key: {e}")))?;
    cipher
        .decrypt(
            Nonce::from_slice(nonce),
            Payload {
                msg: ciphertext,
                aad,
            },
        )
        .map_err(|e| CryptoError::Decryption(format!("{e}")))
}

pub fn encrypt_file_content(enc_key: &[u8], plaintext: &[u8]) -> Result<Vec<u8>, CryptoError> {
    let mut header_nonce = [0u8; NONCE_LEN];
    rand::rngs::OsRng.fill_bytes(&mut header_nonce);
    let mut content_key = [0u8; 32];
    rand::rngs::OsRng.fill_bytes(&mut content_key);

    let mut payload = Vec::with_capacity(40);
    payload.extend_from_slice(&[0xFF; 8]);
    payload.extend_from_slice(&content_key);
    let encrypted_payload = gcm_encrypt(enc_key, &header_nonce, &payload, &[])?;

    let mut out = Vec::with_capacity(HEADER_LEN + plaintext.len() + 28);
    out.extend_from_slice(&header_nonce);
    out.extend_from_slice(&encrypted_payload);

    for (index, chunk) in plaintext.chunks(CHUNK_CLEARTEXT_LEN).enumerate() {
        let mut nonce = [0u8; NONCE_LEN];
        rand::rngs::OsRng.fill_bytes(&mut nonce);
        let mut aad = Vec::with_capacity(20);
        aad.extend_from_slice(&(index as u64).to_be_bytes());
        aad.extend_from_slice(&header_nonce);
        let encrypted = gcm_encrypt(&content_key, &nonce, chunk, &aad)?;
        out.extend_from_slice(&nonce);
        out.extend_from_slice(&encrypted);
    }
    Ok(out)
}

pub fn decrypt_file_content(enc_key: &[u8], ciphertext: &[u8]) -> Result<Vec<u8>, CryptoError> {
    if ciphertext.len() < HEADER_LEN {
        return Err(CryptoError::InvalidCiphertext(format!(
            "file shorter than header: {}",
            ciphertext.len()
        )));
    }
    let header_nonce: &[u8; NONCE_LEN] = ciphertext[0..NONCE_LEN].try_into().unwrap();
    let payload = gcm_decrypt(
        enc_key,
        header_nonce,
        &ciphertext[NONCE_LEN..HEADER_LEN],
        &[],
    )?;
    if payload.len() != 40 || payload[0..8] != [0xFF; 8] {
        return Err(CryptoError::InvalidCiphertext(
            "invalid header payload".into(),
        ));
    }
    let content_key = &payload[8..40];

    let mut out = Vec::new();
    let mut rest = &ciphertext[HEADER_LEN..];
    let mut index: u64 = 0;
    while !rest.is_empty() {
        let chunk_len = if rest.len() > CHUNK_CIPHERTEXT_LEN {
            CHUNK_CIPHERTEXT_LEN
        } else {
            rest.len()
        };
        if chunk_len < NONCE_LEN + TAG_LEN + 1 {
            return Err(CryptoError::InvalidCiphertext("chunk too short".into()));
        }
        let chunk = &rest[..chunk_len];
        let nonce: &[u8; NONCE_LEN] = chunk[0..NONCE_LEN].try_into().unwrap();
        let mut aad = Vec::with_capacity(20);
        aad.extend_from_slice(&index.to_be_bytes());
        aad.extend_from_slice(header_nonce);
        let plaintext_chunk = gcm_decrypt(content_key, nonce, &chunk[NONCE_LEN..], &aad)?;
        out.extend_from_slice(&plaintext_chunk);
        rest = &rest[chunk_len..];
        index += 1;
    }
    Ok(out)
}

pub fn plaintext_size(ciphertext_len: usize) -> Result<usize, CryptoError> {
    if ciphertext_len < HEADER_LEN {
        return Err(CryptoError::InvalidCiphertext(
            "file shorter than header".into(),
        ));
    }
    let content_len = ciphertext_len - HEADER_LEN;
    if content_len == 0 {
        return Ok(0);
    }
    let chunks = content_len.div_ceil(CHUNK_CIPHERTEXT_LEN);
    Ok(content_len - chunks * (NONCE_LEN + TAG_LEN))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn key() -> Vec<u8> {
        (0u8..32).collect()
    }

    #[test]
    fn roundtrip_empty() {
        let ct = encrypt_file_content(&key(), b"").unwrap();
        assert_eq!(ct.len(), HEADER_LEN);
        assert_eq!(decrypt_file_content(&key(), &ct).unwrap(), b"");
        assert_eq!(plaintext_size(ct.len()).unwrap(), 0);
    }

    #[test]
    fn roundtrip_small() {
        let ct = encrypt_file_content(&key(), b"hello world").unwrap();
        assert_eq!(ct.len(), HEADER_LEN + 12 + 11 + 16);
        assert_eq!(decrypt_file_content(&key(), &ct).unwrap(), b"hello world");
        assert_eq!(plaintext_size(ct.len()).unwrap(), 11);
    }

    #[test]
    fn roundtrip_multi_chunk() {
        let plaintext: Vec<u8> = (0..100_000u32).map(|i| (i % 251) as u8).collect();
        let ct = encrypt_file_content(&key(), &plaintext).unwrap();
        assert_eq!(decrypt_file_content(&key(), &ct).unwrap(), plaintext);
        assert_eq!(plaintext_size(ct.len()).unwrap(), plaintext.len());
    }

    #[test]
    fn roundtrip_exact_chunk_boundary() {
        let plaintext = vec![7u8; CHUNK_CLEARTEXT_LEN];
        let ct = encrypt_file_content(&key(), &plaintext).unwrap();
        assert_eq!(ct.len(), HEADER_LEN + CHUNK_CIPHERTEXT_LEN);
        assert_eq!(decrypt_file_content(&key(), &ct).unwrap(), plaintext);
        assert_eq!(plaintext_size(ct.len()).unwrap(), CHUNK_CLEARTEXT_LEN);
    }

    #[test]
    fn roundtrip_chunk_boundary_plus_one() {
        let mut plaintext = vec![7u8; CHUNK_CLEARTEXT_LEN];
        plaintext.push(8);
        let ct = encrypt_file_content(&key(), &plaintext).unwrap();
        assert_eq!(decrypt_file_content(&key(), &ct).unwrap(), plaintext);
        assert_eq!(plaintext_size(ct.len()).unwrap(), plaintext.len());
    }

    #[test]
    fn wrong_key_fails() {
        let ct = encrypt_file_content(&key(), b"secret").unwrap();
        let other_key: Vec<u8> = (0u8..32).map(|i| i.wrapping_add(1)).collect();
        assert!(decrypt_file_content(&other_key, &ct).is_err());
    }

    #[test]
    fn tampered_content_fails() {
        let mut ct = encrypt_file_content(&key(), b"secret").unwrap();
        let last = ct.len() - 1;
        ct[last] ^= 0xff;
        assert!(decrypt_file_content(&key(), &ct).is_err());
    }

    #[test]
    fn too_short_fails() {
        assert!(decrypt_file_content(&key(), &[0u8; 10]).is_err());
        assert!(plaintext_size(10).is_err());
    }
}
