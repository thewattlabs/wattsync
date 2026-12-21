use crate::random::fill_os_random;
use data_encoding::BASE64;
use serde::{Deserialize, Serialize};

use crate::error::CryptoError;
use crate::kdf::{derive_scrypt, ScryptConfig};
use crate::keywrap::{unwrap_key, wrap_key};
use crate::vault::{constant_time_eq, hmac_sha256, RAW_KEY_LEN};

pub const MASTERKEY_FILE_VERSION: u32 = 999;
pub const SCRYPT_LOG_N: u8 = 15;
pub const SCRYPT_R: u32 = 8;
const SALT_LEN: usize = 8;

/// Bounds for KDF parameters read from a masterkey file. The file arrives from remote storage and
/// is therefore untrusted: unbounded cost parameters would let a hostile vault exhaust memory
/// (`128 * r * N` bytes) before the passphrase is even checked.
const MIN_SCRYPT_LOG_N: u32 = 12;
const MAX_SCRYPT_LOG_N: u32 = 20;
const MAX_SCRYPT_R: u32 = 16;
const MAX_SCRYPT_MEMORY_BYTES: u64 = 512 * 1024 * 1024;

#[derive(Serialize, Deserialize)]
pub struct MasterkeyFile {
    pub version: u32,
    #[serde(rename = "scryptSalt")]
    pub scrypt_salt: String,
    #[serde(rename = "scryptCostParam")]
    pub scrypt_cost_param: u32,
    #[serde(rename = "scryptBlockSize")]
    pub scrypt_block_size: u32,
    #[serde(rename = "primaryMasterKey")]
    pub primary_master_key: String,
    #[serde(rename = "hmacMasterKey")]
    pub hmac_master_key: String,
    #[serde(rename = "versionMac")]
    pub version_mac: String,
}

fn decode_base64(field: &str, value: &str) -> Result<Vec<u8>, CryptoError> {
    BASE64
        .decode(value.as_bytes())
        .map_err(|e| CryptoError::InvalidInput(format!("{field}: {e}")))
}

pub fn create_masterkey_file(
    passphrase: &str,
    raw_key: &[u8; RAW_KEY_LEN],
) -> Result<String, CryptoError> {
    let (enc_key, mac_key) = crate::vault::split_raw_key(raw_key);
    let mut salt = [0u8; SALT_LEN];
    fill_os_random(&mut salt);
    let config = ScryptConfig {
        log_n: SCRYPT_LOG_N,
        r: SCRYPT_R,
        p: 1,
    };
    let kek = derive_scrypt(passphrase.as_bytes(), &salt, &config)?;
    let wrapped_enc = wrap_key(&kek, enc_key)?;
    let wrapped_mac = wrap_key(&kek, mac_key)?;
    let version_mac = hmac_sha256(mac_key, &MASTERKEY_FILE_VERSION.to_be_bytes())?;
    let file = MasterkeyFile {
        version: MASTERKEY_FILE_VERSION,
        scrypt_salt: BASE64.encode(&salt),
        scrypt_cost_param: 1u32 << SCRYPT_LOG_N,
        scrypt_block_size: SCRYPT_R,
        primary_master_key: BASE64.encode(&wrapped_enc),
        hmac_master_key: BASE64.encode(&wrapped_mac),
        version_mac: BASE64.encode(&version_mac),
    };
    serde_json::to_string(&file).map_err(|e| CryptoError::InvalidInput(format!("json: {e}")))
}

