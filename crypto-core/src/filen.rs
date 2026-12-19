use aes_gcm::aead::{Aead, KeyInit};
use aes_gcm::{Aes256Gcm, Nonce};
use argon2::{Algorithm, Argon2, Params as Argon2Params, Version};
use base64::engine::general_purpose::STANDARD as BASE64;
use base64::Engine as _;
use hmac::{Hmac, Mac};
use pbkdf2::pbkdf2_hmac;
use rand::RngCore;
use serde::Serialize;
use sha1::Sha1;
use sha2::{Digest, Sha256, Sha512};

use crate::der::rsa_private_exponent;
use crate::error::CryptoError;
use crate::kdf::derive_subkey;

const NONCE_LEN: usize = 12;
const RANDOM_CHARS: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";

#[derive(Serialize)]
pub struct DerivedAuth {
    #[serde(rename = "encryptionKey")]
    pub encryption_key: String,
    #[serde(rename = "derivedPassword")]
    pub derived_password: String,
}

pub fn derive_auth(
    password: &str,
    salt: &str,
    auth_version: u32,
) -> Result<DerivedAuth, CryptoError> {
    match auth_version {
        2 => {
            let mut derived = [0u8; 64];
            pbkdf2_hmac::<Sha512>(password.as_bytes(), salt.as_bytes(), 200_000, &mut derived);
            let hex = hex::encode(derived);
            let (master_key, password_half) = hex.split_at(64);
            let derived_password = hex::encode(Sha512::digest(password_half.as_bytes()));
            Ok(DerivedAuth {
                encryption_key: master_key.to_string(),
                derived_password,
            })
        }
        3 => {
            let salt = decode_hex(salt)?;
            let params = Argon2Params::new(65_536, 3, 4, Some(64))
                .map_err(|e| CryptoError::Kdf(format!("invalid argon2 params: {e:?}")))?;
            let argon2 = Argon2::new(Algorithm::Argon2id, Version::V0x13, params);
            let mut derived = [0u8; 64];
            argon2
                .hash_password_into(password.as_bytes(), &salt, &mut derived)
                .map_err(|e| CryptoError::Kdf(format!("argon2id failed: {e:?}")))?;
            let hex = hex::encode(derived);
            let (encryption_key, derived_password) = hex.split_at(64);
            Ok(DerivedAuth {
                encryption_key: encryption_key.to_string(),
                derived_password: derived_password.to_string(),
            })
        }
        1 => Err(CryptoError::InvalidInput(
            "filen auth version 1 is legacy and is not supported".into(),
        )),
        other => Err(CryptoError::InvalidInput(format!(
            "unsupported filen auth version {other}"
        ))),
    }
}

pub fn encrypt_metadata(
    plaintext: &str,
    key: &str,
    version: u32,
    nonce: Option<&[u8]>,
) -> Result<String, CryptoError> {
    match version {
        2 => {
            let nonce = match nonce {
                Some(value) => value.to_vec(),
                None => random_string(NONCE_LEN).into_bytes(),
            };
            let nonce: [u8; NONCE_LEN] = nonce.try_into().map_err(|_| {
                CryptoError::InvalidInput("metadata v2 nonce must be 12 bytes".into())
            })?;
            let nonce_string = String::from_utf8(nonce.to_vec())
                .map_err(|_| CryptoError::InvalidInput("metadata v2 nonce must be UTF-8".into()))?;
            if !nonce_string.is_ascii() {
                return Err(CryptoError::InvalidInput(
                    "metadata v2 nonce must be ASCII".into(),
                ));
            }
            let mut derived = [0u8; 32];
            pbkdf2_hmac::<Sha512>(key.as_bytes(), key.as_bytes(), 1, &mut derived);
            let encrypted = gcm_encrypt(&derived, &nonce, plaintext.as_bytes())?;
            Ok(format!("002{nonce_string}{}", BASE64.encode(encrypted)))
        }
        3 => {
            let key = decode_hex_key(key)?;
            let nonce = nonce
                .map(|value| value.to_vec())
                .unwrap_or_else(|| random_bytes(NONCE_LEN));
            let nonce: [u8; NONCE_LEN] = nonce.try_into().map_err(|_| {
                CryptoError::InvalidInput("metadata v3 nonce must be 12 bytes".into())
            })?;
            let encrypted = gcm_encrypt(&key, &nonce, plaintext.as_bytes())?;
            Ok(format!(
                "003{}{}",
                hex::encode(nonce),
                BASE64.encode(encrypted)
            ))
        }
        1 => Err(CryptoError::InvalidInput(
            "filen metadata version 1 is legacy and is not supported".into(),
        )),
        other => Err(CryptoError::InvalidInput(format!(
            "unsupported filen metadata version {other}"
        ))),
    }
}

