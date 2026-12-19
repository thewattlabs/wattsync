use wasm_bindgen::prelude::*;

use crate::error::CryptoError;
use crate::filen;
use crate::vault;
use crate::vault::names;
use crate::vault::RAW_KEY_LEN;

fn to_js_error(e: CryptoError) -> JsError {
    JsError::new(&e.to_string())
}

fn to_raw_key(bytes: &[u8]) -> Result<[u8; RAW_KEY_LEN], JsError> {
    bytes
        .try_into()
        .map_err(|_| JsError::new("raw key must be 64 bytes"))
}

fn to_string(bytes: &[u8]) -> Result<String, JsError> {
    String::from_utf8(bytes.to_vec()).map_err(|e| JsError::new(&format!("utf8: {e}")))
}

#[wasm_bindgen]
pub fn create_vault(passphrase: &[u8]) -> Result<Vec<u8>, JsError> {
    let passphrase = to_string(passphrase)?;
    vault::create_vault(&passphrase)
        .map(|s| s.into_bytes())
        .map_err(to_js_error)
}

#[wasm_bindgen]
pub fn unlock_vault(
    masterkey_file: &[u8],
    vault_config_file: &[u8],
    passphrase: &[u8],
) -> Result<Vec<u8>, JsError> {
    let masterkey_file = to_string(masterkey_file)?;
    let vault_config_file = to_string(vault_config_file)?;
    let passphrase = to_string(passphrase)?;
    vault::unlock_vault(&masterkey_file, &vault_config_file, &passphrase)
        .map(|s| s.into_bytes())
        .map_err(to_js_error)
}

#[wasm_bindgen]
pub fn hash_directory_id(raw_key: &[u8], dir_id: &[u8]) -> Result<Vec<u8>, JsError> {
    let raw_key = to_raw_key(raw_key)?;
    let dir_id = to_string(dir_id)?;
    names::hash_directory_id(&raw_key, &dir_id)
        .map(|s| s.into_bytes())
        .map_err(to_js_error)
}

#[wasm_bindgen]
pub fn encrypt_name(
    raw_key: &[u8],
    dir_id: &[u8],
    cleartext_name: &[u8],
) -> Result<Vec<u8>, JsError> {
    let raw_key = to_raw_key(raw_key)?;
    let dir_id = to_string(dir_id)?;
    let cleartext_name = to_string(cleartext_name)?;
    names::encrypt_name(&raw_key, &dir_id, &cleartext_name)
        .map(|s| s.into_bytes())
        .map_err(to_js_error)
}

#[wasm_bindgen]
pub fn decrypt_name(
    raw_key: &[u8],
    dir_id: &[u8],
    ciphertext_name: &[u8],
) -> Result<Vec<u8>, JsError> {
    let raw_key = to_raw_key(raw_key)?;
    let dir_id = to_string(dir_id)?;
    let ciphertext_name = to_string(ciphertext_name)?;
    names::decrypt_name(&raw_key, &dir_id, &ciphertext_name)
        .map(|s| s.into_bytes())
        .map_err(to_js_error)
}

#[wasm_bindgen]
pub fn shorten_name(ciphertext_name: &[u8]) -> Result<Vec<u8>, JsError> {
    let ciphertext_name = to_string(ciphertext_name)?;
    Ok(names::shorten_name(&ciphertext_name).into_bytes())
}

#[wasm_bindgen]
pub fn encrypt_file_content(raw_key: &[u8], plaintext: &[u8]) -> Result<Vec<u8>, JsError> {
    let raw_key = to_raw_key(raw_key)?;
    let (enc_key, _) = vault::split_raw_key(&raw_key);
    vault::file::encrypt_file_content(enc_key, plaintext).map_err(to_js_error)
}

#[wasm_bindgen]
pub fn decrypt_file_content(raw_key: &[u8], ciphertext: &[u8]) -> Result<Vec<u8>, JsError> {
    let raw_key = to_raw_key(raw_key)?;
    let (enc_key, _) = vault::split_raw_key(&raw_key);
    vault::file::decrypt_file_content(enc_key, ciphertext).map_err(to_js_error)
}

#[wasm_bindgen]
pub fn new_file_content_header(raw_key: &[u8]) -> Result<Vec<u8>, JsError> {
    let raw_key = to_raw_key(raw_key)?;
    let (enc_key, _) = vault::split_raw_key(&raw_key);
    vault::file::new_content_header(enc_key).map_err(to_js_error)
}

fn chunk_index(index: f64) -> Result<u64, JsError> {
    if index < 0.0 || index.fract() != 0.0 || index > u64::MAX as f64 {
        return Err(JsError::new("chunk index must be a non-negative integer"));
    }
    Ok(index as u64)
}

#[wasm_bindgen]
pub fn encrypt_file_content_chunk(
    raw_key: &[u8],
    header: &[u8],
    index: f64,
    plaintext: &[u8],
) -> Result<Vec<u8>, JsError> {
    let raw_key = to_raw_key(raw_key)?;
    let index = chunk_index(index)?;
    let (enc_key, _) = vault::split_raw_key(&raw_key);
    vault::file::encrypt_content_chunk(enc_key, header, index, plaintext).map_err(to_js_error)
}

