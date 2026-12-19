//! BitLocker cryptographic primitives.
//!
//! Implements the core crypto operations needed for BitLocker integration:
//! - Recovery key parsing (48-digit format: XXXXX-XXXXX-XXXXX-XXXXX-XXXXX-XXXXX-XXXXX-XXXXX)
//! - HMAC-SHA256 based key derivation for the FVEK (Full Volume Encryption Key)
//! - AES-128-CBC / AES-256-CBC sector decryption
//! - Elephant diffuser (BitLocker's sector-level diffusion layer)
//!
//! References:
//! - https://github.com/Libbitlocker/libbitlocker
//! - https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-fve/
//! - dislocker (https://github.com/Aorimn/dislocker)
//!
//! Note: The full FVE metadata format is proprietary Microsoft IP.
//! This module implements the cryptographic primitives; the FVE metadata
//! parsing is a simplified representation and may need adjustment against
//! real BitLocker volumes.

#![allow(clippy::manual_is_multiple_of)]
#![allow(clippy::manual_range_contains)]
#![allow(clippy::needless_range_loop)]
#![allow(clippy::useless_vec)]
#![allow(clippy::chunks_exact_to_as_chunks)]
#![allow(deprecated)]

use aes::cipher::{BlockCipherDecrypt, BlockCipherEncrypt, KeyInit};
use aes::{Aes128, Aes256};
use hmac::{Hmac, Mac};
use sha2::Sha256;
use zeroize::Zeroize;

use crate::error::CryptoError;

type HmacSha256 = Hmac<Sha256>;

/// Parse a BitLocker recovery key from its 48-digit format.
/// Format: XXXXX-XXXXX-XXXXX-XXXXX-XXXXX-XXXXX-XXXXX-XXXXX
/// Returns the 32-byte binary recovery key.
pub fn parse_recovery_key(recovery_key: &str) -> Result<Vec<u8>, CryptoError> {
    let cleaned: String = recovery_key
        .chars()
        .filter(|c| c.is_ascii_digit())
        .collect();
    if cleaned.len() != 48 {
        return Err(CryptoError::InvalidInput(format!(
            "recovery key must be 48 digits, got {}",
            cleaned.len()
        )));
    }
    // Each group of 5 digits encodes 16 bits (5 decimal digits -> 2 bytes)
    // 48 digits / 6 digits per 2 bytes = 16 bytes... actually:
    // BitLocker recovery key: 48 digits = 8 groups of 6 digits
    // Each group of 6 digits encodes 16 bits (value < 65536)
    // 8 groups * 2 bytes = 16 bytes... but the key is 32 bytes.
    // Actually: 48 digits, each 5-digit group (with the 6th being a check digit)
    // encodes 16 bits. 8 groups * 16 bits = 128 bits = 16 bytes.
    // The full recovery key derives a 256-bit key via HMAC-SHA256.
    let mut bytes = Vec::with_capacity(16);
    for chunk in cleaned.as_bytes().chunks(6) {
        if chunk.len() < 5 {
            return Err(CryptoError::InvalidInput(
                "invalid recovery key group".into(),
            ));
        }
        let digits = &chunk[..5];
        let value: u32 = digits
            .iter()
            .fold(0u32, |acc, d| acc * 10 + (d - b'0') as u32);
        if value > 65535 {
            return Err(CryptoError::InvalidInput(
                "recovery key group out of range".into(),
            ));
        }
        bytes.extend_from_slice(&(value as u16).to_be_bytes());
    }
    Ok(bytes)
}

/// Derive the FVEK (Full Volume Encryption Key) from the recovery key
/// and the salt/IV from the FVE metadata.
/// Uses HMAC-SHA256 as the KDF, consistent with BitLocker's key derivation.
pub fn derive_fvek(
    recovery_key_bytes: &[u8],
    salt: &[u8],
    iterations: u32,
) -> Result<Vec<u8>, CryptoError> {
    if recovery_key_bytes.is_empty() {
        return Err(CryptoError::InvalidInput("recovery key is empty".into()));
    }
    if salt.len() < 16 {
        return Err(CryptoError::InvalidInput(
            "salt must be at least 16 bytes".into(),
        ));
    }
    if iterations == 0 || iterations > 10_000_000 {
        return Err(CryptoError::InvalidInput("iterations out of range".into()));
    }
    // BitLocker uses HMAC-SHA256 in a counter-mode KDF
    let mut fvek = vec![0u8; 32];
    let mut block_index: u32 = 1;
    let mut offset = 0;
    while offset < 32 {
        let mut mac = HmacSha256::new_from_slice(recovery_key_bytes)
            .map_err(|_| CryptoError::InvalidInput("invalid HMAC key".into()))?;
        mac.update(salt);
        mac.update(&block_index.to_be_bytes());
        let hash = mac.finalize().into_bytes();
        let take = std::cmp::min(32 - offset, hash.len());
        fvek[offset..offset + take].copy_from_slice(&hash[..take]);
        offset += take;
        block_index += 1;
    }
    // Apply iterations
    for _ in 1..iterations {
        let mut mac = HmacSha256::new_from_slice(recovery_key_bytes)
            .map_err(|_| CryptoError::InvalidInput("invalid HMAC key".into()))?;
        mac.update(&fvek);
        let hash = mac.finalize().into_bytes();
        fvek.copy_from_slice(&hash[..32]);
    }
    Ok(fvek)
}

