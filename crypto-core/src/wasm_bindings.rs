use wasm_bindgen::prelude::*;

use crate::content::ContentCipher;
use crate::kdf::{derive_scrypt, ScryptConfig};
use crate::names::NameCipher;

fn to_js_error(e: crate::error::CryptoError) -> JsError {
    JsError::new(&e.to_string())
}

#[wasm_bindgen]
pub fn derive_scrypt_kek(
    passphrase: &[u8],
    salt: &[u8],
    log_n: u8,
    r: u32,
    p: u32,
) -> Result<Vec<u8>, JsError> {
    let config = ScryptConfig { log_n, r, p };
    derive_scrypt(passphrase, salt, &config)
        .map(|kek| kek.0.to_vec())
        .map_err(to_js_error)
}

#[wasm_bindgen]
pub fn encrypt_name(key: &[u8], plaintext: &[u8]) -> Result<Vec<u8>, JsError> {
    NameCipher::new(key)
        .and_then(|cipher| cipher.encrypt_name(plaintext))
        .map_err(to_js_error)
}

#[wasm_bindgen]
pub fn decrypt_name(key: &[u8], ciphertext: &[u8]) -> Result<Vec<u8>, JsError> {
    NameCipher::new(key)
        .and_then(|cipher| cipher.decrypt_name(ciphertext))
        .map_err(to_js_error)
}

#[wasm_bindgen]
pub fn encrypt_content(key: &[u8], plaintext: &[u8]) -> Result<Vec<u8>, JsError> {
    ContentCipher::new(key)
        .and_then(|cipher| cipher.encrypt(plaintext))
        .map_err(to_js_error)
}

#[wasm_bindgen]
pub fn decrypt_content(key: &[u8], data: &[u8]) -> Result<Vec<u8>, JsError> {
    ContentCipher::new(key)
        .and_then(|cipher| cipher.decrypt(data))
        .map_err(to_js_error)
}
