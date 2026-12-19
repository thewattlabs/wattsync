use data_encoding::BASE64;
use rand::RngCore;
use serde::{Deserialize, Serialize};

use crate::error::CryptoError;
use crate::kdf::{derive_scrypt, ScryptConfig};
use crate::keywrap::{unwrap_key, wrap_key};
use crate::vault::{constant_time_eq, hmac_sha256, RAW_KEY_LEN};

pub const MASTERKEY_FILE_VERSION: u32 = 999;
pub const SCRYPT_LOG_N: u8 = 15;
pub const SCRYPT_R: u32 = 8;
const SALT_LEN: usize = 8;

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
    rand::rngs::OsRng.fill_bytes(&mut salt);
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
    if !file.scrypt_cost_param.is_power_of_two() || file.scrypt_cost_param < 2 {
        return Err(CryptoError::Kdf("invalid scryptCostParam".into()));
    }
    let salt = decode_base64("scryptSalt", &file.scrypt_salt)?;
    let config = ScryptConfig {
        log_n: file.scrypt_cost_param.trailing_zeros() as u8,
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
