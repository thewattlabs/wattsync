//! BitLocker primitives that are defined by published documentation.
//!
//! Only two things live here: the 48-digit recovery password, and the AES-CBC sector transform
//! whose IV is the sector number. Both are specified by Microsoft (MS-FVE) and can be pinned by
//! tests that do not depend on this crate's own choices.
//!
//! The volume decryption chain (boot sector metadata pointer, FVE metadata blocks, VMK, FVEK,
//! Elephant diffuser) is deliberately absent. Approximating it produces a key that decrypts
//! nothing, and a backend built on such a key silently rewrites user data with garbage, so it
//! lands only together with a real encrypted volume image as the reference.

use aes::cipher::{BlockCipherDecrypt, BlockCipherEncrypt, KeyInit};
use aes::{Aes128, Aes256};

use crate::error::CryptoError;

/// Parse a BitLocker recovery password into its 128 bits of key material.
///
/// The format is eight groups of six digits. The first five digits of a group carry its 16 bits in
/// decimal, the sixth is a checksum chosen so that the whole six-digit group is a multiple of 11.
/// Rejecting a bad checksum here tells the user their key is mistyped instead of letting a wrong
/// key fail later inside a sector decryption.
pub fn parse_recovery_key(recovery_key: &str) -> Result<Vec<u8>, CryptoError> {
    let digits: Vec<u8> = recovery_key
        .bytes()
        .filter(|byte| byte.is_ascii_digit())
        .collect();
    if digits.len() != 48 {
        return Err(CryptoError::InvalidInput(format!(
            "a BitLocker recovery key holds 48 digits, found {}",
            digits.len()
        )));
    }

    let mut key = Vec::with_capacity(16);
    for group in digits.chunks(6) {
        let mut value: u32 = 0;
        let mut group_value: u32 = 0;
        for (index, digit) in group.iter().enumerate() {
            let digit = u32::from(digit - b'0');
            group_value = group_value * 10 + digit;
            if index < 5 {
                value = value * 10 + digit;
            }
        }
        if !group_value.is_multiple_of(11) {
            return Err(CryptoError::InvalidInput(
                "BitLocker recovery key group checksum does not match".into(),
            ));
        }
        if value > u32::from(u16::MAX) {
            return Err(CryptoError::InvalidInput(
                "BitLocker recovery key group is out of range".into(),
            ));
        }
        key.extend_from_slice(&(value as u16).to_be_bytes());
    }
    Ok(key)
}

/// Decrypt one sector with the volume's FVEK.
///
/// `sector_number` is the sector's own number in the volume, not an offset within the buffer:
/// reusing one number for every sector of a file produces plausible-looking output that no
/// BitLocker volume agrees with.
pub fn aes_cbc_decrypt_sector(
    fvek: &[u8],
    sector_data: &[u8],
    sector_number: u64,
) -> Result<Vec<u8>, CryptoError> {
    validate_sector(fvek, sector_data)?;
    decrypt_cbc(fvek, &sector_iv(sector_number), sector_data)
}

/// Encrypt one sector with the volume's FVEK (inverse of [`aes_cbc_decrypt_sector`]).
pub fn aes_cbc_encrypt_sector(
    fvek: &[u8],
    sector_data: &[u8],
    sector_number: u64,
) -> Result<Vec<u8>, CryptoError> {
    validate_sector(fvek, sector_data)?;
    encrypt_cbc(fvek, &sector_iv(sector_number), sector_data)
}

/// The sector number as a little-endian 64-bit value in the first half of the IV block.
pub fn sector_iv(sector_number: u64) -> [u8; 16] {
    let mut iv = [0u8; 16];
    iv[..8].copy_from_slice(&sector_number.to_le_bytes());
    iv
}