#[wasm_bindgen]
pub fn decrypt_file_content_chunk(
    raw_key: &[u8],
    header: &[u8],
    index: f64,
    chunk: &[u8],
) -> Result<Vec<u8>, JsError> {
    let raw_key = to_raw_key(raw_key)?;
    let index = chunk_index(index)?;
    let (enc_key, _) = vault::split_raw_key(&raw_key);
    vault::file::decrypt_content_chunk(enc_key, header, index, chunk).map_err(to_js_error)
}

#[wasm_bindgen]
pub fn random_bytes(length: usize) -> Vec<u8> {
    vault::random_bytes(length)
}

fn optional(bytes: &[u8]) -> Option<&[u8]> {
    if bytes.is_empty() {
        None
    } else {
        Some(bytes)
    }
}

#[wasm_bindgen]
pub fn filen_derive_auth(
    password: &[u8],
    salt: &[u8],
    auth_version: u32,
) -> Result<Vec<u8>, JsError> {
    let password = to_string(password)?;
    let salt = to_string(salt)?;
    let auth = filen::derive_auth(&password, &salt, auth_version).map_err(to_js_error)?;
    serde_json::to_vec(&auth).map_err(|e| JsError::new(&format!("json: {e}")))
}

#[wasm_bindgen]
pub fn filen_encrypt_metadata(
    plaintext: &[u8],
    key: &[u8],
    version: u32,
    nonce: &[u8],
) -> Result<Vec<u8>, JsError> {
    let plaintext = to_string(plaintext)?;
    let key = to_string(key)?;
    filen::encrypt_metadata(&plaintext, &key, version, optional(nonce))
        .map(|value| value.into_bytes())
        .map_err(to_js_error)
}

#[wasm_bindgen]
pub fn filen_decrypt_metadata(encrypted: &[u8], key: &[u8]) -> Result<Vec<u8>, JsError> {
    let encrypted = to_string(encrypted)?;
    let key = to_string(key)?;
    filen::decrypt_metadata(&encrypted, &key)
        .map(|value| value.into_bytes())
        .map_err(to_js_error)
}

#[wasm_bindgen]
pub fn filen_encrypt_data(
    plaintext: &[u8],
    key: &[u8],
    version: u32,
    nonce: &[u8],
) -> Result<Vec<u8>, JsError> {
    let key = to_string(key)?;
    filen::encrypt_data(plaintext, &key, version, optional(nonce)).map_err(to_js_error)
}

#[wasm_bindgen]
pub fn filen_decrypt_data(ciphertext: &[u8], key: &[u8], version: u32) -> Result<Vec<u8>, JsError> {
    let key = to_string(key)?;
    filen::decrypt_data(ciphertext, &key, version).map_err(to_js_error)
}

#[wasm_bindgen]
pub fn filen_hash_name(
    name: &[u8],
    auth_version: u32,
    hmac_key: &[u8],
) -> Result<Vec<u8>, JsError> {
    let name = to_string(name)?;
    filen::hash_name(&name, auth_version, optional(hmac_key))
        .map(|value| value.into_bytes())
        .map_err(to_js_error)
}

#[wasm_bindgen]
pub fn filen_derive_hmac_key(private_key: &[u8]) -> Result<Vec<u8>, JsError> {
    let private_key = to_string(private_key)?;
    filen::derive_hmac_key(&private_key).map_err(to_js_error)
}

#[wasm_bindgen]
pub fn filen_sha512_hex(data: &[u8]) -> Vec<u8> {
    filen::sha512_hex(data).into_bytes()
}

#[wasm_bindgen]
pub fn filen_blake3_hex(data: &[u8]) -> Vec<u8> {
    filen::blake3_hex(data).into_bytes()
}

#[wasm_bindgen]
pub fn filen_random_bytes(length: usize) -> Vec<u8> {
    filen::random_bytes(length)
}

#[wasm_bindgen]
pub fn filen_random_string(length: usize) -> Vec<u8> {
    filen::random_string(length).into_bytes()
}

#[wasm_bindgen]
pub fn filen_random_hex(length: usize) -> Vec<u8> {
    filen::random_hex(length).into_bytes()
}

#[wasm_bindgen]
pub fn filen_new_uuid() -> Vec<u8> {
    vault::new_uuid().into_bytes()
}

/// Hashes a file while it is uploaded, mirroring the handle-based JNI binding.
#[wasm_bindgen]
pub struct FilenDataHasher {
    inner: filen::DataHasher,
}

#[wasm_bindgen]
impl FilenDataHasher {
    #[wasm_bindgen(constructor)]
    pub fn new() -> FilenDataHasher {
        FilenDataHasher {
            inner: filen::DataHasher::new(),
        }
    }

    pub fn update(&mut self, data: &[u8]) {
        self.inner.update(data);
    }

    /// Returns `sha512hex:blake3hex` and consumes the hasher.
    pub fn finish(self) -> String {
        self.inner.finish()
    }
}

impl Default for FilenDataHasher {
    fn default() -> Self {
        Self::new()
    }
}
