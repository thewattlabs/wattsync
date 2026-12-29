use std::collections::HashMap;
use std::sync::{Mutex, OnceLock};

use crate::random::fill_os_random;
use aes_gcm::aead::{Aead, KeyInit, Payload};
use aes_gcm::Aes256Gcm;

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
            nonce.into(),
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
            nonce.into(),
            Payload {
                msg: ciphertext,
                aad,
            },
        )
        .map_err(|e| CryptoError::Decryption(format!("{e}")))
}

/// How the format's nonces are drawn.
///
/// Random by default. It is a parameter only so the tests can drive the streamed path and the one-shot path from the
/// same draws: with the same keys and the same nonces the two must produce identical bytes, which is what makes the
/// one-shot function an oracle for the streamer rather than a second opinion.
pub trait NonceSource {
    fn header_nonce(&mut self) -> [u8; NONCE_LEN];
    fn content_key(&mut self) -> [u8; 32];
    fn chunk_nonce(&mut self, index: u64) -> [u8; NONCE_LEN];
}

/// The operating system's randomness, which is what every caller outside the tests uses.
pub struct OsNonces;

impl NonceSource for OsNonces {
    fn header_nonce(&mut self) -> [u8; NONCE_LEN] {
        let mut nonce = [0u8; NONCE_LEN];
        fill_os_random(&mut nonce);
        nonce
    }

    fn content_key(&mut self) -> [u8; 32] {
        let mut key = [0u8; 32];
        fill_os_random(&mut key);
        key
    }

    fn chunk_nonce(&mut self, _index: u64) -> [u8; NONCE_LEN] {
        let mut nonce = [0u8; NONCE_LEN];
        fill_os_random(&mut nonce);
        nonce
    }
}

/// Writes one file's ciphertext a chunk at a time.
///
/// The format is the one-shotted functions' format, not a second reading of it: this type owns the header it emitted
/// and the chunk counter, and [`encrypt_file_content`] is the same loop over it. A streamed write emits [`header`] first
/// and then one [`encrypt_chunk`] result per [`CHUNK_CLEARTEXT_LEN`] of plaintext, which is what lets a caller that never
/// holds the file produce a file `cryptofs` reads.
///
/// [`header`]: FileEncryptor::header
/// [`encrypt_chunk`]: FileEncryptor::encrypt_chunk
pub struct FileEncryptor {
    content_key: [u8; 32],
    header_nonce: [u8; NONCE_LEN],
    next_index: u64,
    header: [u8; HEADER_LEN],
}

impl FileEncryptor {
    pub fn new(enc_key: &[u8]) -> Result<Self, CryptoError> {
        Self::with_nonces(enc_key, &mut OsNonces)
    }

    /// Builds the header from `nonces` and keeps the state the chunks need.
    pub fn with_nonces(enc_key: &[u8], nonces: &mut dyn NonceSource) -> Result<Self, CryptoError> {
        let header_nonce = nonces.header_nonce();
        let content_key = nonces.content_key();

        let mut payload = Vec::with_capacity(40);
        payload.extend_from_slice(&[0xFF; 8]);
        payload.extend_from_slice(&content_key);
        let encrypted_payload = gcm_encrypt(enc_key, &header_nonce, &payload, &[])?;

        let mut header = [0u8; HEADER_LEN];
        header[..NONCE_LEN].copy_from_slice(&header_nonce);
        header[NONCE_LEN..].copy_from_slice(&encrypted_payload);

        Ok(Self {
            content_key,
            header_nonce,
            next_index: 0,
            header,
        })
    }

    /// The 68 bytes a vault file starts with, which a streamed write emits before any chunk.
    pub fn header(&self) -> &[u8] {
        &self.header
    }