fn validate_sector(fvek: &[u8], sector_data: &[u8]) -> Result<(), CryptoError> {
    if fvek.len() != 16 && fvek.len() != 32 {
        return Err(CryptoError::InvalidInput(
            "FVEK must be 16 or 32 bytes".into(),
        ));
    }
    if sector_data.is_empty() || !sector_data.len().is_multiple_of(16) {
        return Err(CryptoError::InvalidInput(
            "sector data must be a non-empty multiple of 16 bytes".into(),
        ));
    }
    Ok(())
}

fn encrypt_cbc(key: &[u8], iv: &[u8; 16], data: &[u8]) -> Result<Vec<u8>, CryptoError> {
    if !data.len().is_multiple_of(16) {
        return Err(CryptoError::InvalidInput(
            "CBC data must be a multiple of 16 bytes".into(),
        ));
    }
    match key.len() {
        16 => cbc128_encrypt(key, iv, data),
        32 => cbc256_encrypt(key, iv, data),
        _ => Err(CryptoError::InvalidInput(
            "FVEK must be 16 or 32 bytes".into(),
        )),
    }
}

fn decrypt_cbc(key: &[u8], iv: &[u8; 16], data: &[u8]) -> Result<Vec<u8>, CryptoError> {
    if !data.len().is_multiple_of(16) {
        return Err(CryptoError::InvalidInput(
            "CBC data must be a multiple of 16 bytes".into(),
        ));
    }
    match key.len() {
        16 => cbc128_decrypt(key, iv, data),
        32 => cbc256_decrypt(key, iv, data),
        _ => Err(CryptoError::InvalidInput(
            "FVEK must be 16 or 32 bytes".into(),
        )),
    }
}

/// CBC over whole 16-byte blocks. The sector transform only ever sees complete sectors, so no
/// padding scheme is involved and the block count is exact.
macro_rules! cbc_impl {
    ($encrypt:ident, $decrypt:ident, $cipher:ty) => {
        fn $encrypt(key: &[u8], iv: &[u8; 16], data: &[u8]) -> Result<Vec<u8>, CryptoError> {
            let cipher = <$cipher>::new_from_slice(key)
                .map_err(|_| CryptoError::InvalidInput("invalid FVEK".into()))?;
            let mut result = Vec::with_capacity(data.len());
            let mut previous = *iv;
            for block in data.as_chunks::<16>().0 {
                let mut chained = *block;
                for (byte, feedback) in chained.iter_mut().zip(previous.iter()) {
                    *byte ^= feedback;
                }
                let mut encrypted = aes::Block::from(chained);
                cipher.encrypt_block(&mut encrypted);
                previous = encrypted.into();
                result.extend_from_slice(&previous);
            }
            Ok(result)
        }

        fn $decrypt(key: &[u8], iv: &[u8; 16], data: &[u8]) -> Result<Vec<u8>, CryptoError> {
            let cipher = <$cipher>::new_from_slice(key)
                .map_err(|_| CryptoError::InvalidInput("invalid FVEK".into()))?;
            let mut result = Vec::with_capacity(data.len());
            let mut previous = *iv;
            for block in data.as_chunks::<16>().0 {
                let ciphertext = *block;
                let mut decrypted = aes::Block::from(ciphertext);
                cipher.decrypt_block(&mut decrypted);
                let plaintext: [u8; 16] = decrypted.into();
                for (byte, feedback) in plaintext.iter().zip(previous.iter()) {
                    result.push(byte ^ feedback);
                }
                previous = ciphertext;
            }
            Ok(result)
        }
    };
}

cbc_impl!(cbc128_encrypt, cbc128_decrypt, Aes128);
cbc_impl!(cbc256_encrypt, cbc256_decrypt, Aes256);

#[cfg(test)]
mod tests {
    use super::*;

    /// A group whose sixth digit is its own checksum, so the six-digit number divides by 11.
    fn group(value: u16) -> String {
        let value = u32::from(value);
        format!("{:05}{}", value, value % 11)
    }

    fn recovery_key(values: [u16; 8]) -> String {
        values
            .iter()
            .map(|value| group(*value))
            .collect::<Vec<_>>()
            .join("-")
    }

