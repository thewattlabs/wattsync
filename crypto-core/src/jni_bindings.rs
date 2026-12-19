use jni::objects::{JByteArray, JClass};
use jni::sys::{jbyteArray, jint};
use jni::JNIEnv;

use crate::filen;
use crate::mega;
use crate::vault;
use crate::vault::names;
use crate::vault::RAW_KEY_LEN;

fn to_jbyte_array(env: &mut JNIEnv, bytes: &[u8]) -> jbyteArray {
    match env.byte_array_from_slice(bytes) {
        Ok(array) => array.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

fn get_bytes(env: &mut JNIEnv, array: &JByteArray) -> Result<Vec<u8>, ()> {
    match env.convert_byte_array(array) {
        Ok(bytes) => Ok(bytes),
        Err(e) => {
            eprintln!("JNI get_bytes failed: {:?}", e);
            Err(())
        }
    }
}

fn missing_argument(env: &mut JNIEnv) -> jbyteArray {
    eprintln!("JNI missing_argument called");
    let _ = env.throw_new("java/lang/IllegalArgumentException", "invalid JNI argument");
    std::ptr::null_mut()
}

fn get_string(env: &mut JNIEnv, array: &JByteArray) -> Result<String, ()> {
    let bytes = get_bytes(env, array)?;
    String::from_utf8(bytes).map_err(|e| {
        eprintln!("JNI get_string UTF-8 failed: {:?}", e);
        ()
    })
}

fn get_raw_key(env: &mut JNIEnv, array: &JByteArray) -> Result<[u8; RAW_KEY_LEN], ()> {
    let bytes = get_bytes(env, array)?;
    bytes.try_into().map_err(|_| ())
}

fn respond(env: &mut JNIEnv, result: Result<Vec<u8>, crate::error::CryptoError>) -> jbyteArray {
    match result {
        Ok(bytes) => to_jbyte_array(env, &bytes),
        Err(e) => fail(env, e),
    }
}

fn respond_string(
    env: &mut JNIEnv,
    result: Result<String, crate::error::CryptoError>,
) -> jbyteArray {
    match result {
        Ok(s) => to_jbyte_array(env, s.as_bytes()),
        Err(e) => fail(env, e),
    }
}

/// Surfaces the concrete crypto error to Kotlin instead of returning a bare `null`, so callers can
/// tell a wrong passphrase from a corrupt file or an unsupported format.
fn fail(env: &mut JNIEnv, error: crate::error::CryptoError) -> jbyteArray {
    let _ = env.throw_new("java/lang/IllegalStateException", error.to_string());
    std::ptr::null_mut()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_VaultCryptoNative_createVault(
    mut env: JNIEnv,
    _class: JClass,
    passphrase: JByteArray,
) -> jbyteArray {
    let passphrase = match get_string(&mut env, &passphrase) {
        Ok(p) => p,
        Err(_) => return missing_argument(&mut env),
    };
    respond_string(&mut env, vault::create_vault(&passphrase))
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_VaultCryptoNative_unlockVault(
    mut env: JNIEnv,
    _class: JClass,
    masterkey_file: JByteArray,
    vault_config_file: JByteArray,
    passphrase: JByteArray,
) -> jbyteArray {
    let masterkey_file = match get_string(&mut env, &masterkey_file) {
        Ok(s) => s,
        Err(_) => return missing_argument(&mut env),
    };
    let vault_config_file = match get_string(&mut env, &vault_config_file) {
        Ok(s) => s,
        Err(_) => return missing_argument(&mut env),
    };
    let passphrase = match get_string(&mut env, &passphrase) {
        Ok(s) => s,
        Err(_) => return missing_argument(&mut env),
    };
    respond_string(
        &mut env,
        vault::unlock_vault(&masterkey_file, &vault_config_file, &passphrase),
    )
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_VaultCryptoNative_hashDirectoryId(
    mut env: JNIEnv,
    _class: JClass,
    raw_key: JByteArray,
    dir_id: JByteArray,
) -> jbyteArray {
    let raw_key = match get_raw_key(&mut env, &raw_key) {
        Ok(k) => k,
        Err(_) => return missing_argument(&mut env),
    };
    let dir_id = match get_string(&mut env, &dir_id) {
        Ok(s) => s,
        Err(_) => return missing_argument(&mut env),
    };
    respond_string(&mut env, names::hash_directory_id(&raw_key, &dir_id))
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_VaultCryptoNative_encryptName(
    mut env: JNIEnv,
    _class: JClass,
    raw_key: JByteArray,
    dir_id: JByteArray,
    cleartext_name: JByteArray,
) -> jbyteArray {
    let raw_key = match get_raw_key(&mut env, &raw_key) {
        Ok(k) => k,
        Err(_) => return missing_argument(&mut env),
    };
    let dir_id = match get_string(&mut env, &dir_id) {
        Ok(s) => s,
        Err(_) => return missing_argument(&mut env),
    };
    let cleartext_name = match get_string(&mut env, &cleartext_name) {
        Ok(s) => s,
        Err(_) => return missing_argument(&mut env),
    };
    respond_string(
        &mut env,
        names::encrypt_name(&raw_key, &dir_id, &cleartext_name),
    )
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_VaultCryptoNative_decryptName(
    mut env: JNIEnv,
    _class: JClass,
    raw_key: JByteArray,
    dir_id: JByteArray,
    ciphertext_name: JByteArray,
) -> jbyteArray {
    let raw_key = match get_raw_key(&mut env, &raw_key) {
        Ok(k) => k,
        Err(_) => return missing_argument(&mut env),
    };
    let dir_id = match get_string(&mut env, &dir_id) {
        Ok(s) => s,
        Err(_) => return missing_argument(&mut env),
    };
    let ciphertext_name = match get_string(&mut env, &ciphertext_name) {
        Ok(s) => s,
        Err(_) => return missing_argument(&mut env),
    };
    respond_string(
        &mut env,
        names::decrypt_name(&raw_key, &dir_id, &ciphertext_name),
    )
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_VaultCryptoNative_shortenName(
    mut env: JNIEnv,
    _class: JClass,
    ciphertext_name: JByteArray,
) -> jbyteArray {
    let ciphertext_name = match get_string(&mut env, &ciphertext_name) {
        Ok(s) => s,
        Err(_) => return missing_argument(&mut env),
    };
    to_jbyte_array(&mut env, names::shorten_name(&ciphertext_name).as_bytes())
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_VaultCryptoNative_encryptFileContent(
    mut env: JNIEnv,
    _class: JClass,
    raw_key: JByteArray,
    plaintext: JByteArray,
) -> jbyteArray {
    let raw_key = match get_raw_key(&mut env, &raw_key) {
        Ok(k) => k,
        Err(_) => return missing_argument(&mut env),
    };
    let plaintext = match get_bytes(&mut env, &plaintext) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    let (enc_key, _) = vault::split_raw_key(&raw_key);
    respond(
        &mut env,
        vault::file::encrypt_file_content(enc_key, &plaintext),
    )
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_VaultCryptoNative_decryptFileContent(
    mut env: JNIEnv,
    _class: JClass,
    raw_key: JByteArray,
    ciphertext: JByteArray,
) -> jbyteArray {
    let raw_key = match get_raw_key(&mut env, &raw_key) {
        Ok(k) => k,
        Err(_) => return missing_argument(&mut env),
    };
    let ciphertext = match get_bytes(&mut env, &ciphertext) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    let (enc_key, _) = vault::split_raw_key(&raw_key);
    respond(
        &mut env,
        vault::file::decrypt_file_content(enc_key, &ciphertext),
    )
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_VaultCryptoNative_randomBytes(
    mut env: JNIEnv,
    _class: JClass,
    length: jint,
) -> jbyteArray {
    if !(0..=1024).contains(&length) {
        return std::ptr::null_mut();
    }
    to_jbyte_array(&mut env, &vault::random_bytes(length as usize))
}

fn optional_bytes(env: &mut JNIEnv, array: &JByteArray) -> Result<Option<Vec<u8>>, ()> {
    let bytes = get_bytes(env, array)?;
    if bytes.is_empty() {
        Ok(None)
    } else {
        Ok(Some(bytes))
    }
}

fn valid_random_length(length: jint) -> bool {
    (0..=1024).contains(&length)
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_FilenCryptoNative_deriveAuth(
    mut env: JNIEnv,
    _class: JClass,
    password: JByteArray,
    salt: JByteArray,
    auth_version: jint,
) -> jbyteArray {
    let password = match get_string(&mut env, &password) {
        Ok(value) => value,
        Err(_) => return missing_argument(&mut env),
    };
    let salt = match get_string(&mut env, &salt) {
        Ok(value) => value,
        Err(_) => return missing_argument(&mut env),
    };
    let result = filen::derive_auth(&password, &salt, auth_version as u32).and_then(|auth| {
        serde_json::to_string(&auth)
            .map_err(|e| crate::error::CryptoError::InvalidInput(format!("json: {e}")))
    });
    respond_string(&mut env, result)
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_FilenCryptoNative_encryptMetadata(
    mut env: JNIEnv,
    _class: JClass,
    plaintext: JByteArray,
    key: JByteArray,
    version: jint,
    nonce: JByteArray,
) -> jbyteArray {
    let plaintext = match get_string(&mut env, &plaintext) {
        Ok(value) => value,
        Err(_) => return missing_argument(&mut env),
    };
    let key = match get_string(&mut env, &key) {
        Ok(value) => value,
        Err(_) => return missing_argument(&mut env),
    };
    let nonce = match optional_bytes(&mut env, &nonce) {
        Ok(value) => value,
        Err(_) => return missing_argument(&mut env),
    };
    respond_string(
        &mut env,
        filen::encrypt_metadata(&plaintext, &key, version as u32, nonce.as_deref()),
    )
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_FilenCryptoNative_decryptMetadata(
    mut env: JNIEnv,
    _class: JClass,
    encrypted: JByteArray,
    key: JByteArray,
) -> jbyteArray {
    let encrypted = match get_string(&mut env, &encrypted) {
        Ok(value) => value,
        Err(_) => return missing_argument(&mut env),
    };
    let key = match get_string(&mut env, &key) {
        Ok(value) => value,
        Err(_) => return missing_argument(&mut env),
    };
    respond_string(&mut env, filen::decrypt_metadata(&encrypted, &key))
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_FilenCryptoNative_encryptData(
    mut env: JNIEnv,
    _class: JClass,
    plaintext: JByteArray,
    key: JByteArray,
    version: jint,
    nonce: JByteArray,
) -> jbyteArray {
    let plaintext = match get_bytes(&mut env, &plaintext) {
        Ok(value) => value,
        Err(_) => return missing_argument(&mut env),
    };
    let key = match get_string(&mut env, &key) {
        Ok(value) => value,
        Err(_) => return missing_argument(&mut env),
    };
    let nonce = match optional_bytes(&mut env, &nonce) {
        Ok(value) => value,
        Err(_) => return missing_argument(&mut env),
    };
    respond(
        &mut env,
        filen::encrypt_data(&plaintext, &key, version as u32, nonce.as_deref()),
    )
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_FilenCryptoNative_decryptData(
    mut env: JNIEnv,
    _class: JClass,
    ciphertext: JByteArray,
    key: JByteArray,
    version: jint,
) -> jbyteArray {
    let ciphertext = match get_bytes(&mut env, &ciphertext) {
        Ok(value) => value,
        Err(_) => return missing_argument(&mut env),
    };
    let key = match get_string(&mut env, &key) {
        Ok(value) => value,
        Err(_) => return missing_argument(&mut env),
    };
    respond(
        &mut env,
        filen::decrypt_data(&ciphertext, &key, version as u32),
    )
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_FilenCryptoNative_hashName(
    mut env: JNIEnv,
    _class: JClass,
    name: JByteArray,
    auth_version: jint,
    hmac_key: JByteArray,
) -> jbyteArray {
    let name = match get_string(&mut env, &name) {
        Ok(value) => value,
        Err(_) => return missing_argument(&mut env),
    };
    let hmac_key = match optional_bytes(&mut env, &hmac_key) {
        Ok(value) => value,
        Err(_) => return missing_argument(&mut env),
    };
    respond_string(
        &mut env,
        filen::hash_name(&name, auth_version as u32, hmac_key.as_deref()),
    )
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_FilenCryptoNative_deriveHmacKey(
    mut env: JNIEnv,
    _class: JClass,
    private_key: JByteArray,
) -> jbyteArray {
    let private_key = match get_string(&mut env, &private_key) {
        Ok(value) => value,
        Err(_) => return missing_argument(&mut env),
    };
    respond(&mut env, filen::derive_hmac_key(&private_key))
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_FilenCryptoNative_sha512Hex(
    mut env: JNIEnv,
    _class: JClass,
    data: JByteArray,
) -> jbyteArray {
    let data = match get_bytes(&mut env, &data) {
        Ok(value) => value,
        Err(_) => return missing_argument(&mut env),
    };
    to_jbyte_array(&mut env, filen::sha512_hex(&data).as_bytes())
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_FilenCryptoNative_blake3Hex(
    mut env: JNIEnv,
    _class: JClass,
    data: JByteArray,
) -> jbyteArray {
    let data = match get_bytes(&mut env, &data) {
        Ok(value) => value,
        Err(_) => return missing_argument(&mut env),
    };
    to_jbyte_array(&mut env, filen::blake3_hex(&data).as_bytes())
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_FilenCryptoNative_randomBytes(
    mut env: JNIEnv,
    _class: JClass,
    length: jint,
) -> jbyteArray {
    if !valid_random_length(length) {
        return std::ptr::null_mut();
    }
    to_jbyte_array(&mut env, &filen::random_bytes(length as usize))
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_FilenCryptoNative_randomString(
    mut env: JNIEnv,
    _class: JClass,
    length: jint,
) -> jbyteArray {
    if !valid_random_length(length) {
        return std::ptr::null_mut();
    }
    to_jbyte_array(&mut env, filen::random_string(length as usize).as_bytes())
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_FilenCryptoNative_randomHex(
    mut env: JNIEnv,
    _class: JClass,
    length: jint,
) -> jbyteArray {
    if !valid_random_length(length) {
        return std::ptr::null_mut();
    }
    to_jbyte_array(&mut env, filen::random_hex(length as usize).as_bytes())
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_FilenCryptoNative_newUuid(
    mut env: JNIEnv,
    _class: JClass,
) -> jbyteArray {
    to_jbyte_array(&mut env, vault::new_uuid().as_bytes())
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_MegaCryptoNative_deriveMasterKey(
    mut env: JNIEnv,
    _class: JClass,
    email: JByteArray,
    password: JByteArray,
) -> jbyteArray {
    let email = match get_string(&mut env, &email) {
        Ok(s) => s,
        Err(_) => return missing_argument(&mut env),
    };
    let password = match get_string(&mut env, &password) {
        Ok(s) => s,
        Err(_) => return missing_argument(&mut env),
    };
    respond(&mut env, mega::derive_master_key(&email, &password))
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_MegaCryptoNative_deriveLoginHash(
    mut env: JNIEnv,
    _class: JClass,
    master_key: JByteArray,
    email: JByteArray,
) -> jbyteArray {
    let master_key = match get_bytes(&mut env, &master_key) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    let email = match get_string(&mut env, &email) {
        Ok(s) => s,
        Err(_) => return missing_argument(&mut env),
    };
    respond_string(&mut env, mega::derive_login_hash(&master_key, &email))
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_MegaCryptoNative_aesEcbEncrypt(
    mut env: JNIEnv,
    _class: JClass,
    key: JByteArray,
    data: JByteArray,
) -> jbyteArray {
    let key = match get_bytes(&mut env, &key) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    let data = match get_bytes(&mut env, &data) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    respond(&mut env, mega::aes_ecb_encrypt(&key, &data))
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_MegaCryptoNative_aesEcbDecrypt(
    mut env: JNIEnv,
    _class: JClass,
    key: JByteArray,
    data: JByteArray,
) -> jbyteArray {
    let key = match get_bytes(&mut env, &key) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    let data = match get_bytes(&mut env, &data) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    respond(&mut env, mega::aes_ecb_decrypt(&key, &data))
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_MegaCryptoNative_aesCtrEncrypt(
    mut env: JNIEnv,
    _class: JClass,
    key: JByteArray,
    data: JByteArray,
) -> jbyteArray {
    let key = match get_bytes(&mut env, &key) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    let data = match get_bytes(&mut env, &data) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    respond(&mut env, mega::aes_ctr_encrypt(&key, &data))
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_MegaCryptoNative_aesCtrDecrypt(
    mut env: JNIEnv,
    _class: JClass,
    key: JByteArray,
    data: JByteArray,
) -> jbyteArray {
    let key = match get_bytes(&mut env, &key) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    let data = match get_bytes(&mut env, &data) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    respond(&mut env, mega::aes_ctr_decrypt(&key, &data))
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_MegaCryptoNative_encryptAttributes(
    mut env: JNIEnv,
    _class: JClass,
    key: JByteArray,
    plaintext: JByteArray,
) -> jbyteArray {
    let key = match get_bytes(&mut env, &key) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    let plaintext = match get_bytes(&mut env, &plaintext) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    respond(&mut env, mega::encrypt_attributes(&key, &plaintext))
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_MegaCryptoNative_decryptAttributes(
    mut env: JNIEnv,
    _class: JClass,
    key: JByteArray,
    ciphertext: JByteArray,
) -> jbyteArray {
    let key = match get_bytes(&mut env, &key) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    let ciphertext = match get_bytes(&mut env, &ciphertext) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    respond(&mut env, mega::decrypt_attributes(&key, &ciphertext))
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_MegaCryptoNative_unwrapNodeKey(
    mut env: JNIEnv,
    _class: JClass,
    encrypted_key: JByteArray,
    master_key: JByteArray,
) -> jbyteArray {
    let encrypted_key = match get_bytes(&mut env, &encrypted_key) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    let master_key = match get_bytes(&mut env, &master_key) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    respond(&mut env, mega::unwrap_node_key(&encrypted_key, &master_key))
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_MegaCryptoNative_generateNodeKey(
    mut env: JNIEnv,
    _class: JClass,
) -> jbyteArray {
    respond(&mut env, mega::generate_node_key())
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_MegaCryptoNative_generateRandomKey(
    mut env: JNIEnv,
    _class: JClass,
) -> jbyteArray {
    respond(&mut env, mega::generate_random_key())
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_MegaCryptoNative_base64EncodeUrlsafe(
    mut env: JNIEnv,
    _class: JClass,
    data: JByteArray,
) -> jbyteArray {
    let data = match get_bytes(&mut env, &data) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    to_jbyte_array(&mut env, mega::base64_encode_urlsafe(&data).as_bytes())
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_MegaCryptoNative_base64DecodeUrlsafe(
    mut env: JNIEnv,
    _class: JClass,
    data: JByteArray,
) -> jbyteArray {
    let data = match get_string(&mut env, &data) {
        Ok(s) => s,
        Err(_) => return missing_argument(&mut env),
    };
    respond(&mut env, mega::base64_decode_urlsafe(&data))
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_MegaCryptoNative_sha256(
    mut env: JNIEnv,
    _class: JClass,
    data: JByteArray,
) -> jbyteArray {
    let data = match get_bytes(&mut env, &data) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    to_jbyte_array(&mut env, &mega::sha256(&data))
}
