use wasm_bindgen::prelude::*;

use crate::error::CryptoError;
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
pub fn encrypt_name(raw_key: &[u8], dir_id: &[u8], cleartext_name: &[u8]) -> Result<Vec<u8>, JsError> {
    let raw_key = to_raw_key(raw_key)?;
    let dir_id = to_string(dir_id)?;
    let cleartext_name = to_string(cleartext_name)?;
    names::encrypt_name(&raw_key, &dir_id, &cleartext_name)
        .map(|s| s.into_bytes())
        .map_err(to_js_error)
}

#[wasm_bindgen]
pub fn decrypt_name(raw_key: &[u8], dir_id: &[u8], ciphertext_name: &[u8]) -> Result<Vec<u8>, JsError> {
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
pub fn random_bytes(length: usize) -> Vec<u8> {
    vault::random_bytes(length)
}