    #[test]
    fn parses_a_recovery_key_into_sixteen_bytes() {
        let values = [0u16, 1, 1234, 40000, 65535, 7, 8, 9];
        let key = parse_recovery_key(&recovery_key(values)).unwrap();

        assert_eq!(key.len(), 16);
        let parsed: Vec<u16> = key
            .chunks(2)
            .map(|pair| u16::from_be_bytes([pair[0], pair[1]]))
            .collect();
        assert_eq!(parsed, values.to_vec());
    }

    #[test]
    fn accepts_a_recovery_key_without_separators() {
        let values = [1u16, 2, 3, 4, 5, 6, 7, 8];
        let plain = recovery_key(values).replace('-', "");

        assert_eq!(
            parse_recovery_key(&plain).unwrap(),
            parse_recovery_key(&recovery_key(values)).unwrap()
        );
    }

    #[test]
    fn rejects_a_wrong_check_digit() {
        let values = [1u16, 2, 3, 4, 5, 6, 7, 8];
        let mut typo = recovery_key(values).into_bytes();
        let last_digit = typo.len() - 1;
        typo[last_digit] = b'0';

        assert!(
            parse_recovery_key(&String::from_utf8(typo).unwrap()).is_err(),
            "a mistyped check digit must be rejected before it reaches a sector decryption"
        );
    }

    #[test]
    fn rejects_wrong_lengths() {
        assert!(parse_recovery_key("").is_err());
        assert!(parse_recovery_key("12345").is_err());
        assert!(parse_recovery_key(&"1".repeat(47)).is_err());
        assert!(parse_recovery_key(&"1".repeat(49)).is_err());
    }

    #[test]
    fn sector_roundtrips_with_either_fvek_size() {
        fn roundtrip(fvek: &[u8]) {
            let sector = [0xAAu8; 512];
            let encrypted = aes_cbc_encrypt_sector(fvek, &sector, 7).unwrap();
            assert_eq!(encrypted.len(), 512);
            assert_ne!(encrypted, sector);
            assert_eq!(aes_cbc_decrypt_sector(fvek, &encrypted, 7).unwrap(), sector);
        }

        roundtrip(&[0x42u8; 16]);
        roundtrip(&[0x42u8; 32]);
    }

    #[test]
    fn each_sector_number_produces_different_ciphertext() {
        let fvek = [0x42u8; 32];
        let sector = [0xAAu8; 512];

        let first = aes_cbc_encrypt_sector(&fvek, &sector, 0).unwrap();
        let second = aes_cbc_encrypt_sector(&fvek, &sector, 1).unwrap();

        assert_ne!(first, second);
        assert_eq!(
            aes_cbc_decrypt_sector(&fvek, &first, 0).unwrap(),
            aes_cbc_decrypt_sector(&fvek, &second, 1).unwrap()
        );
        assert_ne!(aes_cbc_decrypt_sector(&fvek, &first, 1).unwrap(), sector);
    }

    #[test]
    fn sector_iv_is_the_little_endian_sector_number() {
        assert_eq!(sector_iv(0), [0u8; 16]);
        assert_eq!(&sector_iv(1)[..8], &[1, 0, 0, 0, 0, 0, 0, 0][..]);
        assert_eq!(&sector_iv(u64::MAX)[..8], &[0xFF; 8][..]);
        assert_eq!(&sector_iv(1)[8..], &[0u8; 8][..]);
    }

    #[test]
    fn rejects_malformed_sector_input() {
        let fvek = [0x42u8; 16];
        assert!(aes_cbc_decrypt_sector(&fvek, &[], 0).is_err());
        assert!(aes_cbc_decrypt_sector(&fvek, &[0u8; 15], 0).is_err());
        assert!(aes_cbc_decrypt_sector(&[0u8; 8], &[0u8; 16], 0).is_err());
        assert!(aes_cbc_encrypt_sector(&[0u8; 24], &[0u8; 16], 0).is_err());
    }
}