    /// One chunk of at most [`CHUNK_CLEARTEXT_LEN`] bytes, as `nonce || ciphertext || tag`.
    ///
    /// The chunk's index is inside its associated data, so the file's chunk order is part of what each chunk
    /// authenticates: a streamed reader that has the chunks in the wrong order fails rather than silently reassembling
    /// the file.
    pub fn encrypt_chunk(&mut self, plaintext: &[u8]) -> Result<Vec<u8>, CryptoError> {
        self.encrypt_chunk_with(plaintext, &mut OsNonces)
    }

    pub fn encrypt_chunk_with(
        &mut self,
        plaintext: &[u8],
        nonces: &mut dyn NonceSource,
    ) -> Result<Vec<u8>, CryptoError> {
        if plaintext.len() > CHUNK_CLEARTEXT_LEN {
            return Err(CryptoError::Encryption(format!(
                "chunk of {} bytes is larger than {CHUNK_CLEARTEXT_LEN}",
                plaintext.len()
            )));
        }
        let index = self.next_index;
        let nonce = nonces.chunk_nonce(index);
        let mut aad = Vec::with_capacity(20);
        aad.extend_from_slice(&index.to_be_bytes());
        aad.extend_from_slice(&self.header_nonce);
        let encrypted = gcm_encrypt(&self.content_key, &nonce, plaintext, &aad)?;
        self.next_index += 1;
        let mut out = Vec::with_capacity(NONCE_LEN + encrypted.len());
        out.extend_from_slice(&nonce);
        out.extend_from_slice(&encrypted);
        Ok(out)
    }

    /// How many chunks have been written, which is the index the next one carries.
    pub fn chunks_written(&self) -> u64 {
        self.next_index
    }
}

/// Reads one file's ciphertext a chunk at a time.
pub struct FileDecryptor {
    content_key: [u8; 32],
    header_nonce: [u8; NONCE_LEN],
    next_index: u64,
}

impl FileDecryptor {
    /// Parses the 68-byte header and unwraps the file's content key.
    pub fn new(enc_key: &[u8], header: &[u8]) -> Result<Self, CryptoError> {
        if header.len() < HEADER_LEN {
            return Err(CryptoError::InvalidCiphertext(format!(
                "file shorter than header: {}",
                header.len()
            )));
        }
        let header_nonce: &[u8; NONCE_LEN] = header[0..NONCE_LEN].try_into().unwrap();
        let payload = gcm_decrypt(enc_key, header_nonce, &header[NONCE_LEN..HEADER_LEN], &[])?;
        if payload.len() != 40 || payload[0..8] != [0xFF; 8] {
            return Err(CryptoError::InvalidCiphertext(
                "invalid header payload".into(),
            ));
        }
        let mut content_key = [0u8; 32];
        content_key.copy_from_slice(&payload[8..40]);
        Ok(Self {
            content_key,
            header_nonce: *header_nonce,
            next_index: 0,
        })
    }

    /// One chunk, `nonce || ciphertext || tag`, at the index the reader has reached.
    pub fn decrypt_chunk(&mut self, chunk: &[u8]) -> Result<Vec<u8>, CryptoError> {
        if chunk.len() < NONCE_LEN + TAG_LEN + 1 {
            return Err(CryptoError::InvalidCiphertext("chunk too short".into()));
        }
        if chunk.len() > CHUNK_CIPHERTEXT_LEN {
            return Err(CryptoError::InvalidCiphertext(format!(
                "chunk of {} bytes is larger than {CHUNK_CIPHERTEXT_LEN}",
                chunk.len()
            )));
        }
        let nonce: &[u8; NONCE_LEN] = chunk[0..NONCE_LEN].try_into().unwrap();
        let mut aad = Vec::with_capacity(20);
        aad.extend_from_slice(&self.next_index.to_be_bytes());
        aad.extend_from_slice(&self.header_nonce);
        let plaintext = gcm_decrypt(&self.content_key, nonce, &chunk[NONCE_LEN..], &aad)?;
        self.next_index += 1;
        Ok(plaintext)
    }

    /// How many chunks have been read, which is the index the next one must carry.
    pub fn chunks_read(&self) -> u64 {
        self.next_index
    }
}

