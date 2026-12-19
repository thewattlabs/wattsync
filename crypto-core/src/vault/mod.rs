pub mod config;
pub mod file;
pub mod masterkey;
pub mod names;

use data_encoding::BASE64;
use hmac::{Hmac, KeyInit, Mac};
use rand::RngCore;
use serde::Serialize;
use sha2::Sha256;

use crate::error::CryptoError;

pub const RAW_KEY_LEN: usize = 64;

type HmacSha256 = Hmac<Sha256>;

pub(crate) fn hmac_sha256(key: &[u8], msg: &[u8]) -> Result<Vec<u8>, CryptoError> {
    let mut mac = <HmacSha256 as KeyInit>::new_from_slice(key)
        .map_err(|e| CryptoError::Kdf(format!("hmac key: {e}")))?;
    mac.update(msg);
    Ok(mac.finalize().into_bytes().to_vec())
}

pub(crate) fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for i in 0..a.len() {
        diff |= a[i] ^ b[i];
    }
    diff == 0
}

pub fn random_raw_key() -> [u8; RAW_KEY_LEN] {
    let mut key = [0u8; RAW_KEY_LEN];
    rand::rngs::OsRng.fill_bytes(&mut key);
    key
}

pub fn random_bytes(length: usize) -> Vec<u8> {
    let mut out = vec![0u8; length];
    rand::rngs::OsRng.fill_bytes(&mut out);
    out
}

pub fn new_uuid() -> String {
    let mut b = [0u8; 16];
    rand::rngs::OsRng.fill_bytes(&mut b);
    b[6] = (b[6] & 0x0f) | 0x40;
    b[8] = (b[8] & 0x3f) | 0x80;
    format!(
        "{:02x}{:02x}{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}{:02x}{:02x}{:02x}{:02x}",
        b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7], b[8], b[9], b[10], b[11], b[12], b[13], b[14], b[15]
    )
}

pub fn split_raw_key(raw_key: &[u8; RAW_KEY_LEN]) -> (&[u8], &[u8]) {
    (&raw_key[0..32], &raw_key[32..64])
}

#[derive(Serialize)]
pub struct CreateVaultResult {
    #[serde(rename = "masterkeyFile")]
    pub masterkey_file: String,
    #[serde(rename = "vaultConfigFile")]
    pub vault_config_file: String,
    #[serde(rename = "rawKey")]
    pub raw_key: String,
}

pub fn create_vault(passphrase: &str) -> Result<String, CryptoError> {
    let raw_key = random_raw_key();
    let masterkey_file = masterkey::create_masterkey_file(passphrase, &raw_key)?;
    let vault_config_file = config::create_vault_config(&raw_key, &new_uuid())?;
    let result = CreateVaultResult {
        masterkey_file,
        vault_config_file,
        raw_key: BASE64.encode(&raw_key),
    };
    serde_json::to_string(&result).map_err(|e| CryptoError::InvalidInput(format!("json: {e}")))
}

#[derive(Serialize)]
pub struct UnlockVaultResult {
    #[serde(rename = "rawKey")]
    pub raw_key: String,
    pub format: u32,
    #[serde(rename = "cipherCombo")]
    pub cipher_combo: String,
    #[serde(rename = "shorteningThreshold")]
    pub shortening_threshold: u32,
    #[serde(rename = "vaultId")]
    pub vault_id: String,
}

pub fn unlock_vault(
    masterkey_file: &str,
    vault_config_file: &str,
    passphrase: &str,
) -> Result<String, CryptoError> {
    let raw_key = masterkey::unlock_masterkey_file(masterkey_file, passphrase)?;
    let config = config::verify_vault_config(vault_config_file, &raw_key)?;
    let result = UnlockVaultResult {
        raw_key: BASE64.encode(&raw_key),
        format: config.format,
        cipher_combo: config.cipher_combo,
        shortening_threshold: config.shortening_threshold,
        vault_id: config.vault_id,
    };
    serde_json::to_string(&result).map_err(|e| CryptoError::InvalidInput(format!("json: {e}")))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn create_then_unlock_roundtrip() {
        let created = create_vault("correct horse battery staple").unwrap();
        let parsed: serde_json::Value = serde_json::from_str(&created).unwrap();
        let masterkey_file = parsed["masterkeyFile"].as_str().unwrap();
        let vault_config_file = parsed["vaultConfigFile"].as_str().unwrap();
        let unlocked = unlock_vault(
            masterkey_file,
            vault_config_file,
            "correct horse battery staple",
        )
        .unwrap();
        let unlocked_json: serde_json::Value = serde_json::from_str(&unlocked).unwrap();
        assert_eq!(unlocked_json["format"].as_u64().unwrap(), 8);
        assert_eq!(unlocked_json["cipherCombo"].as_str().unwrap(), "SIV_GCM");
        assert_eq!(unlocked_json["shorteningThreshold"].as_u64().unwrap(), 220);
        assert_eq!(
            unlocked_json["rawKey"].as_str().unwrap(),
            parsed["rawKey"].as_str().unwrap()
        );
    }

    #[test]
    fn wrong_passphrase_fails() {
        let created = create_vault("right").unwrap();
        let parsed: serde_json::Value = serde_json::from_str(&created).unwrap();
        let result = unlock_vault(
            parsed["masterkeyFile"].as_str().unwrap(),
            parsed["vaultConfigFile"].as_str().unwrap(),
            "wrong",
        );
        assert!(result.is_err());
    }

    #[test]
    fn tampered_vault_config_fails() {
        let created = create_vault("pw").unwrap();
        let parsed: serde_json::Value = serde_json::from_str(&created).unwrap();
        let mut config = parsed["vaultConfigFile"].as_str().unwrap().to_string();
        config.replace_range(20..21, "A");
        let result = unlock_vault(parsed["masterkeyFile"].as_str().unwrap(), &config, "pw");
        assert!(result.is_err());
    }

    #[test]
    fn uuid_format() {
        let uuid = new_uuid();
        assert_eq!(uuid.len(), 36);
        assert_eq!(&uuid[14..15], "4");
    }
}
