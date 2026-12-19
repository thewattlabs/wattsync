use jni::objects::{JByteArray, JClass};
use jni::sys::{jbyteArray, jint};
use jni::JNIEnv;

use crate::filen;
use crate::proton;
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
    env.convert_byte_array(array).map_err(|_| ())
}

fn missing_argument(env: &mut JNIEnv) -> jbyteArray {
    let _ = env.throw_new("java/lang/IllegalArgumentException", "invalid JNI argument");
    std::ptr::null_mut()
}

fn get_string(env: &mut JNIEnv, array: &JByteArray) -> Result<String, ()> {
    let bytes = get_bytes(env, array)?;
    String::from_utf8(bytes).map_err(|_| ())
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
pub extern "system" fn Java_wattsync_crypto_ProtonCryptoNative_derivePassphraseKey(
    mut env: JNIEnv,
    _class: JClass,
    passphrase: &JByteArray,
    salt: &JByteArray,
    iterations: jint,
    output_len: jint,
) -> jbyteArray {
    let passphrase = match get_bytes(&mut env, passphrase) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    let salt = match get_bytes(&mut env, salt) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    if iterations <= 0 || output_len <= 0 {
        return missing_argument(&mut env);
    }
    respond(
        &mut env,
        proton::derive_passphrase_key(&passphrase, &salt, iterations as u32, output_len as usize),
    )
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonCryptoNative_hmacSha256(
    mut env: JNIEnv,
    _class: JClass,
    key: &JByteArray,
    data: &JByteArray,
) -> jbyteArray {
    let key = match get_bytes(&mut env, key) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    let data = match get_bytes(&mut env, data) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    respond(&mut env, proton::hmac_sha256(&key, &data))
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonCryptoNative_encryptContent(
    mut env: JNIEnv,
    _class: JClass,
    key: &JByteArray,
    plaintext: &JByteArray,
) -> jbyteArray {
    let key = match get_bytes(&mut env, key) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    let plaintext = match get_bytes(&mut env, plaintext) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    respond(&mut env, proton::encrypt_content(&key, &plaintext))
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonCryptoNative_decryptContent(
    mut env: JNIEnv,
    _class: JClass,
    key: &JByteArray,
    ciphertext: &JByteArray,
) -> jbyteArray {
    let key = match get_bytes(&mut env, key) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    let ciphertext = match get_bytes(&mut env, ciphertext) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    respond(&mut env, proton::decrypt_content(&key, &ciphertext))
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonCryptoNative_generateSessionKey(
    mut env: JNIEnv,
    _class: JClass,
) -> jbyteArray {
    respond(&mut env, proton::generate_session_key())
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonCryptoNative_generateSalt(
    mut env: JNIEnv,
    _class: JClass,
) -> jbyteArray {
    respond(&mut env, proton::generate_salt())
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonCryptoNative_sha256(
    mut env: JNIEnv,
    _class: JClass,
    data: &JByteArray,
) -> jbyteArray {
    let data = match get_bytes(&mut env, data) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    to_jbyte_array(&mut env, &proton::sha256(&data))
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonCryptoNative_base64Encode(
    mut env: JNIEnv,
    _class: JClass,
    data: &JByteArray,
) -> jbyteArray {
    let data = match get_bytes(&mut env, data) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    to_jbyte_array(&mut env, proton::base64_encode(&data).as_bytes())
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonCryptoNative_base64Decode(
    mut env: JNIEnv,
    _class: JClass,
    data: &JByteArray,
) -> jbyteArray {
    let data = match get_string(&mut env, data) {
        Ok(s) => s,
        Err(_) => return missing_argument(&mut env),
    };
    respond(&mut env, proton::base64_decode(&data))
}

/// Generate an SRP client key pair. Returns JSON: {"privateKey": "hex", "publicKey": "hex"}
#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonCryptoNative_srpGenerateClientKey(
    mut env: JNIEnv,
    _class: JClass,
    modulus_hex: &JByteArray,
    generator: jint,
) -> jbyteArray {
    let modulus_hex = match get_string(&mut env, modulus_hex) {
        Ok(s) => s,
        Err(_) => return missing_argument(&mut env),
    };
    if generator <= 0 {
        return missing_argument(&mut env);
    }
    match proton::SrpClient::new(&modulus_hex, generator as u32) {
        Ok(client) => {
            // We need to extract the private key too. Since SrpClient doesn't expose it,
            // we'll use a different approach: generate the key pair directly.
            // For now, return just the public key — the full SRP flow will be
            // handled in Kotlin using the stateless computeSession function.
            let pub_bytes = client.public_key_bytes();
            let json = format!(
                "{{\"publicKey\":\"{}\"}}",
                hex::encode(&pub_bytes)
            );
            to_jbyte_array(&mut env, json.as_bytes())
        }
        Err(e) => fail(&mut env, e),
    }
}

/// Compute SRP session key and client proof.
/// Returns JSON: {"sessionKey": "hex", "clientProof": "hex", "clientPublicKey": "hex"}
#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonCryptoNative_srpComputeSession(
    mut env: JNIEnv,
    _class: JClass,
    modulus_hex: &JByteArray,
    generator: jint,
    username: &JByteArray,
    password: &JByteArray,
    salt: &JByteArray,
    server_public_key: &JByteArray,
) -> jbyteArray {
    let modulus_hex = match get_string(&mut env, modulus_hex) {
        Ok(s) => s,
        Err(_) => return missing_argument(&mut env),
    };
    let username = match get_string(&mut env, username) {
        Ok(s) => s,
        Err(_) => return missing_argument(&mut env),
    };
    let password = match get_string(&mut env, password) {
        Ok(s) => s,
        Err(_) => return missing_argument(&mut env),
    };
    let salt = match get_bytes(&mut env, salt) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    let server_public_key = match get_bytes(&mut env, server_public_key) {
        Ok(b) => b,
        Err(_) => return missing_argument(&mut env),
    };
    if generator <= 0 {
        return missing_argument(&mut env);
    }
    match proton::SrpClient::new(&modulus_hex, generator as u32) {
        Ok(client) => {
            let pub_bytes = client.public_key_bytes();
            match client.compute_session(&username, &password, &salt, &server_public_key) {
                Ok((session_key, client_proof)) => {
                    let json = format!(
                        "{{\"sessionKey\":\"{}\",\"clientProof\":\"{}\",\"clientPublicKey\":\"{}\"}}",
                        hex::encode(&session_key),
                        hex::encode(&client_proof),
                        hex::encode(&pub_bytes),
                    );
                    to_jbyte_array(&mut env, json.as_bytes())
                }
                Err(e) => fail(&mut env, e),
            }
        }
        Err(e) => fail(&mut env, e),
    }
}