pub fn decrypt_metadata(encrypted: &str, key: &str) -> Result<String, CryptoError> {
    if encrypted.starts_with("U2FsdGVk") {
        return Err(CryptoError::InvalidInput(
            "filen metadata version 1 is legacy and is not supported".into(),
        ));
    }
    if !encrypted.is_ascii() {
        return Err(CryptoError::InvalidCiphertext(
            "encrypted metadata must be ASCII".into(),
        ));
    }
    match encrypted.get(..3) {
        Some("002") => {
            if encrypted.len() < 15 + 24 {
                return Err(CryptoError::InvalidCiphertext(
                    "metadata v2 value is too short".into(),
                ));
            }
            let nonce = &encrypted.as_bytes()[3..15];
            let ciphertext = BASE64
                .decode(&encrypted.as_bytes()[15..])
                .map_err(|e| CryptoError::InvalidCiphertext(format!("metadata base64: {e}")))?;
            let mut derived = [0u8; 32];
            pbkdf2_hmac::<Sha512>(key.as_bytes(), key.as_bytes(), 1, &mut derived);
            let plaintext = gcm_decrypt(&derived, nonce, &ciphertext)?;
            String::from_utf8(plaintext)
                .map_err(|e| CryptoError::Decryption(format!("metadata UTF-8: {e}")))
        }
        Some("003") => {
            if encrypted.len() < 27 + 24 {
                return Err(CryptoError::InvalidCiphertext(
                    "metadata v3 value is too short".into(),
                ));
            }
            let key = decode_hex_key(key)?;
            let nonce = decode_hex(&encrypted[3..27])?;
            let ciphertext = BASE64
                .decode(&encrypted.as_bytes()[27..])
                .map_err(|e| CryptoError::InvalidCiphertext(format!("metadata base64: {e}")))?;
            let plaintext = gcm_decrypt(&key, &nonce, &ciphertext)?;
            String::from_utf8(plaintext)
                .map_err(|e| CryptoError::Decryption(format!("metadata UTF-8: {e}")))
        }
        _ => Err(CryptoError::InvalidInput(
            "unknown filen metadata encryption version".into(),
        )),
    }
}

pub fn encrypt_data(
    plaintext: &[u8],
    key: &str,
    version: u32,
    nonce: Option<&[u8]>,
) -> Result<Vec<u8>, CryptoError> {
    let key = data_key(key, version)?;
    let nonce = nonce
        .map(|value| value.to_vec())
        .unwrap_or_else(|| random_bytes(NONCE_LEN));
    if nonce.len() != NONCE_LEN {
        return Err(CryptoError::InvalidInput(
            "file data nonce must be 12 bytes".into(),
        ));
    }
    let encrypted = gcm_encrypt(&key, &nonce, plaintext)?;
    let mut out = Vec::with_capacity(NONCE_LEN + encrypted.len());
    out.extend_from_slice(&nonce);
    out.extend_from_slice(&encrypted);
    Ok(out)
}

pub fn decrypt_data(ciphertext: &[u8], key: &str, version: u32) -> Result<Vec<u8>, CryptoError> {
    let key = data_key(key, version)?;
    if ciphertext.len() < NONCE_LEN + 16 {
        return Err(CryptoError::InvalidCiphertext(
            "encrypted file chunk is too short".into(),
        ));
    }
    gcm_decrypt(&key, &ciphertext[..NONCE_LEN], &ciphertext[NONCE_LEN..])
}

pub fn hash_name(
    name: &str,
    auth_version: u32,
    hmac_key: Option<&[u8]>,
) -> Result<String, CryptoError> {
    let normalized = name.to_lowercase();
    match auth_version {
        1 | 2 => {
            let inner = hex::encode(Sha512::digest(normalized.as_bytes()));
            Ok(hex::encode(Sha1::digest(inner.as_bytes())))
        }
        3 => {
            let key = hmac_key.ok_or_else(|| {
                CryptoError::InvalidInput("filen auth v3 requires an HMAC key".into())
            })?;
            let mut mac = <Hmac<Sha256> as Mac>::new_from_slice(key)
                .map_err(|e| CryptoError::Kdf(format!("hmac key: {e}")))?;
            mac.update(normalized.as_bytes());
            Ok(hex::encode(mac.finalize().into_bytes()))
        }
        other => Err(CryptoError::InvalidInput(format!(
            "unsupported filen auth version {other}"
        ))),
    }
}