pub fn unlock_masterkey_file(
    json: &str,
    passphrase: &str,
) -> Result<[u8; RAW_KEY_LEN], CryptoError> {
    let file: MasterkeyFile = serde_json::from_str(json)
        .map_err(|e| CryptoError::InvalidInput(format!("masterkey json: {e}")))?;
    if !file.scrypt_cost_param.is_power_of_two() {
        return Err(CryptoError::Kdf(
            "invalid scryptCostParam: must be a power of two".into(),
        ));
    }
    let log_n = file.scrypt_cost_param.trailing_zeros();
    if !(MIN_SCRYPT_LOG_N..=MAX_SCRYPT_LOG_N).contains(&log_n) {
        return Err(CryptoError::Kdf(format!(
            "refusing scryptCostParam of 2^{log_n}: supported range is 2^{MIN_SCRYPT_LOG_N}..2^{MAX_SCRYPT_LOG_N}"
        )));
    }
    if file.scrypt_block_size == 0 || file.scrypt_block_size > MAX_SCRYPT_R {
        return Err(CryptoError::Kdf(format!(
            "refusing scryptBlockSize {}: supported range is 1..{MAX_SCRYPT_R}",
            file.scrypt_block_size
        )));
    }
    let memory_bytes = 128u64 * file.scrypt_block_size as u64 * file.scrypt_cost_param as u64;
    if memory_bytes > MAX_SCRYPT_MEMORY_BYTES {
        return Err(CryptoError::Kdf(format!(
            "refusing scrypt parameters that would need {memory_bytes} bytes of memory"
        )));
    }
    let salt = decode_base64("scryptSalt", &file.scrypt_salt)?;
    let config = ScryptConfig {
        log_n: log_n as u8,
        r: file.scrypt_block_size,
        p: 1,
    };
    let kek = derive_scrypt(passphrase.as_bytes(), &salt, &config)?;
    let wrapped_enc = decode_base64("primaryMasterKey", &file.primary_master_key)?;
    let wrapped_mac = decode_base64("hmacMasterKey", &file.hmac_master_key)?;
    let enc_key = unwrap_key(&kek, &wrapped_enc)
        .map_err(|_| CryptoError::Decryption("invalid passphrase".into()))?;
    let mac_key = unwrap_key(&kek, &wrapped_mac)
        .map_err(|_| CryptoError::Decryption("invalid passphrase".into()))?;
    if enc_key.len() != 32 || mac_key.len() != 32 {
        return Err(CryptoError::Decryption("invalid masterkey length".into()));
    }
    let expected_mac = hmac_sha256(&mac_key, &file.version.to_be_bytes())?;
    let actual_mac = decode_base64("versionMac", &file.version_mac)?;
    if !constant_time_eq(&expected_mac, &actual_mac) {
        return Err(CryptoError::Decryption("versionMac mismatch".into()));
    }
    let mut raw_key = [0u8; RAW_KEY_LEN];
    raw_key[0..32].copy_from_slice(&enc_key);
    raw_key[32..64].copy_from_slice(&mac_key);
    Ok(raw_key)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::vault::random_raw_key;

    #[test]
    fn roundtrip() {
        let raw_key = random_raw_key();
        let json = create_masterkey_file("passphrase", &raw_key).unwrap();
        let unlocked = unlock_masterkey_file(&json, "passphrase").unwrap();
        assert_eq!(unlocked, raw_key);
    }

    #[test]
    fn wrong_passphrase_fails() {
        let raw_key = random_raw_key();
        let json = create_masterkey_file("right", &raw_key).unwrap();
        assert!(unlock_masterkey_file(&json, "wrong").is_err());
    }

    #[test]
    fn hostile_scrypt_parameters_are_refused() {
        let raw_key = random_raw_key();
        let json = create_masterkey_file("pw", &raw_key).unwrap();
        let parsed: serde_json::Value = serde_json::from_str(&json).unwrap();

        let mut huge_cost = parsed.clone();
        huge_cost["scryptCostParam"] = serde_json::json!(u32::MAX / 2 + 1);
        assert!(unlock_masterkey_file(&huge_cost.to_string(), "pw").is_err());

        let mut huge_block = parsed.clone();
        huge_block["scryptBlockSize"] = serde_json::json!(4_000_000_000u32);
        assert!(unlock_masterkey_file(&huge_block.to_string(), "pw").is_err());

        let mut tiny_cost = parsed;
        tiny_cost["scryptCostParam"] = serde_json::json!(2);
        assert!(unlock_masterkey_file(&tiny_cost.to_string(), "pw").is_err());
    }

    #[test]
    fn json_field_names() {
        let raw_key = random_raw_key();
        let json = create_masterkey_file("pw", &raw_key).unwrap();
        let parsed: serde_json::Value = serde_json::from_str(&json).unwrap();
        for field in [
            "version",
            "scryptSalt",
            "scryptCostParam",
            "scryptBlockSize",
            "primaryMasterKey",
            "hmacMasterKey",
            "versionMac",
        ] {
            assert!(parsed.get(field).is_some(), "missing field {field}");
        }
        assert_eq!(parsed["version"].as_u64().unwrap(), 999);
        assert_eq!(parsed["scryptCostParam"].as_u64().unwrap(), 32768);
        assert_eq!(parsed["scryptBlockSize"].as_u64().unwrap(), 8);
    }
}
