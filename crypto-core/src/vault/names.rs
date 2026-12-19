use data_encoding::{BASE32, BASE64URL, BASE64URL_NOPAD};
use sha1::{Digest, Sha1};

use crate::error::CryptoError;
use crate::siv::{siv_decrypt, siv_encrypt};
use crate::vault::{split_raw_key, RAW_KEY_LEN};

pub const FILE_SUFFIX: &str = ".c9r";
pub const DEFLATED_SUFFIX: &str = ".c9s";

fn decode_base64url(value: &str) -> Result<Vec<u8>, CryptoError> {
    BASE64URL
        .decode(value.as_bytes())
        .or_else(|_| BASE64URL_NOPAD.decode(value.as_bytes()))
        .map_err(|e| CryptoError::InvalidInput(format!("base64url: {e}")))
}

pub fn encrypt_name(
    raw_key: &[u8; RAW_KEY_LEN],
    dir_id: &str,
    cleartext_name: &str,
) -> Result<String, CryptoError> {
    let (enc_key, mac_key) = split_raw_key(raw_key);
    let encrypted = siv_encrypt(
        mac_key,
        enc_key,
        cleartext_name.as_bytes(),
        &[dir_id.as_bytes()],
    )?;
    Ok(BASE64URL.encode(&encrypted))
}

pub fn decrypt_name(
    raw_key: &[u8; RAW_KEY_LEN],
    dir_id: &str,
    ciphertext_name: &str,
) -> Result<String, CryptoError> {
    let (enc_key, mac_key) = split_raw_key(raw_key);
    let encrypted = decode_base64url(ciphertext_name)?;
    let plaintext = siv_decrypt(mac_key, enc_key, &encrypted, &[dir_id.as_bytes()])?;
    String::from_utf8(plaintext).map_err(|e| CryptoError::Decryption(format!("name utf8: {e}")))
}

pub fn hash_directory_id(raw_key: &[u8; RAW_KEY_LEN], dir_id: &str) -> Result<String, CryptoError> {
    let (enc_key, mac_key) = split_raw_key(raw_key);
    let encrypted = siv_encrypt(mac_key, enc_key, dir_id.as_bytes(), &[])?;
    let hash = Sha1::digest(&encrypted);
    Ok(BASE32.encode(&hash))
}

pub fn shorten_name(ciphertext_name: &str) -> String {
    let hash = Sha1::digest(ciphertext_name.as_bytes());
    format!("{}{}", BASE64URL.encode(&hash), DEFLATED_SUFFIX)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::vault::random_raw_key;

    #[test]
    fn name_roundtrip() {
        let raw_key = random_raw_key();
        let encrypted = encrypt_name(&raw_key, "dir-id-1", "secret document.pdf").unwrap();
        let decrypted = decrypt_name(&raw_key, "dir-id-1", &encrypted).unwrap();
        assert_eq!(decrypted, "secret document.pdf");
    }

    #[test]
    fn name_encryption_is_deterministic() {
        let raw_key = random_raw_key();
        let a = encrypt_name(&raw_key, "dir", "name").unwrap();
        let b = encrypt_name(&raw_key, "dir", "name").unwrap();
        assert_eq!(a, b);
    }

    #[test]
    fn different_dir_id_produces_different_ciphertext() {
        let raw_key = random_raw_key();
        let a = encrypt_name(&raw_key, "dir-a", "name").unwrap();
        let b = encrypt_name(&raw_key, "dir-b", "name").unwrap();
        assert_ne!(a, b);
        assert!(decrypt_name(&raw_key, "dir-b", &a).is_err());
    }

    #[test]
    fn wrong_key_fails() {
        let raw_key = random_raw_key();
        let other_key = random_raw_key();
        let encrypted = encrypt_name(&raw_key, "dir", "name").unwrap();
        assert!(decrypt_name(&other_key, "dir", &encrypted).is_err());
    }

    #[test]
    fn dir_hash_is_32_base32_chars() {
        let raw_key = random_raw_key();
        let hash = hash_directory_id(&raw_key, "").unwrap();
        assert_eq!(hash.len(), 32);
        assert!(hash
            .chars()
            .all(|c| c.is_ascii_uppercase() || ('2'..='7').contains(&c)));
        let hash2 = hash_directory_id(&raw_key, "").unwrap();
        assert_eq!(hash, hash2);
    }

    #[test]
    fn shorten_name_produces_c9s_suffix() {
        let short =
            shorten_name("averylongciphertextnamethatwouldotherwisesurpassthethreshold.c9r");
        assert!(short.ends_with(DEFLATED_SUFFIX));
        assert_eq!(short.len(), 28 + DEFLATED_SUFFIX.len());
    }
}
