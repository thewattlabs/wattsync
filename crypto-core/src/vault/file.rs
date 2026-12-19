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

/// Creates the 68-byte header of a new file: the file nonce followed by the encrypted
/// payload that carries the per-file content key.
pub fn new_content_header(enc_key: &[u8]) -> Result<Vec<u8>, CryptoError> {
    let mut header_nonce = [0u8; NONCE_LEN];
    rand::rngs::OsRng.fill_bytes(&mut header_nonce);
    let mut content_key = [0u8; 32];
    rand::rngs::OsRng.fill_bytes(&mut content_key);

    let mut payload = Vec::with_capacity(40);
    payload.extend_from_slice(&[0xFF; 8]);
    payload.extend_from_slice(&content_key);
    let encrypted_payload = gcm_encrypt(enc_key, &header_nonce, &payload, &[])?;

    let mut header = Vec::with_capacity(HEADER_LEN);
    header.extend_from_slice(&header_nonce);
    header.extend_from_slice(&encrypted_payload);
    Ok(header)
}

fn open_header(enc_key: &[u8], header: &[u8]) -> Result<([u8; 32], [u8; NONCE_LEN]), CryptoError> {
    if header.len() != HEADER_LEN {
        return Err(CryptoError::InvalidCiphertext(format!(
            "header must be {} bytes, got {}",
            HEADER_LEN,
            header.len()
        )));
    }
    let header_nonce: [u8; NONCE_LEN] = header[0..NONCE_LEN].try_into().unwrap();
    let payload = gcm_decrypt(enc_key, &header_nonce, &header[NONCE_LEN..HEADER_LEN], &[])?;
    if payload.len() != 40 || payload[0..8] != [0xFF; 8] {
        return Err(CryptoError::InvalidCiphertext(
            "invalid header payload".into(),
        ));
    }
    let mut content_key = [0u8; 32];
    content_key.copy_from_slice(&payload[8..40]);
    Ok((content_key, header_nonce))
}

fn chunk_aad(index: u64, header_nonce: &[u8; NONCE_LEN]) -> Vec<u8> {
    let mut aad = Vec::with_capacity(20);
    aad.extend_from_slice(&index.to_be_bytes());
    aad.extend_from_slice(header_nonce);
    aad
}

/// Encrypts one chunk of cleartext against an existing header.
///
/// A chunk is at most [`CHUNK_CLEARTEXT_LEN`] bytes and is never empty, so a reader can tell the
/// final chunk from the ones before it by its length.
pub fn encrypt_content_chunk(
    enc_key: &[u8],
    header: &[u8],
    index: u64,
    plaintext: &[u8],
) -> Result<Vec<u8>, CryptoError> {
    if plaintext.is_empty() {
        return Err(CryptoError::InvalidInput(
            "content chunks must not be empty".into(),
        ));
    }
    if plaintext.len() > CHUNK_CLEARTEXT_LEN {
        return Err(CryptoError::InvalidInput(format!(
            "content chunk is {} bytes, at most {} are allowed",
            plaintext.len(),
            CHUNK_CLEARTEXT_LEN
        )));
    }
    let (content_key, header_nonce) = open_header(enc_key, header)?;
    let mut nonce = [0u8; NONCE_LEN];
    rand::rngs::OsRng.fill_bytes(&mut nonce);
    let aad = chunk_aad(index, &header_nonce);
    let encrypted = gcm_encrypt(&content_key, &nonce, plaintext, &aad)?;

    let mut out = Vec::with_capacity(NONCE_LEN + encrypted.len());
    out.extend_from_slice(&nonce);
    out.extend_from_slice(&encrypted);
    Ok(out)
}

/// Decrypts one chunk of a file encrypted under [header], at [index] in the file.
pub fn decrypt_content_chunk(
    enc_key: &[u8],
    header: &[u8],
    index: u64,
    chunk: &[u8],
) -> Result<Vec<u8>, CryptoError> {
    if chunk.len() < NONCE_LEN + TAG_LEN + 1 {
        return Err(CryptoError::InvalidCiphertext("chunk too short".into()));
    }
    if chunk.len() > CHUNK_CIPHERTEXT_LEN {
        return Err(CryptoError::InvalidCiphertext(format!(
            "chunk is {} bytes, at most {} are allowed",
            chunk.len(),
            CHUNK_CIPHERTEXT_LEN
        )));
    }
    let (content_key, header_nonce) = open_header(enc_key, header)?;
    let nonce: &[u8; NONCE_LEN] = chunk[0..NONCE_LEN].try_into().unwrap();
    let aad = chunk_aad(index, &header_nonce);
    gcm_decrypt(&content_key, nonce, &chunk[NONCE_LEN..], &aad)
}