pub fn encrypt_file_content(enc_key: &[u8], plaintext: &[u8]) -> Result<Vec<u8>, CryptoError> {
    encrypt_file_content_with(enc_key, plaintext, &mut OsNonces)
}

/// The whole file in one call, over the same state machine a streamed write uses.
///
/// The nonces are a parameter so a test can hand both paths the same draws; every other caller passes [`OsNonces`].
pub fn encrypt_file_content_with(
    enc_key: &[u8],
    plaintext: &[u8],
    nonces: &mut dyn NonceSource,
) -> Result<Vec<u8>, CryptoError> {
    let mut encryptor = FileEncryptor::with_nonces(enc_key, nonces)?;
    let mut out = Vec::with_capacity(HEADER_LEN + plaintext.len() + 28);
    out.extend_from_slice(encryptor.header());
    for chunk in plaintext.chunks(CHUNK_CLEARTEXT_LEN) {
        out.extend_from_slice(&encryptor.encrypt_chunk_with(chunk, nonces)?);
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
    let mut decryptor = FileDecryptor::new(enc_key, &ciphertext[..HEADER_LEN])?;
    let mut out = Vec::new();
    let mut rest = &ciphertext[HEADER_LEN..];
    while !rest.is_empty() {
        let chunk_len = if rest.len() > CHUNK_CIPHERTEXT_LEN {
            CHUNK_CIPHERTEXT_LEN
        } else {
            rest.len()
        };
        out.extend_from_slice(&decryptor.decrypt_chunk(&rest[..chunk_len])?);
        rest = &rest[chunk_len..];
    }
    Ok(out)
}

/// The handles a streamed read or write is addressed by, the way `sha1_stream` addresses its hashers.
///
/// The format's state stays in Rust: Kotlin never sees a content key or a chunk counter, only a number it must hand back
/// and eventually close. A handle that was closed is refused rather than quietly starting a new file.
static ENCRYPTORS: OnceLock<Mutex<HashMap<u64, FileEncryptor>>> = OnceLock::new();
static DECRYPTORS: OnceLock<Mutex<HashMap<u64, FileDecryptor>>> = OnceLock::new();
static NEXT_HANDLE: OnceLock<Mutex<u64>> = OnceLock::new();

fn encryptors() -> &'static Mutex<HashMap<u64, FileEncryptor>> {
    ENCRYPTORS.get_or_init(|| Mutex::new(HashMap::new()))
}

fn decryptors() -> &'static Mutex<HashMap<u64, FileDecryptor>> {
    DECRYPTORS.get_or_init(|| Mutex::new(HashMap::new()))
}

fn next_handle() -> u64 {
    let counter = NEXT_HANDLE.get_or_init(|| Mutex::new(1));
    let mut guard = match counter.lock() {
        Ok(guard) => guard,
        Err(poisoned) => poisoned.into_inner(),
    };
    let handle = *guard;
    *guard = guard.saturating_add(1);
    handle
}

/// Starts a streamed write and answers its handle. `0` is never a handle.
pub fn create_encryptor(enc_key: &[u8]) -> Result<u64, CryptoError> {
    let encryptor = FileEncryptor::new(enc_key)?;
    let handle = next_handle();
    let mut guard = match encryptors().lock() {
        Ok(guard) => guard,
        Err(poisoned) => poisoned.into_inner(),
    };
    guard.insert(handle, encryptor);
    Ok(handle)
}

pub fn encryptor_header(handle: u64) -> Option<Vec<u8>> {
    let guard = match encryptors().lock() {
        Ok(guard) => guard,
        Err(poisoned) => poisoned.into_inner(),
    };
    guard.get(&handle).map(|e| e.header().to_vec())
}