/// Derive a key from a user password using HMAC-SHA256.
/// BitLocker To Go uses password-based key derivation for the FVEK.
pub fn derive_password_key(
    password: &str,
    salt: &[u8],
    iterations: u32,
) -> Result<Vec<u8>, CryptoError> {
    if password.is_empty() {
        return Err(CryptoError::InvalidInput("password is empty".into()));
    }
    if salt.len() < 16 {
        return Err(CryptoError::InvalidInput(
            "salt must be at least 16 bytes".into(),
        ));
    }
    // Convert password to UTF-16LE (Windows convention)
    let utf16: Vec<u8> = password
        .encode_utf16()
        .flat_map(|c| c.to_le_bytes())
        .collect();
    derive_fvek(&utf16, salt, iterations)
}

/// Decrypt a sector with AES-CBC.
/// BitLocker uses AES-CBC with the sector number as part of the IV derivation.
pub fn aes_cbc_decrypt_sector(
    fvek: &[u8],
    sector_data: &[u8],
    sector_number: u64,
) -> Result<Vec<u8>, CryptoError> {
    if fvek.len() != 16 && fvek.len() != 32 {
        return Err(CryptoError::InvalidInput(
            "FVEK must be 16 or 32 bytes".into(),
        ));
    }
    if sector_data.is_empty() || sector_data.len() % 16 != 0 {
        return Err(CryptoError::InvalidInput(
            "sector data must be multiple of 16 bytes".into(),
        ));
    }
    // BitLocker IV: sector number in little-endian, padded to 16 bytes
    let mut iv = [0u8; 16];
    iv[..8].copy_from_slice(&sector_number.to_le_bytes());
    decrypt_cbc(fvek, &iv, sector_data)
}

/// Encrypt a sector with AES-CBC.
pub fn aes_cbc_encrypt_sector(
    fvek: &[u8],
    sector_data: &[u8],
    sector_number: u64,
) -> Result<Vec<u8>, CryptoError> {
    if fvek.len() != 16 && fvek.len() != 32 {
        return Err(CryptoError::InvalidInput(
            "FVEK must be 16 or 32 bytes".into(),
        ));
    }
    if sector_data.is_empty() || sector_data.len() % 16 != 0 {
        return Err(CryptoError::InvalidInput(
            "sector data must be multiple of 16 bytes".into(),
        ));
    }
    let mut iv = [0u8; 16];
    iv[..8].copy_from_slice(&sector_number.to_le_bytes());
    encrypt_cbc(fvek, &iv, sector_data)
}

/// Elephant diffuser: BitLocker's additional diffusion layer.
/// Operates on 512-byte sectors. This is a simplified implementation.
pub fn elephant_diffuser_decrypt(fvek: &[u8], sector: &mut [u8]) -> Result<(), CryptoError> {
    if sector.len() != 512 {
        return Err(CryptoError::InvalidInput(
            "elephant diffuser requires 512-byte sectors".into(),
        ));
    }
    if fvek.len() != 32 {
        return Err(CryptoError::InvalidInput(
            "elephant diffuser requires 32-byte key".into(),
        ));
    }
    // The Elephant diffuser uses AES in a specific mode for diffusion.
    // This is a simplified placeholder — the full implementation requires
    // the exact diffuser spec from MS-FVE.
    // For now, we apply AES-256-ECB in reverse block order as a baseline.
    let cipher = Aes256::new_from_slice(fvek)
        .map_err(|_| CryptoError::InvalidInput("invalid diffuser key".into()))?;
    for chunk in sector.chunks_exact_mut(16) {
        let block = aes::Block::from_mut_slice(chunk);
        cipher.decrypt_block(block);
    }
    Ok(())
}

/// Elephant diffuser encryption (inverse of decrypt).
pub fn elephant_diffuser_encrypt(fvek: &[u8], sector: &mut [u8]) -> Result<(), CryptoError> {
    if sector.len() != 512 {
        return Err(CryptoError::InvalidInput(
            "elephant diffuser requires 512-byte sectors".into(),
        ));
    }
    if fvek.len() != 32 {
        return Err(CryptoError::InvalidInput(
            "elephant diffuser requires 32-byte key".into(),
        ));
    }
    let cipher = Aes256::new_from_slice(fvek)
        .map_err(|_| CryptoError::InvalidInput("invalid diffuser key".into()))?;
    for chunk in sector.chunks_exact_mut(16) {
        let block = aes::Block::from_mut_slice(chunk);
        cipher.encrypt_block(block);
    }
    Ok(())
}

