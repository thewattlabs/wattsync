use aes_kw::cipher::KeyInit;
use aes_kw::KwAes256;

use crate::error::CryptoError;
use crate::keys::Kek;

const IV_LEN: usize = 8;

pub fn wrap_key(kek: &Kek, plaintext_key: &[u8]) -> Result<Vec<u8>, CryptoError> {
    let kw = KwAes256::new_from_slice(&kek.0)
        .map_err(|e| CryptoError::Kdf(format!("aes-kw key: {e}")))?;
    let mut buf = vec![0u8; plaintext_key.len() + IV_LEN];
    let wrapped = kw
        .wrap_key(plaintext_key, &mut buf)
        .map_err(|e| CryptoError::Encryption(format!("{e:?}")))?;
    Ok(wrapped.to_vec())
}

pub fn unwrap_key(kek: &Kek, wrapped_key: &[u8]) -> Result<Vec<u8>, CryptoError> {
    let kw = KwAes256::new_from_slice(&kek.0)
        .map_err(|e| CryptoError::Kdf(format!("aes-kw key: {e}")))?;
    let mut buf = vec![0u8; wrapped_key.len().saturating_sub(IV_LEN)];
    let unwrapped = kw
        .unwrap_key(wrapped_key, &mut buf)
        .map_err(|e| CryptoError::Decryption(format!("{e:?}")))?;
    Ok(unwrapped.to_vec())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::keys::ContentKey;

    #[test]
    fn wrap_unwrap_roundtrip() {
        let kek = Kek([7u8; 32]);
        let content_key = ContentKey::generate();
        let wrapped = wrap_key(&kek, &content_key.0).unwrap();
        assert_ne!(wrapped, content_key.0);
        let unwrapped = unwrap_key(&kek, &wrapped).unwrap();
        assert_eq!(unwrapped, content_key.0);
    }

    #[test]
    fn wrong_kek_fails_unwrap() {
        let kek = Kek([7u8; 32]);
        let other_kek = Kek([8u8; 32]);
        let content_key = ContentKey::generate();
        let wrapped = wrap_key(&kek, &content_key.0).unwrap();
        assert!(unwrap_key(&other_kek, &wrapped).is_err());
    }

    #[test]
    fn tampered_wrapped_key_fails_unwrap() {
        let kek = Kek([7u8; 32]);
        let content_key = ContentKey::generate();
        let mut wrapped = wrap_key(&kek, &content_key.0).unwrap();
        wrapped[0] ^= 0xff;
        assert!(unwrap_key(&kek, &wrapped).is_err());
    }
}
