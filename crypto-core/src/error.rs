use std::fmt;

#[derive(Debug)]
pub enum CryptoError {
    InvalidKeyLength {
        expected: usize,
        actual: usize,
    },
    InvalidInput(String),
    Kdf(String),
    Encryption(String),
    Decryption(String),
    InvalidCiphertext(String),
    /// No key is held under this handle: it was never issued by this registry, or it was closed.
    UnknownHandle(u64),
    /// No keyring is held under this id: it was never created, or it was dropped.
    UnknownKeyring(u64),
    /// A downloaded block does not hash to the digest its revision declared.
    BlockDigestMismatch,
}

impl fmt::Display for CryptoError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            CryptoError::InvalidKeyLength { expected, actual } => {
                write!(
                    f,
                    "invalid key length: expected {expected} bytes, got {actual}"
                )
            }
            CryptoError::InvalidInput(msg) => write!(f, "invalid input: {msg}"),
            CryptoError::Kdf(msg) => write!(f, "key derivation failed: {msg}"),
            CryptoError::Encryption(msg) => write!(f, "encryption failed: {msg}"),
            CryptoError::Decryption(msg) => write!(f, "decryption failed: {msg}"),
            CryptoError::InvalidCiphertext(msg) => write!(f, "invalid ciphertext: {msg}"),
            CryptoError::UnknownHandle(handle) => {
                write!(f, "no key is held under handle {handle}")
            }
            CryptoError::UnknownKeyring(id) => {
                write!(f, "no keyring is held under id {id}")
            }
            CryptoError::BlockDigestMismatch => write!(
                f,
                "the block does not match the digest its revision declared"
            ),
        }
    }
}

impl std::error::Error for CryptoError {}