pub fn encrypt_file_content(enc_key: &[u8], plaintext: &[u8]) -> Result<Vec<u8>, CryptoError> {
    let header = new_content_header(enc_key)?;
    let mut out = Vec::with_capacity(HEADER_LEN + plaintext.len() + 28);
    out.extend_from_slice(&header);
    for (index, chunk) in plaintext.chunks(CHUNK_CLEARTEXT_LEN).enumerate() {
        out.extend_from_slice(&encrypt_content_chunk(
            enc_key,
            &header,
            index as u64,
            chunk,
        )?);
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
    let header = &ciphertext[..HEADER_LEN];
    let mut out = Vec::new();
    let mut rest = &ciphertext[HEADER_LEN..];
    let mut index: u64 = 0;
    while !rest.is_empty() {
        let chunk_len = rest.len().min(CHUNK_CIPHERTEXT_LEN);
        out.extend_from_slice(&decrypt_content_chunk(
            enc_key,
            header,
            index,
            &rest[..chunk_len],
        )?);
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
    fn chunked_writer_matches_the_whole_file_writer() {
        let plaintext: Vec<u8> = (0..100_000u32).map(|i| (i % 251) as u8).collect();
        let header = new_content_header(&key()).unwrap();
        assert_eq!(header.len(), HEADER_LEN);

        let mut streamed = header.clone();
        for (index, chunk) in plaintext.chunks(CHUNK_CLEARTEXT_LEN).enumerate() {
            streamed.extend_from_slice(
                &encrypt_content_chunk(&key(), &header, index as u64, chunk).unwrap(),
            );
        }

        assert_eq!(decrypt_file_content(&key(), &streamed).unwrap(), plaintext);
        assert_eq!(plaintext_size(streamed.len()).unwrap(), plaintext.len());
    }

    #[test]
    fn chunked_reader_matches_the_whole_file_reader() {
        let plaintext: Vec<u8> = (0..100_000u32).map(|i| (i % 251) as u8).collect();
        let ct = encrypt_file_content(&key(), &plaintext).unwrap();
        let header = &ct[..HEADER_LEN];

        let mut out = Vec::new();
        let mut rest = &ct[HEADER_LEN..];
        let mut index = 0u64;
        while !rest.is_empty() {
            let chunk_len = rest.len().min(CHUNK_CIPHERTEXT_LEN);
            out.extend_from_slice(
                &decrypt_content_chunk(&key(), header, index, &rest[..chunk_len]).unwrap(),
            );
            rest = &rest[chunk_len..];
            index += 1;
        }
        assert_eq!(out, plaintext);
    }

    #[test]
    fn a_chunk_moved_to_another_position_fails() {
        let plaintext: Vec<u8> = (0..100_000u32).map(|i| (i % 251) as u8).collect();
        let ct = encrypt_file_content(&key(), &plaintext).unwrap();
        let header = &ct[..HEADER_LEN];
        let first = &ct[HEADER_LEN..HEADER_LEN + CHUNK_CIPHERTEXT_LEN];

        assert!(decrypt_content_chunk(&key(), header, 0, first).is_ok());
        assert!(decrypt_content_chunk(&key(), header, 1, first).is_err());
    }

    #[test]
    fn chunk_limits_are_enforced() {
        let header = new_content_header(&key()).unwrap();
        assert!(encrypt_content_chunk(&key(), &header, 0, b"").is_err());
        let oversized = vec![1u8; CHUNK_CLEARTEXT_LEN + 1];
        assert!(encrypt_content_chunk(&key(), &header, 0, &oversized).is_err());
        assert!(decrypt_content_chunk(&key(), &header, 0, &[0u8; 10]).is_err());
        let too_big = vec![0u8; CHUNK_CIPHERTEXT_LEN + 1];
        assert!(decrypt_content_chunk(&key(), &header, 0, &too_big).is_err());
    }

    #[test]
    fn a_header_from_another_key_is_refused() {
        let header = new_content_header(&key()).unwrap();
        let other_key: Vec<u8> = (0u8..32).map(|i| i.wrapping_add(1)).collect();
        assert!(encrypt_content_chunk(&other_key, &header, 0, b"x").is_err());
    }

    #[test]
    fn too_short_fails() {
        assert!(decrypt_file_content(&key(), &[0u8; 10]).is_err());
        assert!(plaintext_size(10).is_err());
    }
}