pub fn encryptor_chunk(handle: u64, plaintext: &[u8]) -> Result<Vec<u8>, CryptoError> {
    let mut guard = match encryptors().lock() {
        Ok(guard) => guard,
        Err(poisoned) => poisoned.into_inner(),
    };
    match guard.get_mut(&handle) {
        Some(encryptor) => encryptor.encrypt_chunk(plaintext),
        None => Err(CryptoError::UnknownHandle(handle)),
    }
}

pub fn encryptor_close(handle: u64) -> bool {
    let mut guard = match encryptors().lock() {
        Ok(guard) => guard,
        Err(poisoned) => poisoned.into_inner(),
    };
    guard.remove(&handle).is_some()
}

/// Starts a streamed read from a file's 68-byte header and answers its handle.
pub fn create_decryptor(enc_key: &[u8], header: &[u8]) -> Result<u64, CryptoError> {
    let decryptor = FileDecryptor::new(enc_key, header)?;
    let handle = next_handle();
    let mut guard = match decryptors().lock() {
        Ok(guard) => guard,
        Err(poisoned) => poisoned.into_inner(),
    };
    guard.insert(handle, decryptor);
    Ok(handle)
}

pub fn decryptor_chunk(handle: u64, chunk: &[u8]) -> Result<Vec<u8>, CryptoError> {
    let mut guard = match decryptors().lock() {
        Ok(guard) => guard,
        Err(poisoned) => poisoned.into_inner(),
    };
    match guard.get_mut(&handle) {
        Some(decryptor) => decryptor.decrypt_chunk(chunk),
        None => Err(CryptoError::UnknownHandle(handle)),
    }
}

