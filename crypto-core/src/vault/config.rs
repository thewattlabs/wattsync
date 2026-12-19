use data_encoding::BASE64URL_NOPAD;
use serde::{Deserialize, Serialize};

use crate::error::CryptoError;
use crate::vault::{constant_time_eq, hmac_sha256, RAW_KEY_LEN};

pub const KEY_ID: &str = "masterkeyfile:masterkey.cryptomator";
pub const CIPHER_COMBO: &str = "SIV_GCM";
pub const SHORTENING_THRESHOLD: u32 = 220;
pub const VAULT_FORMAT: u32 = 8;

#[derive(Serialize)]
struct Header<'a> {
    alg: &'a str,
    typ: &'a str,
    kid: &'a str,
}

#[derive(Serialize, Deserialize)]
struct Claims {
    format: u32,
    #[serde(rename = "cipherCombo")]
    cipher_combo: String,
    #[serde(rename = "shorteningThreshold")]
    shortening_threshold: u32,
    jti: String,
}

pub struct VerifiedConfig {
    pub format: u32,
    pub cipher_combo: String,
    pub shortening_threshold: u32,
    pub vault_id: String,
}

pub fn create_vault_config(
    raw_key: &[u8; RAW_KEY_LEN],
    vault_id: &str,
) -> Result<String, CryptoError> {
    let header = Header {
        alg: "HS256",
        typ: "JWT",
        kid: KEY_ID,
    };
    let claims = Claims {
        format: VAULT_FORMAT,
        cipher_combo: CIPHER_COMBO.to_string(),
        shortening_threshold: SHORTENING_THRESHOLD,
        jti: vault_id.to_string(),
    };
    let header_json = serde_json::to_string(&header)
        .map_err(|e| CryptoError::InvalidInput(format!("json: {e}")))?;
    let claims_json = serde_json::to_string(&claims)
        .map_err(|e| CryptoError::InvalidInput(format!("json: {e}")))?;
    let signing_input = format!(
        "{}.{}",
        BASE64URL_NOPAD.encode(header_json.as_bytes()),
        BASE64URL_NOPAD.encode(claims_json.as_bytes())
    );
    let signature = hmac_sha256(raw_key, signing_input.as_bytes())?;
    Ok(format!(
        "{}.{}",
        signing_input,
        BASE64URL_NOPAD.encode(&signature)
    ))
}

pub fn verify_vault_config(
    token: &str,
    raw_key: &[u8; RAW_KEY_LEN],
) -> Result<VerifiedConfig, CryptoError> {
    let parts: Vec<&str> = token.split('.').collect();
    if parts.len() != 3 {
        return Err(CryptoError::InvalidInput(
            "malformed vault config token".into(),
        ));
    }
    let header_json = BASE64URL_NOPAD
        .decode(parts[0].as_bytes())
        .map_err(|e| CryptoError::InvalidInput(format!("header: {e}")))?;
    let header: serde_json::Value = serde_json::from_slice(&header_json)
        .map_err(|e| CryptoError::InvalidInput(format!("header json: {e}")))?;
    if header["alg"].as_str() != Some("HS256") {
        return Err(CryptoError::InvalidInput("unsupported jwt alg".into()));
    }
    if header["kid"].as_str() != Some(KEY_ID) {
        return Err(CryptoError::InvalidInput("unsupported key id".into()));
    }
    let signing_input = format!("{}.{}", parts[0], parts[1]);
    let expected_signature = hmac_sha256(raw_key, signing_input.as_bytes())?;
    let actual_signature = BASE64URL_NOPAD
        .decode(parts[2].as_bytes())
        .map_err(|e| CryptoError::InvalidInput(format!("signature: {e}")))?;
    if !constant_time_eq(&expected_signature, &actual_signature) {
        return Err(CryptoError::Decryption(
            "vault config signature mismatch".into(),
        ));
    }
    let claims_json = BASE64URL_NOPAD
        .decode(parts[1].as_bytes())
        .map_err(|e| CryptoError::InvalidInput(format!("claims: {e}")))?;
    let claims: Claims = serde_json::from_slice(&claims_json)
        .map_err(|e| CryptoError::InvalidInput(format!("claims json: {e}")))?;
    Ok(VerifiedConfig {
        format: claims.format,
        cipher_combo: claims.cipher_combo,
        shortening_threshold: claims.shortening_threshold,
        vault_id: claims.jti,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::vault::random_raw_key;

    #[test]
    fn roundtrip() {
        let raw_key = random_raw_key();
        let token = create_vault_config(&raw_key, "test-vault-id").unwrap();
        let verified = verify_vault_config(&token, &raw_key).unwrap();
        assert_eq!(verified.format, 8);
        assert_eq!(verified.cipher_combo, "SIV_GCM");
        assert_eq!(verified.shortening_threshold, 220);
        assert_eq!(verified.vault_id, "test-vault-id");
    }

    #[test]
    fn wrong_key_fails_verification() {
        let raw_key = random_raw_key();
        let other_key = random_raw_key();
        let token = create_vault_config(&raw_key, "id").unwrap();
        assert!(verify_vault_config(&token, &other_key).is_err());
    }

    #[test]
    fn token_has_three_base64url_parts() {
        let raw_key = random_raw_key();
        let token = create_vault_config(&raw_key, "id").unwrap();
        let parts: Vec<&str> = token.split('.').collect();
        assert_eq!(parts.len(), 3);
        assert!(parts
            .iter()
            .all(|p| !p.contains('=') && !p.contains('+') && !p.contains('/')));
    }
}