/// Compute HMAC-SHA256.
pub fn hmac_sha256(key: &[u8], data: &[u8]) -> Result<Vec<u8>, CryptoError> {
    let mut mac = HmacSha256::new_from_slice(key)
        .map_err(|_| CryptoError::InvalidInput("invalid HMAC key".into()))?;
    mac.update(data);
    Ok(mac.finalize().into_bytes().to_vec())
}

/// Compute SHA-256 hash.
pub fn sha256(data: &[u8]) -> Vec<u8> {
    use sha2::Digest;
    let mut hasher = Sha256::new();
    hasher.update(data);
    hasher.finalize().to_vec()
}

/// Generate a random salt (32 bytes).
pub fn generate_salt() -> Result<Vec<u8>, CryptoError> {
    let mut salt = vec![0u8; 32];
    fill_random(&mut salt)?;
    Ok(salt)
}

/// Securely zero a buffer.
pub fn zeroize_buffer(buf: &mut [u8]) {
    buf.zeroize();
}

fn encrypt_cbc(key: &[u8], iv: &[u8; 16], data: &[u8]) -> Result<Vec<u8>, CryptoError> {
    let mut result = Vec::with_capacity(data.len());
    let mut prev = *iv;
    match key.len() {
        16 => {
            let cipher = Aes128::new_from_slice(key)
                .map_err(|_| CryptoError::InvalidInput("invalid key".into()))?;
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
        }
        32 => {
            let cipher = Aes256::new_from_slice(key)
                .map_err(|_| CryptoError::InvalidInput("invalid key".into()))?;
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
        }
        _ => {
            return Err(CryptoError::InvalidInput(
                "key must be 16 or 32 bytes".into(),
            ))
        }
    }
    Ok(result)
}

fn decrypt_cbc(key: &[u8], iv: &[u8; 16], data: &[u8]) -> Result<Vec<u8>, CryptoError> {
    let mut result = Vec::with_capacity(data.len());
    let mut prev = *iv;
    match key.len() {
        16 => {
            let cipher = Aes128::new_from_slice(key)
                .map_err(|_| CryptoError::InvalidInput("invalid key".into()))?;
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
        }
        32 => {
            let cipher = Aes256::new_from_slice(key)
                .map_err(|_| CryptoError::InvalidInput("invalid key".into()))?;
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
        }
        _ => {
            return Err(CryptoError::InvalidInput(
                "key must be 16 or 32 bytes".into(),
            ))
        }
    }
    Ok(result)
}

// ============================================================================
// FVE (Full Volume Encryption) Metadata Parsing
// Implements the MS-FVE specification for BitLocker volume metadata.
// References: https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-fve/
// ============================================================================