pub fn decryptor_close(handle: u64) -> bool {
    let mut guard = match decryptors().lock() {
        Ok(guard) => guard,
        Err(poisoned) => poisoned.into_inner(),
    };
    guard.remove(&handle).is_some()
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

    /// Fixed draws, so the one-shot path and the streamed path can be compared byte for byte.
    #[derive(Default)]
    struct FixedNonces;

    impl NonceSource for FixedNonces {
        fn header_nonce(&mut self) -> [u8; NONCE_LEN] {
            [9u8; NONCE_LEN]
        }

        fn content_key(&mut self) -> [u8; 32] {
            [3u8; 32]
        }

        fn chunk_nonce(&mut self, index: u64) -> [u8; NONCE_LEN] {
            let mut nonce = [0u8; NONCE_LEN];
            nonce[..8].copy_from_slice(&index.to_be_bytes());
            nonce[8..].copy_from_slice(&[7, 11, 13, 17]);
            nonce
        }
    }

    #[test]
    fn streamed_encryption_equals_one_shot_for_the_same_nonces() {
        let sizes = [
            0usize,
            1,
            CHUNK_CLEARTEXT_LEN,
            CHUNK_CLEARTEXT_LEN + 1,
            3 * CHUNK_CLEARTEXT_LEN + 17,
        ];
        for size in sizes {
            let plaintext: Vec<u8> = (0..size).map(|i| (i % 251) as u8).collect();

            let one_shot = encrypt_file_content_with(&key(), &plaintext, &mut FixedNonces).unwrap();

            let mut encryptor = FileEncryptor::with_nonces(&key(), &mut FixedNonces).unwrap();
            let mut streamed = encryptor.header().to_vec();
            for chunk in plaintext.chunks(CHUNK_CLEARTEXT_LEN) {
                let encrypted = encryptor
                    .encrypt_chunk_with(chunk, &mut FixedNonces)
                    .unwrap();
                streamed.extend_from_slice(&encrypted);
            }

            assert_eq!(
                one_shot, streamed,
                "a streamed write of {size} bytes is the same file"
            );
            assert_eq!(decrypt_file_content(&key(), &streamed).unwrap(), plaintext);
        }
    }

    #[test]
    fn a_streamed_reader_reassembles_what_a_streamed_writer_wrote() {
        let plaintext: Vec<u8> = (0..(2 * CHUNK_CLEARTEXT_LEN + 5) as u32)
            .map(|i| (i % 251) as u8)
            .collect();
        let ciphertext = encrypt_file_content(&key(), &plaintext).unwrap();

        let mut decryptor = FileDecryptor::new(&key(), &ciphertext[..HEADER_LEN]).unwrap();
        let mut out = Vec::new();
        let mut rest = &ciphertext[HEADER_LEN..];
        while !rest.is_empty() {
            let chunk_len = if rest.len() > CHUNK_CIPHERTEXT_LEN {
                CHUNK_CIPHERTEXT_LEN
            } else {
                rest.len()
            };
            out.extend_from_slice(&decryptor.decrypt_chunk(&rest[..chunk_len]).unwrap());
            rest = &rest[chunk_len..];
        }

        assert_eq!(out, plaintext);
        assert_eq!(decryptor.chunks_read(), 3);
    }

    #[test]
    fn chunks_out_of_order_are_refused() {
        let plaintext = vec![4u8; 2 * CHUNK_CLEARTEXT_LEN];
        let ciphertext = encrypt_file_content(&key(), &plaintext).unwrap();
        let first = &ciphertext[HEADER_LEN..HEADER_LEN + CHUNK_CIPHERTEXT_LEN];
        let second = &ciphertext[HEADER_LEN + CHUNK_CIPHERTEXT_LEN..];

        let mut decryptor = FileDecryptor::new(&key(), &ciphertext[..HEADER_LEN]).unwrap();

        assert!(
            decryptor.decrypt_chunk(second).is_err(),
            "the chunk index is authenticated, so the second chunk cannot pass as the first"
        );
        assert!(decryptor.decrypt_chunk(first).is_ok());
    }

    #[test]
    fn a_truncated_final_chunk_is_refused() {
        let plaintext = vec![5u8; CHUNK_CLEARTEXT_LEN + 10];
        let ciphertext = encrypt_file_content(&key(), &plaintext).unwrap();
        let last = &ciphertext[HEADER_LEN + CHUNK_CIPHERTEXT_LEN..];
        let cut = &last[..last.len() - 20];

        let mut decryptor = FileDecryptor::new(&key(), &ciphertext[..HEADER_LEN]).unwrap();
        assert!(decryptor
            .decrypt_chunk(&ciphertext[HEADER_LEN..HEADER_LEN + CHUNK_CIPHERTEXT_LEN])
            .is_ok());

        let mut short = FileDecryptor::new(&key(), &ciphertext[..HEADER_LEN]).unwrap();
        assert!(
            short.decrypt_chunk(cut).is_err(),
            "a chunk that lost bytes fails its tag rather than returning a shorter file"
        );
    }

    #[test]
    fn a_closed_handle_is_refused() {
        let handle = create_encryptor(&key()).unwrap();
        assert!(encryptor_header(handle).is_some());
        assert!(encryptor_chunk(handle, b"hello").is_ok());
        assert!(encryptor_close(handle));
        assert_eq!(encryptor_header(handle), None);
        assert!(encryptor_chunk(handle, b"hello").is_err());
        assert!(!encryptor_close(handle));

        let ciphertext = encrypt_file_content(&key(), b"hello").unwrap();
        let read = create_decryptor(&key(), &ciphertext[..HEADER_LEN]).unwrap();
        let chunk = &ciphertext[HEADER_LEN..];
        assert!(decryptor_chunk(read, chunk).is_ok());
        assert!(decryptor_close(read));
        assert!(decryptor_chunk(read, chunk).is_err());
    }

    #[test]
    fn a_header_shorter_than_the_format_is_refused() {
        assert!(FileDecryptor::new(&key(), &[0u8; HEADER_LEN - 1]).is_err());
        assert!(FileDecryptor::new(&key(), &[]).is_err());
    }

    #[test]
    fn too_short_fails() {
        assert!(decrypt_file_content(&key(), &[0u8; 10]).is_err());
        assert!(plaintext_size(10).is_err());
    }
}