pub fn derive_hmac_key(private_key_base64: &str) -> Result<Vec<u8>, CryptoError> {
    let der = BASE64
        .decode(private_key_base64.trim())
        .map_err(|e| CryptoError::InvalidInput(format!("private key base64: {e}")))?;
    let exponent = rsa_private_exponent(&der)
        .map_err(|e| CryptoError::InvalidInput(format!("private key DER: {e}")))?;
    derive_subkey(&exponent, &[], b"hmac-sha256-key", 32)
}

pub fn sha512_hex(data: &[u8]) -> String {
    hex::encode(Sha512::digest(data))
}

pub fn blake3_hex(data: &[u8]) -> String {
    blake3::hash(data).to_hex().to_string()
}

/// Hashes a file while it is being uploaded, so the metadata digests are the same as the ones the
/// buffered writer produced without holding the whole file.
pub struct DataHasher {
    sha512: Sha512,
    blake3: blake3::Hasher,
}

impl Default for DataHasher {
    fn default() -> Self {
        Self::new()
    }
}

impl DataHasher {
    pub fn new() -> Self {
        Self {
            sha512: Sha512::new(),
            blake3: blake3::Hasher::new(),
        }
    }

    pub fn update(&mut self, data: &[u8]) {
        self.sha512.update(data);
        self.blake3.update(data);
    }

    /// Returns the digests as `sha512hex:blake3hex`.
    pub fn finish(self) -> String {
        format!(
            "{}:{}",
            hex::encode(self.sha512.finalize()),
            self.blake3.finalize().to_hex()
        )
    }
}

pub fn random_bytes(length: usize) -> Vec<u8> {
    let mut out = vec![0u8; length];
    rand::rngs::OsRng.fill_bytes(&mut out);
    out
}

pub fn random_string(length: usize) -> String {
    random_bytes(length)
        .iter()
        .map(|byte| RANDOM_CHARS[*byte as usize % RANDOM_CHARS.len()] as char)
        .collect()
}

pub fn random_hex(length: usize) -> String {
    hex::encode(random_bytes(length))
}

fn data_key(key: &str, version: u32) -> Result<Vec<u8>, CryptoError> {
    match version {
        2 if key.len() == 32 => Ok(key.as_bytes().to_vec()),
        2 => Err(CryptoError::InvalidKeyLength {
            expected: 32,
            actual: key.len(),
        }),
        3 => decode_hex_key(key),
        1 => Err(CryptoError::InvalidInput(
            "filen file encryption version 1 is legacy and is not supported".into(),
        )),
        other => Err(CryptoError::InvalidInput(format!(
            "unsupported filen file encryption version {other}"
        ))),
    }
}

fn decode_hex_key(key: &str) -> Result<Vec<u8>, CryptoError> {
    if key.len() != 64 {
        return Err(CryptoError::InvalidKeyLength {
            expected: 64,
            actual: key.len(),
        });
    }
    let decoded = decode_hex(key)?;
    if decoded.len() != 32 {
        return Err(CryptoError::InvalidKeyLength {
            expected: 32,
            actual: decoded.len(),
        });
    }
    Ok(decoded)
}

fn decode_hex(value: &str) -> Result<Vec<u8>, CryptoError> {
    hex::decode(value).map_err(|e| CryptoError::InvalidInput(format!("hex: {e}")))
}

fn gcm_encrypt(key: &[u8], nonce: &[u8], plaintext: &[u8]) -> Result<Vec<u8>, CryptoError> {
    if nonce.len() != NONCE_LEN {
        return Err(CryptoError::InvalidInput(
            "AES-GCM nonce must be 12 bytes".into(),
        ));
    }
    let cipher =
        Aes256Gcm::new_from_slice(key).map_err(|e| CryptoError::Kdf(format!("gcm key: {e}")))?;
    cipher
        .encrypt(Nonce::from_slice(nonce), plaintext)
        .map_err(|e| CryptoError::Encryption(e.to_string()))
}