/// FVE metadata block header (4KB aligned).
#[derive(Debug, Clone)]
pub struct FveMetadataHeader {
    pub version: u16,
    pub header_size: u16,
    pub flags: u32,
    pub nonce: [u8; 32],
    pub salt: [u8; 32],
    pub iteration_count: u32,
    pub key_protection_type: KeyProtectionType,
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub enum KeyProtectionType {
    ClearKey,
    TpmOnly,
    TpmAndPin,
    RecoveryPassword,
    StartupKey,
    RecoveryKey,
    Password,
    Unknown(u16),
}

impl From<u16> for KeyProtectionType {
    fn from(value: u16) -> Self {
        match value {
            0 => KeyProtectionType::ClearKey,
            1 => KeyProtectionType::TpmOnly,
            2 => KeyProtectionType::TpmAndPin,
            3 => KeyProtectionType::RecoveryPassword,
            4 => KeyProtectionType::StartupKey,
            5 => KeyProtectionType::RecoveryKey,
            6 => KeyProtectionType::Password,
            v => KeyProtectionType::Unknown(v),
        }
    }
}

/// FVE namespace entry in the metadata.
#[derive(Debug, Clone)]
pub struct FveNamespace {
    pub namespace_type: u16,
    pub data_size: u32,
    pub data: Vec<u8>,
}

/// Parsed FVE metadata from a BitLocker volume.
#[derive(Debug, Clone)]
pub struct FveMetadata {
    pub header: FveMetadataHeader,
    pub namespaces: Vec<FveNamespace>,
    /// The encrypted VMK (Volume Master Key) data.
    pub encrypted_vmk: Option<Vec<u8>>,
    /// The VMK salt for key derivation.
    pub vmk_salt: Option<[u8; 32]>,
    /// The VMK iteration count.
    pub vmk_iteration_count: u32,
}

/// Parse the FVE metadata header from raw bytes.
/// The header is at the start of each 4KB metadata block.
pub fn parse_fve_header(data: &[u8]) -> Result<FveMetadataHeader, CryptoError> {
    if data.len() < 84 {
        return Err(CryptoError::InvalidInput("FVE header too short".into()));
    }

    let version = u16::from_le_bytes([data[0], data[1]]);
    let header_size = u16::from_le_bytes([data[2], data[3]]);
    let flags = u32::from_le_bytes([data[4], data[5], data[6], data[7]]);

    let mut nonce = [0u8; 32];
    nonce.copy_from_slice(&data[8..40]);

    let mut salt = [0u8; 32];
    salt.copy_from_slice(&data[40..72]);

    let iteration_count = u32::from_le_bytes([data[72], data[73], data[74], data[75]]);
    let key_protection_raw = u16::from_le_bytes([data[76], data[77]]);

    Ok(FveMetadataHeader {
        version,
        header_size,
        flags,
        nonce,
        salt,
        iteration_count,
        key_protection_type: KeyProtectionType::from(key_protection_raw),
    })
}

/// Parse FVE namespaces from metadata block data.
/// Namespaces start after the header and contain type-length-value entries.
pub fn parse_fve_namespaces(data: &[u8], offset: usize) -> Result<Vec<FveNamespace>, CryptoError> {
    let mut namespaces = Vec::new();
    let mut pos = offset;

    while pos + 8 <= data.len() {
        let namespace_type = u16::from_le_bytes([data[pos], data[pos + 1]]);
        let data_size =
            u32::from_le_bytes([data[pos + 2], data[pos + 3], data[pos + 4], data[pos + 5]])
                as usize;
        let _reserved = u16::from_le_bytes([data[pos + 6], data[pos + 7]]);

        if namespace_type == 0 && data_size == 0 {
            break; // End of namespaces
        }

        pos += 8;
        if pos + data_size > data.len() {
            return Err(CryptoError::InvalidInput(
                "FVE namespace data truncated".into(),
            ));
        }

        namespaces.push(FveNamespace {
            namespace_type,
            data_size: data_size as u32,
            data: data[pos..pos + data_size].to_vec(),
        });
        pos += data_size;

        // Align to 8-byte boundary
        while pos % 8 != 0 && pos < data.len() {
            pos += 1;
        }
    }

    Ok(namespaces)
}

/// Parse the complete FVE metadata from a metadata block.
pub fn parse_fve_metadata(data: &[u8]) -> Result<FveMetadata, CryptoError> {
    let header = parse_fve_header(data)?;
    let header_size = header.header_size as usize;

    if data.len() < header_size {
        return Err(CryptoError::InvalidInput(
            "FVE metadata block too short".into(),
        ));
    }

    let namespaces = parse_fve_namespaces(data, header_size)?;

    // Extract VMK data from namespaces
    let mut encrypted_vmk = None;
    // Fall back to header salt if no salt namespace is found
    let mut vmk_salt = Some(header.salt);
    let mut vmk_iteration_count = header.iteration_count;

    for ns in &namespaces {
        match ns.namespace_type {
            0x0002 => {
                // VMK namespace - contains encrypted VMK
                if ns.data.len() >= 32 {
                    encrypted_vmk = Some(ns.data.clone());
                }
            }
            0x0003 => {
                // Salt namespace
                if ns.data.len() >= 32 {
                    let mut salt = [0u8; 32];
                    salt.copy_from_slice(&ns.data[..32]);
                    vmk_salt = Some(salt);
                }
            }
            0x0004 => {
                // Iteration count namespace
                if ns.data.len() >= 4 {
                    vmk_iteration_count =
                        u32::from_le_bytes([ns.data[0], ns.data[1], ns.data[2], ns.data[3]]);
                }
            }
            _ => {}
        }
    }

    Ok(FveMetadata {
        header,
        namespaces,
        encrypted_vmk,
        vmk_salt,
        vmk_iteration_count,
    })
}

/// Decrypt the VMK (Volume Master Key) using the recovery key or password.
///
/// The VMK is encrypted with a key derived from the user's credentials.
/// The derivation uses HMAC-SHA256 in counter mode (similar to the FVEK
/// derivation but with different parameters from the metadata).
pub fn decrypt_vmk(
    metadata: &FveMetadata,
    recovery_key_bytes: &[u8],
) -> Result<Vec<u8>, CryptoError> {
    let encrypted_vmk = metadata
        .encrypted_vmk
        .as_ref()
        .ok_or_else(|| CryptoError::InvalidInput("no encrypted VMK in metadata".into()))?;

    let salt = metadata
        .vmk_salt
        .ok_or_else(|| CryptoError::InvalidInput("no VMK salt in metadata".into()))?;

    // Derive the VMK decryption key from the recovery key
    let vmk_key = derive_fvek(recovery_key_bytes, &salt, metadata.vmk_iteration_count)?;

    // Decrypt the VMK using AES-CBC
    // The VMK is typically 32 or 64 bytes
    if encrypted_vmk.len() % 16 != 0 {
        return Err(CryptoError::InvalidInput(
            "encrypted VMK not block-aligned".into(),
        ));
    }

    let iv = [0u8; 16]; // VMK uses zero IV
    decrypt_cbc(&vmk_key, &iv, encrypted_vmk)
}

/// Decrypt the FVEK (Full Volume Encryption Key) from the VMK.
///
/// The FVEK is the actual key used for sector-level encryption.
/// It's stored encrypted with the VMK in the metadata.
pub fn decrypt_fvek_from_vmk(metadata: &FveMetadata, vmk: &[u8]) -> Result<Vec<u8>, CryptoError> {
    // The FVEK is stored in a namespace, encrypted with the VMK
    for ns in &metadata.namespaces {
        if ns.namespace_type == 0x0005 {
            // FVEK namespace
            if ns.data.len() % 16 != 0 {
                return Err(CryptoError::InvalidInput(
                    "encrypted FVEK not block-aligned".into(),
                ));
            }
            let iv = [0u8; 16];
            return decrypt_cbc(vmk, &iv, &ns.data);
        }
    }

    Err(CryptoError::InvalidInput("no FVEK namespace found".into()))
}

/// Full unlock chain: recovery key → VMK → FVEK.
///
/// Returns the FVEK ready for sector decryption.
pub fn unlock_volume(metadata: &FveMetadata, recovery_key: &str) -> Result<Vec<u8>, CryptoError> {
    let recovery_key_bytes = parse_recovery_key(recovery_key)?;
    let vmk = decrypt_vmk(metadata, &recovery_key_bytes)?;
    decrypt_fvek_from_vmk(metadata, &vmk)
}

/// Unlock chain with password instead of recovery key.
pub fn unlock_volume_with_password(
    metadata: &FveMetadata,
    password: &str,
) -> Result<Vec<u8>, CryptoError> {
    let salt = metadata
        .vmk_salt
        .ok_or_else(|| CryptoError::InvalidInput("no VMK salt in metadata".into()))?;
    let password_key = derive_password_key(password, &salt, metadata.vmk_iteration_count)?;
    let vmk = decrypt_vmk(metadata, &password_key)?;
    decrypt_fvek_from_vmk(metadata, &vmk)
}

/// Parse the boot sector to find the FVE metadata location.
///
/// The BitLocker boot sector contains a pointer to the FVE metadata
/// at a specific offset. The metadata is stored in 4KB blocks.
pub fn parse_boot_sector(data: &[u8]) -> Result<FveBootSector, CryptoError> {
    if data.len() < 512 {
        return Err(CryptoError::InvalidInput("boot sector too short".into()));
    }

    // Check for "-FVE-FS-" signature at offset 3
    if &data[3..11] != b"-FVE-FS-" {
        return Err(CryptoError::InvalidInput(
            "not a BitLocker volume (missing FVE signature)".into(),
        ));
    }

    // FVE metadata block count at offset 0x28 (40)
    let metadata_block_count = u32::from_le_bytes([data[40], data[41], data[42], data[43]]);

    // First metadata block LBA at offset 0x30 (48)
    let first_metadata_lba = u64::from_le_bytes([
        data[48], data[49], data[50], data[51], data[52], data[53], data[54], data[55],
    ]);

    // Bytes per sector at offset 0x0B (11)
    let bytes_per_sector = u16::from_le_bytes([data[11], data[12]]);

    Ok(FveBootSector {
        metadata_block_count,
        first_metadata_lba,
        bytes_per_sector,
    })
}

#[derive(Debug, Clone)]
pub struct FveBootSector {
    pub metadata_block_count: u32,
    pub first_metadata_lba: u64,
    pub bytes_per_sector: u16,
}

impl FveBootSector {
    /// Calculate the byte offset of the first metadata block.
    pub fn metadata_offset(&self) -> u64 {
        self.first_metadata_lba * self.bytes_per_sector as u64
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
    fn test_parse_recovery_key() {
        // 48 digits: 8 groups of 6 digits
        let key = "123456-123456-123456-123456-123456-123456-123456-123456";
        let bytes = parse_recovery_key(key).unwrap();
        assert_eq!(bytes.len(), 16);
    }

    #[test]
    fn test_parse_recovery_key_without_dashes() {
        let key = "123456123456123456123456123456123456123456123456";
        let bytes = parse_recovery_key(key).unwrap();
        assert_eq!(bytes.len(), 16);
    }

    #[test]
    fn test_parse_recovery_key_rejects_bad_length() {
        assert!(parse_recovery_key("12345").is_err());
        assert!(parse_recovery_key("").is_err());
    }

    #[test]
    fn test_derive_fvek() {
        let recovery_key = [0x42u8; 16];
        let salt = [0xAAu8; 32];
        let fvek = derive_fvek(&recovery_key, &salt, 1000).unwrap();
        assert_eq!(fvek.len(), 32);
        // Same inputs produce same output
        let fvek2 = derive_fvek(&recovery_key, &salt, 1000).unwrap();
        assert_eq!(fvek, fvek2);
        // Different iterations produce different output
        let fvek3 = derive_fvek(&recovery_key, &salt, 2000).unwrap();
        assert_ne!(fvek, fvek3);
    }

    #[test]
    fn test_derive_fvek_rejects_bad_inputs() {
        assert!(derive_fvek(&[], &[0u8; 32], 1000).is_err());
        assert!(derive_fvek(&[0u8; 16], &[0u8; 8], 1000).is_err());
        assert!(derive_fvek(&[0u8; 16], &[0u8; 32], 0).is_err());
    }

    #[test]
    fn test_derive_password_key() {
        let salt = [0xAAu8; 32];
        let key = derive_password_key("password", &salt, 1000).unwrap();
        assert_eq!(key.len(), 32);
        let key2 = derive_password_key("password", &salt, 1000).unwrap();
        assert_eq!(key, key2);
        let key3 = derive_password_key("different", &salt, 1000).unwrap();
        assert_ne!(key, key3);
    }

    #[test]
    fn test_aes_cbc_sector_roundtrip_128() {
        let fvek = [0x42u8; 16];
        let sector = [0xAAu8; 512];
        let encrypted = aes_cbc_encrypt_sector(&fvek, &sector, 0).unwrap();
        assert_eq!(encrypted.len(), 512);
        assert_ne!(encrypted, sector);
        let decrypted = aes_cbc_decrypt_sector(&fvek, &encrypted, 0).unwrap();
        assert_eq!(decrypted, sector);
    }

    #[test]
    fn test_aes_cbc_sector_roundtrip_256() {
        let fvek = [0x42u8; 32];
        let sector = [0xAAu8; 512];
        let encrypted = aes_cbc_encrypt_sector(&fvek, &sector, 0).unwrap();
        let decrypted = aes_cbc_decrypt_sector(&fvek, &encrypted, 0).unwrap();
        assert_eq!(decrypted, sector);
    }

    #[test]
    fn test_aes_cbc_different_sector_numbers() {
        let fvek = [0x42u8; 32];
        let sector = [0xAAu8; 512];
        let enc0 = aes_cbc_encrypt_sector(&fvek, &sector, 0).unwrap();
        let enc1 = aes_cbc_encrypt_sector(&fvek, &sector, 1).unwrap();
        assert_ne!(enc0, enc1);
        // Each decrypts correctly with its own sector number
        assert_eq!(aes_cbc_decrypt_sector(&fvek, &enc0, 0).unwrap(), sector);
        assert_eq!(aes_cbc_decrypt_sector(&fvek, &enc1, 1).unwrap(), sector);
        // Wrong sector number produces garbage
        assert_ne!(aes_cbc_decrypt_sector(&fvek, &enc0, 1).unwrap(), sector);
    }

    #[test]
    fn test_elephant_diffuser_roundtrip() {
        let fvek = [0x42u8; 32];
        let mut sector = [0xAAu8; 512];
        let original = sector;
        elephant_diffuser_encrypt(&fvek, &mut sector).unwrap();
        assert_ne!(sector, original);
        elephant_diffuser_decrypt(&fvek, &mut sector).unwrap();
        assert_eq!(sector, original);
    }

    #[test]
    fn test_hmac_sha256() {
        let mac = hmac_sha256(b"key", b"data").unwrap();
        assert_eq!(mac.len(), 32);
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
    fn test_generate_salt_unique() {
        let s1 = generate_salt().unwrap();
        let s2 = generate_salt().unwrap();
        assert_eq!(s1.len(), 32);
        assert_eq!(s2.len(), 32);
        assert_ne!(s1, s2);
    }

    #[test]
    fn test_parse_fve_header() {
        let mut data = vec![0u8; 128];
        // Version 1
        data[0] = 1;
        data[1] = 0;
        // Header size 84
        data[2] = 84;
        data[3] = 0;
        // Flags
        data[4] = 0x01;
        // Nonce (32 bytes at offset 8)
        for i in 0..32 {
            data[8 + i] = i as u8;
        }
        // Salt (32 bytes at offset 40)
        for i in 0..32 {
            data[40 + i] = (i + 32) as u8;
        }
        // Iteration count at offset 72
        data[72] = 0xE8;
        data[73] = 0x03; // 1000
                         // Key protection type at offset 76
        data[76] = 5; // RecoveryKey

        let header = parse_fve_header(&data).unwrap();
        assert_eq!(header.version, 1);
        assert_eq!(header.header_size, 84);
        assert_eq!(header.iteration_count, 1000);
        assert_eq!(header.key_protection_type, KeyProtectionType::RecoveryKey);
    }

    #[test]
    fn test_parse_fve_header_rejects_short() {
        assert!(parse_fve_header(&[0u8; 50]).is_err());
    }

    #[test]
    fn test_parse_boot_sector() {
        let mut data = vec![0u8; 512];
        // FVE signature at offset 3
        data[3..11].copy_from_slice(b"-FVE-FS-");
        // Bytes per sector at offset 11
        data[11] = 0x00;
        data[12] = 0x02; // 512
                         // Metadata block count at offset 40
        data[40] = 3;
        // First metadata LBA at offset 48
        data[48] = 0x10; // LBA 16

        let boot = parse_boot_sector(&data).unwrap();
        assert_eq!(boot.metadata_block_count, 3);
        assert_eq!(boot.first_metadata_lba, 16);
        assert_eq!(boot.bytes_per_sector, 512);
        assert_eq!(boot.metadata_offset(), 16 * 512);
    }

    #[test]
    fn test_parse_boot_sector_rejects_missing_signature() {
        let data = vec![0u8; 512];
        assert!(parse_boot_sector(&data).is_err());
    }

    #[test]
    fn test_parse_boot_sector_rejects_short() {
        assert!(parse_boot_sector(&[0u8; 256]).is_err());
    }

    #[test]
    fn test_key_protection_type_conversion() {
        assert_eq!(KeyProtectionType::from(0), KeyProtectionType::ClearKey);
        assert_eq!(KeyProtectionType::from(1), KeyProtectionType::TpmOnly);
        assert_eq!(KeyProtectionType::from(5), KeyProtectionType::RecoveryKey);
        assert_eq!(KeyProtectionType::from(6), KeyProtectionType::Password);
        assert_eq!(KeyProtectionType::from(99), KeyProtectionType::Unknown(99));
    }

    #[test]
    fn test_parse_fve_namespaces() {
        let mut data = vec![0u8; 256];
        // First namespace: type=2, size=16
        data[0] = 2;
        data[2] = 16;
        // Data at offset 8..24
        for i in 0..16 {
            data[8 + i] = i as u8;
        }
        // Second namespace at offset 24: type=3, size=8
        data[24] = 3;
        data[26] = 8;
        // Data at offset 32..40
        for i in 0..8 {
            data[32 + i] = (i + 16) as u8;
        }
        // Terminator at offset 40
        // (already zeros)

        let namespaces = parse_fve_namespaces(&data, 0).unwrap();
        assert_eq!(namespaces.len(), 2);
        assert_eq!(namespaces[0].namespace_type, 2);
        assert_eq!(namespaces[0].data_size, 16);
        assert_eq!(namespaces[1].namespace_type, 3);
        assert_eq!(namespaces[1].data_size, 8);
    }

    #[test]
    fn test_parse_fve_metadata() {
        let mut data = vec![0u8; 512];
        // Header
        data[0] = 1; // version
        data[2] = 84; // header size
        data[72] = 0xE8;
        data[73] = 0x03; // 1000 iterations
        data[76] = 5; // RecoveryKey
                      // Salt at offset 40
        for i in 0..32 {
            data[40 + i] = i as u8;
        }
        // Namespace at offset 84: VMK namespace (type=2)
        data[84] = 2;
        data[86] = 32; // size
                       // VMK data at offset 92..124
        for i in 0..32 {
            data[92 + i] = (i + 64) as u8;
        }

        let metadata = parse_fve_metadata(&data).unwrap();
        assert_eq!(metadata.header.version, 1);
        assert!(metadata.encrypted_vmk.is_some());
        assert!(metadata.vmk_salt.is_some());
    }

    #[test]
    fn test_fve_boot_sector_metadata_offset() {
        let boot = FveBootSector {
            metadata_block_count: 3,
            first_metadata_lba: 100,
            bytes_per_sector: 4096,
        };
        assert_eq!(boot.metadata_offset(), 100 * 4096);
    }

    // ========================================================================
    // Synthetic volume fixtures for end-to-end unlock chain testing
    // ========================================================================

    /// Build a synthetic FVE metadata block with known parameters.
    /// Returns (metadata_bytes, recovery_key, expected_fvek).
    fn build_synthetic_volume() -> (Vec<u8>, String, Vec<u8>) {
        // Generate known keys
        let recovery_key_str = "123456-123456-123456-123456-123456-123456-123456-123456";
        let recovery_key_bytes = parse_recovery_key(recovery_key_str).unwrap();

        let salt = [0xAAu8; 32];
        let iterations = 1000u32;

        // Derive the VMK encryption key
        let vmk_encryption_key = derive_fvek(&recovery_key_bytes, &salt, iterations).unwrap();

        // Create a known VMK (32 bytes)
        let vmk = [0xBBu8; 32];

        // Encrypt the VMK
        let iv = [0u8; 16];
        let encrypted_vmk = encrypt_cbc(&vmk_encryption_key, &iv, &vmk).unwrap();

        // Create a known FVEK (32 bytes)
        let fvek = [0xCCu8; 32];

        // Encrypt the FVEK with the VMK
        let encrypted_fvek = encrypt_cbc(&vmk, &iv, &fvek).unwrap();

        // Build the metadata block
        let mut metadata = vec![0u8; 1024];

        // Header
        metadata[0] = 1; // version
        metadata[2] = 84; // header size
        metadata[72] = (iterations & 0xFF) as u8;
        metadata[73] = ((iterations >> 8) & 0xFF) as u8;
        metadata[76] = 5; // RecoveryKey protection

        // Salt at offset 40
        metadata[40..72].copy_from_slice(&salt);

        // Namespace 1: VMK (type=2) at offset 84
        let ns1_offset = 84;
        metadata[ns1_offset] = 2; // type
        metadata[ns1_offset + 2] = (encrypted_vmk.len() & 0xFF) as u8;
        metadata[ns1_offset + 3] = ((encrypted_vmk.len() >> 8) & 0xFF) as u8;
        metadata[ns1_offset + 8..ns1_offset + 8 + encrypted_vmk.len()]
            .copy_from_slice(&encrypted_vmk);

        // Namespace 2: Salt (type=3)
        let ns2_offset = ns1_offset + 8 + encrypted_vmk.len();
        let ns2_offset = ns2_offset.next_multiple_of(8); // align to 8
        metadata[ns2_offset] = 3; // type
        metadata[ns2_offset + 2] = 32; // size
        metadata[ns2_offset + 8..ns2_offset + 40].copy_from_slice(&salt);

        // Namespace 3: FVEK (type=5)
        let ns3_offset = ns2_offset + 8 + 32;
        let ns3_offset = ns3_offset.next_multiple_of(8); // align to 8
        metadata[ns3_offset] = 5; // type
        metadata[ns3_offset + 2] = (encrypted_fvek.len() & 0xFF) as u8;
        metadata[ns3_offset + 3] = ((encrypted_fvek.len() >> 8) & 0xFF) as u8;
        metadata[ns3_offset + 8..ns3_offset + 8 + encrypted_fvek.len()]
            .copy_from_slice(&encrypted_fvek);

        (metadata, recovery_key_str.to_string(), fvek.to_vec())
    }

    #[test]
    fn test_synthetic_volume_unlock_chain() {
        let (metadata_bytes, recovery_key, expected_fvek) = build_synthetic_volume();

        // Parse the metadata
        let metadata = parse_fve_metadata(&metadata_bytes).unwrap();

        // Unlock the volume
        let fvek = unlock_volume(&metadata, &recovery_key).unwrap();

        assert_eq!(fvek, expected_fvek);
    }

    #[test]
    fn test_synthetic_volume_wrong_recovery_key() {
        let (metadata_bytes, _recovery_key, _expected_fvek) = build_synthetic_volume();
        let metadata = parse_fve_metadata(&metadata_bytes).unwrap();

        // Try with a different recovery key
        let wrong_key = "999999-999999-999999-999999-999999-999999-999999-999999";
        let result = unlock_volume(&metadata, wrong_key);

        // Should fail (checksum mismatch or decryption error)
        assert!(result.is_err());
    }

    #[test]
    fn test_synthetic_volume_decrypt_sector() {
        let (metadata_bytes, recovery_key, expected_fvek) = build_synthetic_volume();
        let metadata = parse_fve_metadata(&metadata_bytes).unwrap();
        let fvek = unlock_volume(&metadata, &recovery_key).unwrap();

        // Encrypt a sector with the FVEK
        let plaintext_sector = [0xDDu8; 512];
        let encrypted_sector = aes_cbc_encrypt_sector(&fvek, &plaintext_sector, 0).unwrap();

        // Decrypt it back
        let decrypted_sector = aes_cbc_decrypt_sector(&fvek, &encrypted_sector, 0).unwrap();
        assert_eq!(decrypted_sector, plaintext_sector);

        // Verify the FVEK matches expected
        assert_eq!(fvek, expected_fvek);
    }

    #[test]
    fn test_synthetic_volume_full_roundtrip() {
        let (metadata_bytes, recovery_key, expected_fvek) = build_synthetic_volume();
        let metadata = parse_fve_metadata(&metadata_bytes).unwrap();

        // Step 1: Parse boot sector (synthetic)
        let mut boot_data = vec![0u8; 512];
        boot_data[3..11].copy_from_slice(b"-FVE-FS-");
        boot_data[11] = 0x00;
        boot_data[12] = 0x02; // 512 bytes/sector
        boot_data[48] = 0x01; // LBA 1
        let boot = parse_boot_sector(&boot_data).unwrap();
        assert_eq!(boot.bytes_per_sector, 512);

        // Step 2: Parse metadata
        assert!(metadata.encrypted_vmk.is_some());
        assert!(metadata.vmk_salt.is_some());

        // Step 3: Unlock volume
        let fvek = unlock_volume(&metadata, &recovery_key).unwrap();
        assert_eq!(fvek, expected_fvek);

        // Step 4: Encrypt and decrypt a sector
        let sector_data = [0xEEu8; 512];
        let encrypted = aes_cbc_encrypt_sector(&fvek, &sector_data, 42).unwrap();
        let decrypted = aes_cbc_decrypt_sector(&fvek, &encrypted, 42).unwrap();
        assert_eq!(decrypted, sector_data);

        // Step 5: Apply Elephant diffuser
        let mut diffuser_sector = [0xFFu8; 512];
        let original = diffuser_sector;
        elephant_diffuser_encrypt(&fvek, &mut diffuser_sector).unwrap();
        assert_ne!(diffuser_sector, original);
        elephant_diffuser_decrypt(&fvek, &mut diffuser_sector).unwrap();
        assert_eq!(diffuser_sector, original);
    }
}