fn gcm_decrypt(key: &[u8], nonce: &[u8], ciphertext: &[u8]) -> Result<Vec<u8>, CryptoError> {
    if nonce.len() != NONCE_LEN {
        return Err(CryptoError::InvalidCiphertext(
            "AES-GCM nonce must be 12 bytes".into(),
        ));
    }
    let cipher =
        Aes256Gcm::new_from_slice(key).map_err(|e| CryptoError::Kdf(format!("gcm key: {e}")))?;
    cipher
        .decrypt(Nonce::from_slice(nonce), ciphertext)
        .map_err(|e| CryptoError::Decryption(e.to_string()))
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::Value;

    fn vectors() -> Value {
        serde_json::from_str(include_str!("../tests/vectors/filen-official.json")).unwrap()
    }

    fn text<'a>(value: &'a Value, section: &str, field: &str) -> &'a str {
        value[section][field].as_str().unwrap()
    }

    #[test]
    fn auth_matches_official_go_sdk() {
        let vectors = vectors();
        let password = vectors["password"].as_str().unwrap();
        let auth2 = derive_auth(password, text(&vectors, "auth2", "salt"), 2).unwrap();
        assert_eq!(
            auth2.encryption_key,
            text(&vectors, "auth2", "encryptionKey")
        );
        assert_eq!(
            auth2.derived_password,
            text(&vectors, "auth2", "derivedPassword")
        );

        let auth3 = derive_auth(password, text(&vectors, "auth3", "salt"), 3).unwrap();
        assert_eq!(
            auth3.encryption_key,
            text(&vectors, "auth3", "encryptionKey")
        );
        assert_eq!(
            auth3.derived_password,
            text(&vectors, "auth3", "derivedPassword")
        );
        assert!(derive_auth(password, "salt", 1).is_err());
    }

    #[test]
    fn metadata_matches_official_go_sdk() {
        let vectors = vectors();
        let plaintext = text(&vectors, "metadata", "plaintext");
        let v2 = text(&vectors, "metadata", "v2");
        let v2_key = text(&vectors, "metadata", "v2Key");
        assert_eq!(decrypt_metadata(v2, v2_key).unwrap(), plaintext);
        assert_eq!(
            encrypt_metadata(
                plaintext,
                v2_key,
                2,
                Some(text(&vectors, "metadata", "v2Nonce").as_bytes()),
            )
            .unwrap(),
            v2
        );

        let v3 = text(&vectors, "metadata", "v3");
        let v3_key = text(&vectors, "metadata", "v3Key");
        assert_eq!(decrypt_metadata(v3, v3_key).unwrap(), plaintext);
        let nonce = decode_hex(text(&vectors, "metadata", "v3NonceHex")).unwrap();
        assert_eq!(
            encrypt_metadata(plaintext, v3_key, 3, Some(&nonce)).unwrap(),
            v3
        );
        assert!(decrypt_metadata(v3, v2_key).is_err());
        assert!(decrypt_metadata("U2FsdGVkX1+legacy", v2_key).is_err());
    }

    #[test]
    fn data_and_hashes_match_official_go_sdk() {
        let vectors = vectors();
        let plaintext = BASE64
            .decode(text(&vectors, "data", "plaintextBase64"))
            .unwrap();
        for version in [2, 3] {
            let prefix = format!("v{version}");
            let key = text(&vectors, "data", &format!("{prefix}Key"));
            let encrypted = BASE64
                .decode(text(&vectors, "data", &format!("{prefix}Base64")))
                .unwrap();
            assert_eq!(decrypt_data(&encrypted, key, version).unwrap(), plaintext);
            let nonce = if version == 2 {
                text(&vectors, "data", "v2Nonce").as_bytes().to_vec()
            } else {
                decode_hex(text(&vectors, "data", "v3NonceHex")).unwrap()
            };
            assert_eq!(
                encrypt_data(&plaintext, key, version, Some(&nonce)).unwrap(),
                encrypted
            );
        }
        assert_eq!(sha512_hex(&plaintext), text(&vectors, "data", "sha512"));
        assert_eq!(blake3_hex(&plaintext), text(&vectors, "data", "blake3"));
    }

    #[test]
    fn name_hashes_match_official_go_sdk() {
        let vectors = vectors();
        let input = text(&vectors, "names", "input");
        assert_eq!(
            hash_name(input, 2, None).unwrap(),
            text(&vectors, "names", "v2")
        );
        let key = decode_hex(text(&vectors, "names", "v3KeyHex")).unwrap();
        assert_eq!(
            hash_name(input, 3, Some(&key)).unwrap(),
            text(&vectors, "names", "v3")
        );
    }

    // Synthetic PKCS#8 fixture: a structurally valid PrivateKeyInfo whose RSA private exponent is
    // the byte sequence 0x01..0x20. No real private key is stored in this repository; the expected
    // HKDF-SHA256(salt = empty, info = "hmac-sha256-key", L = 32) output over those bytes was
    // computed independently in Python.
    #[test]
    fn data_hasher_matches_the_one_shot_digests() {
        let data: Vec<u8> = (0..70_000u32).map(|i| (i % 251) as u8).collect();

        let mut hasher = DataHasher::new();
        for chunk in data.chunks(1000) {
            hasher.update(chunk);
        }
        let finished = hasher.finish();

        assert_eq!(
            finished,
            format!("{}:{}", sha512_hex(&data), blake3_hex(&data))
        );
    }

    #[test]
    fn an_empty_data_hasher_matches_the_empty_digests() {
        assert_eq!(
            DataHasher::new().finish(),
            format!("{}:{}", sha512_hex(b""), blake3_hex(b""))
        );
    }

    const FAKE_PRIVATE_EXPONENT: [u8; 32] = [
        0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0a, 0x0b, 0x0c, 0x0d, 0x0e, 0x0f,
        0x10, 0x11, 0x12, 0x13, 0x14, 0x15, 0x16, 0x17, 0x18, 0x19, 0x1a, 0x1b, 0x1c, 0x1d, 0x1e,
        0x1f, 0x20,
    ];
    const EXPECTED_HMAC_KEY_HEX: &str =
        "221e2a93b269ab4e06142ca3da624004fb4afcb6d3faa9feb3ae67c1a8e937d6";

    fn der_integer(value: &[u8]) -> Vec<u8> {
        let mut out = vec![0x02, value.len() as u8];
        out.extend_from_slice(value);
        out
    }

    fn der_sequence(body: &[u8]) -> Vec<u8> {
        let mut out = vec![0x30, body.len() as u8];
        out.extend_from_slice(body);
        out
    }

    fn synthetic_pkcs1(exponent: &[u8]) -> Vec<u8> {
        let mut body = der_integer(&[0x00]);
        body.extend(der_integer(&[0x00, 0xc0, 0xff, 0xee]));
        body.extend(der_integer(&[0x01, 0x00, 0x01]));
        body.extend(der_integer(exponent));
        der_sequence(&body)
    }

    fn synthetic_pkcs8(exponent: &[u8]) -> Vec<u8> {
        let private_key = synthetic_pkcs1(exponent);
        let mut info = der_integer(&[0x00]);
        info.extend(der_sequence(&[
            0x06, 0x09, 0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x01, 0x01, 0x01,
        ]));
        info.push(0x04);
        info.push(private_key.len() as u8);
        info.extend(private_key);
        der_sequence(&info)
    }

    #[test]
    fn hmac_key_derivation_reads_pkcs8_and_matches_hkdf() {
        let der = synthetic_pkcs8(&FAKE_PRIVATE_EXPONENT);
        let derived = derive_hmac_key(&BASE64.encode(&der)).unwrap();
        assert_eq!(hex::encode(&derived), EXPECTED_HMAC_KEY_HEX);
        assert_eq!(derived.len(), 32);
    }

    #[test]
    fn hmac_key_derivation_accepts_pkcs1() {
        let der = synthetic_pkcs1(&FAKE_PRIVATE_EXPONENT);
        let derived = derive_hmac_key(&BASE64.encode(&der)).unwrap();
        assert_eq!(hex::encode(&derived), EXPECTED_HMAC_KEY_HEX);
    }

    #[test]
    fn hmac_key_derivation_rejects_malformed_keys() {
        assert!(derive_hmac_key("not base64!!").is_err());
        assert!(derive_hmac_key(&BASE64.encode(b"not a key")).is_err());
    }

    #[test]
    fn random_values_have_the_required_formats() {
        assert_eq!(random_string(32).len(), 32);
        assert_eq!(random_hex(32).len(), 64);
        assert_eq!(random_bytes(12).len(), 12);
    }

    #[test]
    fn tampering_and_legacy_versions_are_refused() {
        let key = "0123456789abcdef0123456789abcdef";
        let mut encrypted = encrypt_data(b"secret", key, 2, None).unwrap();
        let last = encrypted.len() - 1;
        encrypted[last] ^= 1;
        assert!(decrypt_data(&encrypted, key, 2).is_err());
        assert!(decrypt_data(&[0u8; 27], key, 2).is_err());
        assert!(encrypt_data(b"secret", key, 1, None).is_err());
        assert!(encrypt_metadata("secret", key, 1, None).is_err());
    }
}
