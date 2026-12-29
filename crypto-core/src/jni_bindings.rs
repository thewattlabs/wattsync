use jni::errors::ThrowRuntimeExAndDefault;
use jni::objects::{JByteArray, JClass, JObjectArray, JString};
use jni::strings::JNIString;
use jni::sys::{jboolean, jint, jlong, JNI_FALSE, JNI_TRUE};
use jni::{jni_str, Env, EnvUnowned};

use crate::blake3_stream;
use crate::filen;
use crate::proton;
use crate::srp;
use crate::vault;
use crate::vault::names;
use crate::vault::RAW_KEY_LEN;

fn to_jbyte_array<'local>(
    env: &mut Env<'local>,
    bytes: &[u8],
) -> jni::errors::Result<JByteArray<'local>> {
    env.byte_array_from_slice(bytes)
}

fn get_bytes<'local>(env: &mut Env<'local>, array: &JByteArray<'local>) -> Result<Vec<u8>, ()> {
    env.convert_byte_array(array).map_err(|_| ())
}

fn missing_argument<'local, T>(env: &mut Env<'local>) -> jni::errors::Result<T> {
    let _ = env.throw_new(
        jni_str!("java/lang/IllegalArgumentException"),
        JNIString::new("invalid JNI argument"),
    );
    Err(jni::errors::Error::JavaException)
}

fn get_string<'local>(env: &mut Env<'local>, array: &JByteArray<'local>) -> Result<String, ()> {
    let bytes = get_bytes(env, array)?;
    String::from_utf8(bytes).map_err(|_| ())
}

fn get_strings<'local>(
    env: &mut Env<'local>,
    array: &JObjectArray<'local, JString<'local>>,
) -> Result<Vec<String>, ()> {
    let length = array.len(env).map_err(|_| ())?;
    let mut strings = Vec::with_capacity(length);
    for index in 0..length {
        let element = array.get_element(env, index).map_err(|_| ())?;
        strings.push(element.try_to_string(env).map_err(|_| ())?);
    }
    Ok(strings)
}

fn get_raw_key<'local>(
    env: &mut Env<'local>,
    array: &JByteArray<'local>,
) -> Result<[u8; RAW_KEY_LEN], ()> {
    let bytes = get_bytes(env, array)?;
    bytes.try_into().map_err(|_| ())
}

fn respond<'local>(
    env: &mut Env<'local>,
    result: Result<Vec<u8>, crate::error::CryptoError>,
) -> jni::errors::Result<JByteArray<'local>> {
    match result {
        Ok(bytes) => to_jbyte_array(env, &bytes),
        Err(e) => fail(env, e),
    }
}

fn respond_string<'local>(
    env: &mut Env<'local>,
    result: Result<String, crate::error::CryptoError>,
) -> jni::errors::Result<JByteArray<'local>> {
    match result {
        Ok(s) => to_jbyte_array(env, s.as_bytes()),
        Err(e) => fail(env, e),
    }
}

/// Surfaces the concrete crypto error to Kotlin instead of returning a bare `null`, so callers can
/// tell a wrong passphrase from a corrupt file or an unsupported format.
///
/// The pending exception is handed back as an error so the policy that finishes the native method
/// sees it already thrown and does not replace it with its own `RuntimeException`.
fn fail<'local, T>(
    env: &mut Env<'local>,
    error: crate::error::CryptoError,
) -> jni::errors::Result<T> {
    let _ = env.throw_new(
        jni_str!("java/lang/IllegalStateException"),
        JNIString::new(error.to_string()),
    );
    Err(jni::errors::Error::JavaException)
}

fn optional_bytes<'local>(
    env: &mut Env<'local>,
    array: &JByteArray<'local>,
) -> Result<Option<Vec<u8>>, ()> {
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
pub extern "system" fn Java_wattsync_crypto_VaultCryptoNative_createVault<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    passphrase: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let passphrase = match get_string(env, &passphrase) {
                Ok(p) => p,
                Err(_) => return missing_argument(env),
            };
            respond_string(env, vault::create_vault(&passphrase))
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_VaultCryptoNative_unlockVault<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    masterkey_file: JByteArray<'local>,
    vault_config_file: JByteArray<'local>,
    passphrase: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let masterkey_file = match get_string(env, &masterkey_file) {
                Ok(s) => s,
                Err(_) => return missing_argument(env),
            };
            let vault_config_file = match get_string(env, &vault_config_file) {
                Ok(s) => s,
                Err(_) => return missing_argument(env),
            };
            let passphrase = match get_string(env, &passphrase) {
                Ok(s) => s,
                Err(_) => return missing_argument(env),
            };
            respond_string(
                env,
                vault::unlock_vault(&masterkey_file, &vault_config_file, &passphrase),
            )
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_VaultCryptoNative_hashDirectoryId<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    raw_key: JByteArray<'local>,
    dir_id: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let raw_key = match get_raw_key(env, &raw_key) {
                Ok(k) => k,
                Err(_) => return missing_argument(env),
            };
            let dir_id = match get_string(env, &dir_id) {
                Ok(s) => s,
                Err(_) => return missing_argument(env),
            };
            respond_string(env, names::hash_directory_id(&raw_key, &dir_id))
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_VaultCryptoNative_encryptName<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    raw_key: JByteArray<'local>,
    dir_id: JByteArray<'local>,
    cleartext_name: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let raw_key = match get_raw_key(env, &raw_key) {
                Ok(k) => k,
                Err(_) => return missing_argument(env),
            };
            let dir_id = match get_string(env, &dir_id) {
                Ok(s) => s,
                Err(_) => return missing_argument(env),
            };
            let cleartext_name = match get_string(env, &cleartext_name) {
                Ok(s) => s,
                Err(_) => return missing_argument(env),
            };
            respond_string(env, names::encrypt_name(&raw_key, &dir_id, &cleartext_name))
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_VaultCryptoNative_decryptName<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    raw_key: JByteArray<'local>,
    dir_id: JByteArray<'local>,
    ciphertext_name: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let raw_key = match get_raw_key(env, &raw_key) {
                Ok(k) => k,
                Err(_) => return missing_argument(env),
            };
            let dir_id = match get_string(env, &dir_id) {
                Ok(s) => s,
                Err(_) => return missing_argument(env),
            };
            let ciphertext_name = match get_string(env, &ciphertext_name) {
                Ok(s) => s,
                Err(_) => return missing_argument(env),
            };
            respond_string(
                env,
                names::decrypt_name(&raw_key, &dir_id, &ciphertext_name),
            )
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_VaultCryptoNative_shortenName<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    ciphertext_name: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let ciphertext_name = match get_string(env, &ciphertext_name) {
                Ok(s) => s,
                Err(_) => return missing_argument(env),
            };
            to_jbyte_array(env, names::shorten_name(&ciphertext_name).as_bytes())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_VaultCryptoNative_encryptFileContent<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    raw_key: JByteArray<'local>,
    plaintext: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let raw_key = match get_raw_key(env, &raw_key) {
                Ok(k) => k,
                Err(_) => return missing_argument(env),
            };
            let plaintext = match get_bytes(env, &plaintext) {
                Ok(b) => b,
                Err(_) => return missing_argument(env),
            };
            let (enc_key, _) = vault::split_raw_key(&raw_key);
            respond(env, vault::file::encrypt_file_content(enc_key, &plaintext))
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_VaultCryptoNative_decryptFileContent<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    raw_key: JByteArray<'local>,
    ciphertext: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let raw_key = match get_raw_key(env, &raw_key) {
                Ok(k) => k,
                Err(_) => return missing_argument(env),
            };
            let ciphertext = match get_bytes(env, &ciphertext) {
                Ok(b) => b,
                Err(_) => return missing_argument(env),
            };
            let (enc_key, _) = vault::split_raw_key(&raw_key);
            respond(env, vault::file::decrypt_file_content(enc_key, &ciphertext))
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_VaultCryptoNative_vaultEncryptorNew<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    raw_key: JByteArray<'local>,
) -> jlong {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jlong> {
            let raw_key = match get_raw_key(env, &raw_key) {
                Ok(k) => k,
                Err(_) => return missing_argument(env),
            };
            let (enc_key, _) = vault::split_raw_key(&raw_key);
            match vault::file::create_encryptor(enc_key) {
                Ok(handle) => Ok(handle as jlong),
                Err(_) => Ok(0),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_VaultCryptoNative_vaultEncryptorHeader<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            match vault::file::encryptor_header(handle as u64) {
                Some(header) => respond(env, Ok(header)),
                None => respond(
                    env,
                    Err::<Vec<u8>, _>(crate::error::CryptoError::UnknownHandle(handle as u64)),
                ),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_VaultCryptoNative_vaultEncryptorChunk<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
    plaintext: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let plaintext = match get_bytes(env, &plaintext) {
                Ok(b) => b,
                Err(_) => return missing_argument(env),
            };
            respond(env, vault::file::encryptor_chunk(handle as u64, &plaintext))
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_VaultCryptoNative_vaultEncryptorClose(
    mut unowned_env: EnvUnowned<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jboolean {
    unowned_env
        .with_env(|_env| -> jni::errors::Result<jboolean> {
            Ok(vault::file::encryptor_close(handle as u64) as jboolean)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_VaultCryptoNative_vaultDecryptorNew<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    raw_key: JByteArray<'local>,
    header: JByteArray<'local>,
) -> jlong {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jlong> {
            let raw_key = match get_raw_key(env, &raw_key) {
                Ok(k) => k,
                Err(_) => return missing_argument(env),
            };
            let header = match get_bytes(env, &header) {
                Ok(b) => b,
                Err(_) => return missing_argument(env),
            };
            let (enc_key, _) = vault::split_raw_key(&raw_key);
            match vault::file::create_decryptor(enc_key, &header) {
                Ok(handle) => Ok(handle as jlong),
                Err(_) => Ok(0),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_VaultCryptoNative_vaultDecryptorChunk<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
    chunk: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let chunk = match get_bytes(env, &chunk) {
                Ok(b) => b,
                Err(_) => return missing_argument(env),
            };
            respond(env, vault::file::decryptor_chunk(handle as u64, &chunk))
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_VaultCryptoNative_vaultDecryptorClose(
    mut unowned_env: EnvUnowned<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jboolean {
    unowned_env
        .with_env(|_env| -> jni::errors::Result<jboolean> {
            Ok(vault::file::decryptor_close(handle as u64) as jboolean)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_VaultCryptoNative_randomBytes<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    length: jint,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            if !(0..=1024).contains(&length) {
                return Ok(JByteArray::null());
            }
            to_jbyte_array(env, &vault::random_bytes(length as usize))
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_FilenCryptoNative_deriveAuth<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    password: JByteArray<'local>,
    salt: JByteArray<'local>,
    auth_version: jint,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let password = match get_string(env, &password) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let salt = match get_string(env, &salt) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let result =
                filen::derive_auth(&password, &salt, auth_version as u32).and_then(|auth| {
                    serde_json::to_string(&auth)
                        .map_err(|e| crate::error::CryptoError::InvalidInput(format!("json: {e}")))
                });
            respond_string(env, result)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_FilenCryptoNative_encryptMetadata<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    plaintext: JByteArray<'local>,
    key: JByteArray<'local>,
    version: jint,
    nonce: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let plaintext = match get_string(env, &plaintext) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let key = match get_string(env, &key) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let nonce = match optional_bytes(env, &nonce) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            respond_string(
                env,
                filen::encrypt_metadata(&plaintext, &key, version as u32, nonce.as_deref()),
            )
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_FilenCryptoNative_decryptMetadata<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    encrypted: JByteArray<'local>,
    key: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let encrypted = match get_string(env, &encrypted) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let key = match get_string(env, &key) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            respond_string(env, filen::decrypt_metadata(&encrypted, &key))
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_FilenCryptoNative_encryptData<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    plaintext: JByteArray<'local>,
    key: JByteArray<'local>,
    version: jint,
    nonce: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let plaintext = match get_bytes(env, &plaintext) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let key = match get_string(env, &key) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let nonce = match optional_bytes(env, &nonce) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            respond(
                env,
                filen::encrypt_data(&plaintext, &key, version as u32, nonce.as_deref()),
            )
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_FilenCryptoNative_decryptData<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    ciphertext: JByteArray<'local>,
    key: JByteArray<'local>,
    version: jint,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let ciphertext = match get_bytes(env, &ciphertext) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let key = match get_string(env, &key) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            respond(env, filen::decrypt_data(&ciphertext, &key, version as u32))
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_FilenCryptoNative_hashName<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    name: JByteArray<'local>,
    auth_version: jint,
    hmac_key: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let name = match get_string(env, &name) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let hmac_key = match optional_bytes(env, &hmac_key) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            respond_string(
                env,
                filen::hash_name(&name, auth_version as u32, hmac_key.as_deref()),
            )
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_FilenCryptoNative_deriveHmacKey<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    private_key: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let private_key = match get_string(env, &private_key) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            respond(env, filen::derive_hmac_key(&private_key))
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_FilenCryptoNative_sha512Hex<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    data: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let data = match get_bytes(env, &data) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            to_jbyte_array(env, filen::sha512_hex(&data).as_bytes())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_FilenCryptoNative_blake3Hex<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    data: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let data = match get_bytes(env, &data) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            to_jbyte_array(env, filen::blake3_hex(&data).as_bytes())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_FilenCryptoNative_randomBytes<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    length: jint,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            if !valid_random_length(length) {
                return Ok(JByteArray::null());
            }
            to_jbyte_array(env, &filen::random_bytes(length as usize))
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_FilenCryptoNative_randomString<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    length: jint,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            if !valid_random_length(length) {
                return Ok(JByteArray::null());
            }
            to_jbyte_array(env, filen::random_string(length as usize).as_bytes())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_FilenCryptoNative_randomAlphanumeric<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    length: jint,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            if !valid_random_length(length) {
                return Ok(JByteArray::null());
            }
            to_jbyte_array(env, filen::random_alphanumeric(length as usize).as_bytes())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_FilenCryptoNative_randomHex<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    length: jint,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            if !valid_random_length(length) {
                return Ok(JByteArray::null());
            }
            to_jbyte_array(env, filen::random_hex(length as usize).as_bytes())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_FilenCryptoNative_newUuid<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            to_jbyte_array(env, vault::new_uuid().as_bytes())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonSrpNative_login<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    password: JByteArray<'local>,
    salt: JByteArray<'local>,
    modulus: JByteArray<'local>,
    server_ephemeral: JByteArray<'local>,
    client_secret: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let password = match get_bytes(env, &password) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let salt = match get_bytes(env, &salt) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let modulus = match get_bytes(env, &modulus) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let server_ephemeral = match get_bytes(env, &server_ephemeral) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let client_secret = match get_bytes(env, &client_secret) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let proofs = if client_secret.is_empty() {
                srp::login(&password, &salt, &modulus, &server_ephemeral)
            } else {
                srp::login_with_secret(
                    &password,
                    &salt,
                    &modulus,
                    &server_ephemeral,
                    &client_secret,
                )
            };
            match proofs {
                Ok(proofs) => to_jbyte_array(env, &srp::concat_proofs(&proofs)),
                Err(e) => fail(env, e),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonSrpNative_serverProofMatches<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    expected: JByteArray<'local>,
    received: JByteArray<'local>,
) -> jboolean {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jboolean> {
            let expected = match get_bytes(env, &expected) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let received = match get_bytes(env, &received) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            Ok(if srp::server_proof_matches(&expected, &received) {
                JNI_TRUE
            } else {
                JNI_FALSE
            })
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonSrpNative_modulusFromClearSigned<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    armored: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let armored = match get_bytes(env, &armored) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            match srp::modulus_from_clear_signed(&armored) {
                Ok(modulus) => to_jbyte_array(env, &modulus),
                Err(e) => fail(env, e),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// One content block, decrypted with the revision's content key.
///
/// The algorithm travels beside the key because the same bytes under another cipher are not a key: the content-key
/// packet names it, `ProtonContentKey.algorithm` carries it here, and a block from either packet generation is
/// accepted.
#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyNative_decryptBlock<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    algorithm: JByteArray<'local>,
    key: JByteArray<'local>,
    encrypted: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let algorithm = match get_string(env, &algorithm) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let key = match get_bytes(env, &key) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let encrypted = match get_bytes(env, &encrypted) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            respond(
                env,
                proton::decrypt_block(&content_key(algorithm, key), &encrypted),
            )
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// One content block, encrypted with the revision's content key, as an upload writes it.
#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyNative_encryptBlock<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    algorithm: JByteArray<'local>,
    key: JByteArray<'local>,
    plaintext: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let algorithm = match get_string(env, &algorithm) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let key = match get_bytes(env, &key) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let plaintext = match get_bytes(env, &plaintext) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            respond(
                env,
                proton::encrypt_block(&content_key(algorithm, key), &plaintext),
            )
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

fn content_key(algorithm: String, key: Vec<u8>) -> proton::ContentKey {
    proton::ContentKey {
        algorithm,
        data: zeroize::Zeroizing::new(key),
    }
}

/// The unlock of a share, link or node key, through the passphrase the level above it holds.
///
/// Answers the child's fingerprint, like every other unlock: the key itself stays native.
#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyNative_unlockChildKey<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    locked_key: JByteArray<'local>,
    encrypted_passphrase: JByteArray<'local>,
    passphrase_signature: JByteArray<'local>,
    parent_locked_key: JByteArray<'local>,
    parent_passphrase: JByteArray<'local>,
    signer_public_key: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let locked_key = match get_bytes(env, &locked_key) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let encrypted_passphrase = match get_bytes(env, &encrypted_passphrase) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let passphrase_signature = match get_bytes(env, &passphrase_signature) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let parent_locked_key = match get_bytes(env, &parent_locked_key) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let parent_passphrase = match get_bytes(env, &parent_passphrase) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let signer_public_key = match get_bytes(env, &signer_public_key) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            match proton::unlock_child_key(
                &locked_key,
                &encrypted_passphrase,
                &passphrase_signature,
                &parent_locked_key,
                &parent_passphrase,
                &signer_public_key,
            ) {
                Ok(fingerprint) => to_jbyte_array(env, fingerprint.as_bytes()),
                Err(e) => fail(env, e),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// A decrypted node name, having checked the signature that travels inside it.
#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyNative_decryptName<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    encrypted_name: JByteArray<'local>,
    parent_locked_key: JByteArray<'local>,
    parent_passphrase: JByteArray<'local>,
    signer_public_key: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let encrypted_name = match get_bytes(env, &encrypted_name) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let parent_locked_key = match get_bytes(env, &parent_locked_key) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let parent_passphrase = match get_bytes(env, &parent_passphrase) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let signer_public_key = match get_bytes(env, &signer_public_key) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            match proton::decrypt_name(
                &encrypted_name,
                &parent_locked_key,
                &parent_passphrase,
                &signer_public_key,
            ) {
                Ok(name) => to_jbyte_array(env, name.as_bytes()),
                Err(e) => fail(env, e),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// The HMAC-SHA256 a name is indexed by, in the hex Proton stores it as.
#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyNative_lookupHash<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    name: JByteArray<'local>,
    hash_key: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let name = match get_bytes(env, &name) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let hash_key = match get_bytes(env, &hash_key) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            match String::from_utf8(name) {
                Ok(name) => {
                    let hash = proton::lookup_hash(&name, &hash_key);
                    to_jbyte_array(env, hash.as_bytes())
                }
                Err(e) => fail(
                    env,
                    crate::error::CryptoError::InvalidInput(format!("the name is not UTF-8: {e}")),
                ),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// The content key a file's blocks are encrypted with, as `{"algorithm","data"}` JSON.
///
/// JSON rather than a framed buffer because the caller has to know which cipher the bytes are for, and no
/// bytes-only answer carries that; the `data` is base64 so the value crosses as text.
#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyNative_unwrapContentKey<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    content_key_packet: JByteArray<'local>,
    node_locked_key: JByteArray<'local>,
    node_passphrase: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let content_key_packet = match get_bytes(env, &content_key_packet) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let node_locked_key = match get_bytes(env, &node_locked_key) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let node_passphrase = match get_bytes(env, &node_passphrase) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let packet = match String::from_utf8(content_key_packet) {
                Ok(value) => value,
                Err(e) => {
                    return fail(
                        env,
                        crate::error::CryptoError::InvalidInput(format!(
                            "the content key packet is not text: {e}"
                        )),
                    )
                }
            };
            match proton::unwrap_content_key(&packet, &node_locked_key, &node_passphrase) {
                Ok(content_key) => {
                    let json = proton::content_key_json(&content_key);
                    to_jbyte_array(env, json.as_bytes())
                }
                Err(e) => fail(env, e),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// A revision's extended attributes, as the JSON Proton's envelope carries inside the message.
#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyNative_decryptXattr<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    encrypted_xattr: JByteArray<'local>,
    node_locked_key: JByteArray<'local>,
    node_passphrase: JByteArray<'local>,
    signer_public_key: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let encrypted_xattr = match get_bytes(env, &encrypted_xattr) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let node_locked_key = match get_bytes(env, &node_locked_key) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let node_passphrase = match get_bytes(env, &node_passphrase) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let signer_public_key = match get_bytes(env, &signer_public_key) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            match proton::ExtendedAttributes::decrypt(
                &encrypted_xattr,
                &node_locked_key,
                &node_passphrase,
                &signer_public_key,
            ) {
                Ok(attributes) => match serde_json::to_vec(&attributes) {
                    Ok(json) => to_jbyte_array(env, &json),
                    Err(e) => fail(
                        env,
                        crate::error::CryptoError::InvalidInput(format!(
                            "the extension attributes could not be serialised: {e}"
                        )),
                    ),
                },
                Err(e) => fail(env, e),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// The armored public key of a locked private key, which is what a signature check takes.
#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyNative_publicKeyArmor<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    locked_key: JByteArray<'local>,
    passphrase: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let locked_key = match get_bytes(env, &locked_key) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let passphrase = match get_bytes(env, &passphrase) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            match proton::public_key_armor(&locked_key, &passphrase) {
                Ok(armor) => to_jbyte_array(env, &armor),
                Err(e) => fail(env, e),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// The keyring surface: keys are unlocked once, then named by handle.
///
/// Nothing here answers private key material. A keyring is an id, a key is a handle, and the keys themselves live in
/// `proton::keyring`, so a caller cannot hold one, log one, or hand one back. A handle that was closed is refused with
/// "no key is held under handle N" rather than silently naming whatever key came after it.
/// The armored signature a v2 block-place request carries beside a block.
///
/// Two key handles and the plaintext cross, and an armored message comes back: neither key is named by the caller, and
/// nothing but the signature leaves the keyring.
#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyringNative_blockSignature<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    keyring: jlong,
    signer: jlong,
    file_key: jlong,
    plaintext: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let plaintext = match get_bytes(env, &plaintext) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            respond_string(
                env,
                proton::registry::call(keyring as u64, |ring| {
                    ring.block_signature(handle_of(signer), handle_of(file_key), &plaintext)
                }),
            )
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// The token a v2 block-place request carries beside a block.
///
/// The content key packet crosses as the base64 text the link carries, so the code it decides never has to be re-derived
/// on the Kotlin side.
#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyringNative_verificationToken<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    keyring: jlong,
    content_key_packet: JByteArray<'local>,
    encrypted: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let packet = match get_bytes(env, &content_key_packet) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let packet = match String::from_utf8(packet) {
                Ok(value) => value,
                Err(e) => {
                    return fail(
                        env,
                        crate::error::CryptoError::InvalidInput(format!(
                            "the content key packet is not text: {e}"
                        )),
                    )
                }
            };
            let encrypted = match get_bytes(env, &encrypted) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            match proton::registry::call(keyring as u64, |ring| {
                ring.verification_token(&packet, &encrypted)
            }) {
                Ok(token) => to_jbyte_array(env, &token),
                Err(e) => fail(env, e),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// The SHA-1 an upload finishes at commit, fed a block at a time.
#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_Sha1Native_sha1New(
    mut unowned_env: EnvUnowned<'_>,
    _class: JClass<'_>,
) -> jlong {
    unowned_env
        .with_env(|_env| -> jni::errors::Result<jlong> {
            Ok(proton::sha1_stream::create() as jlong)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_Sha1Native_sha1Update<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
    buffer: JByteArray<'local>,
    offset: jint,
    length: jint,
) -> jboolean {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jboolean> {
            let bytes = match get_bytes(env, &buffer) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let from = offset.max(0) as usize;
            let to = (from + length.max(0) as usize).min(bytes.len());
            Ok(proton::sha1_stream::update(handle as u64, &bytes[from..to]) as jboolean)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_Sha1Native_sha1FinishHex<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let answer = match proton::sha1_stream::finish_hex(handle as u64) {
                Some(hex) => Ok(hex),
                None => Err(crate::error::CryptoError::UnknownHandle(handle as u64)),
            };
            respond_string(env, answer)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_Sha1Native_sha1Close(
    mut unowned_env: EnvUnowned<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jboolean {
    unowned_env
        .with_env(|_env| -> jni::errors::Result<jboolean> {
            Ok(proton::sha1_stream::close(handle as u64) as jboolean)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_Sha1Native_sha1OpenHandles(
    mut unowned_env: EnvUnowned<'_>,
    _class: JClass<'_>,
) -> jint {
    unowned_env
        .with_env(|_env| -> jni::errors::Result<jint> {
            Ok(proton::sha1_stream::open_handles() as jint)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

fn handle_of(value: jlong) -> proton::KeyHandle {
    proton::KeyHandle::from_value(value as u64)
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyringNative_newKeyring<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> jlong {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jlong> {
            match proton::registry::create() {
                Ok(id) => Ok(id as jlong),
                Err(e) => fail(env, e),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// Drop a keyring, wiping every key it still holds.
#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyringNative_closeKeyring<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    keyring: jlong,
) -> jboolean {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jboolean> {
            match proton::registry::drop_keyring(keyring as u64) {
                Ok(dropped) => Ok(if dropped { JNI_TRUE } else { JNI_FALSE }),
                Err(e) => fail(env, e),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyringNative_unlock<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    keyring: jlong,
    locked_key: JByteArray<'local>,
    passphrase: JByteArray<'local>,
) -> jlong {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jlong> {
            let locked_key = match get_bytes(env, &locked_key) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let passphrase = match get_bytes(env, &passphrase) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            match proton::registry::call(keyring as u64, |ring| {
                ring.unlock(&locked_key, &passphrase)
            }) {
                Ok(handle) => Ok(handle.value() as jlong),
                Err(e) => fail(env, e),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyringNative_unlockAccount<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    keyring: jlong,
    locked_key: JByteArray<'local>,
    password: JByteArray<'local>,
    key_salt: JByteArray<'local>,
) -> jlong {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jlong> {
            let locked_key = match get_bytes(env, &locked_key) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let password = match get_bytes(env, &password) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let key_salt = match get_bytes(env, &key_salt) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            match proton::registry::call(keyring as u64, |ring| {
                ring.unlock_account(&locked_key, &password, &key_salt)
            }) {
                Ok(handle) => Ok(handle.value() as jlong),
                Err(e) => fail(env, e),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyringNative_unlockAddress<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    keyring: jlong,
    account: jlong,
    address_key: JByteArray<'local>,
    encrypted_token: JByteArray<'local>,
    token_signature: JByteArray<'local>,
) -> jlong {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jlong> {
            let address_key = match get_bytes(env, &address_key) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let encrypted_token = match get_bytes(env, &encrypted_token) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let token_signature = match get_bytes(env, &token_signature) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            match proton::registry::call(keyring as u64, |ring| {
                ring.unlock_address(
                    handle_of(account),
                    &address_key,
                    &encrypted_token,
                    &token_signature,
                )
            }) {
                Ok(handle) => Ok(handle.value() as jlong),
                Err(e) => fail(env, e),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyringNative_unlockChild<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    keyring: jlong,
    parent: jlong,
    locked_key: JByteArray<'local>,
    encrypted_passphrase: JByteArray<'local>,
    passphrase_signature: JByteArray<'local>,
    signer: jlong,
) -> jlong {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jlong> {
            let locked_key = match get_bytes(env, &locked_key) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let encrypted_passphrase = match get_bytes(env, &encrypted_passphrase) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let passphrase_signature = match get_bytes(env, &passphrase_signature) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            match proton::registry::call(keyring as u64, |ring| {
                ring.unlock_child(
                    handle_of(parent),
                    &locked_key,
                    &encrypted_passphrase,
                    &passphrase_signature,
                    handle_of(signer),
                )
            }) {
                Ok(handle) => Ok(handle.value() as jlong),
                Err(e) => fail(env, e),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyringNative_decryptName<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    keyring: jlong,
    parent: jlong,
    encrypted_name: JByteArray<'local>,
    signer: jlong,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let encrypted_name = match get_bytes(env, &encrypted_name) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            match proton::registry::call(keyring as u64, |ring| {
                ring.decrypt_name(handle_of(parent), &encrypted_name, handle_of(signer))
            }) {
                Ok(name) => to_jbyte_array(env, name.as_bytes()),
                Err(e) => fail(env, e),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyringNative_unwrapContentKey<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    keyring: jlong,
    node: jlong,
    content_key_packet: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let packet = match get_bytes(env, &content_key_packet) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let packet = match String::from_utf8(packet) {
                Ok(value) => value,
                Err(e) => {
                    return fail(
                        env,
                        crate::error::CryptoError::InvalidInput(format!(
                            "the content key packet is not text: {e}"
                        )),
                    )
                }
            };
            match proton::registry::call(keyring as u64, |ring| {
                ring.unwrap_content_key(handle_of(node), &packet)
            }) {
                Ok(content_key) => {
                    let json = proton::content_key_json(&content_key);
                    to_jbyte_array(env, json.as_bytes())
                }
                Err(e) => fail(env, e),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyringNative_decryptXattr<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    keyring: jlong,
    node: jlong,
    encrypted_xattr: JByteArray<'local>,
    signer: jlong,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let encrypted_xattr = match get_bytes(env, &encrypted_xattr) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            match proton::registry::call(keyring as u64, |ring| {
                ring.decrypt_xattr(handle_of(node), &encrypted_xattr, handle_of(signer))
            }) {
                Ok(attributes) => match serde_json::to_vec(&attributes) {
                    Ok(json) => to_jbyte_array(env, &json),
                    Err(e) => fail(
                        env,
                        crate::error::CryptoError::InvalidInput(format!(
                            "the extension attributes could not be serialised: {e}"
                        )),
                    ),
                },
                Err(e) => fail(env, e),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyringNative_verifyBlock<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    declared: JByteArray<'local>,
    block: JByteArray<'local>,
) -> jboolean {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jboolean> {
            let declared = match get_string(env, &declared) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let block = match get_bytes(env, &block) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            Ok(if proton::verify_block(&declared, &block).is_ok() {
                JNI_TRUE
            } else {
                JNI_FALSE
            })
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// Whether a revision's `ManifestSignature` covers the digests its blocks declare.
///
/// The digests cross as the base64 text the revision carries, one string per block, because the bytes that are signed are
/// the decoded digests concatenated in that order — a reading Proton's own clients make, so Kotlin does not assemble the
/// manifest itself.
#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyringNative_verifyManifest<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    keyring: jlong,
    signer: jlong,
    digests: JObjectArray<'local, JString<'local>>,
    signature: JByteArray<'local>,
) -> jboolean {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jboolean> {
            let signature = match get_bytes(env, &signature) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let digests = match get_strings(env, &digests) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let declared: Vec<&str> = digests.iter().map(String::as_str).collect();
            match proton::registry::call(keyring as u64, |ring| {
                ring.verify_manifest(handle_of(signer), &declared, &signature)
            }) {
                Ok(()) => Ok(JNI_TRUE),
                Err(e) => fail(env, e),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// The `XAttr` an upload commits, sealed from the attributes the caller describes.
///
/// The plaintext JSON crosses from Kotlin and the armor goes back, which is the inverse of `decryptXattr`: the envelope is
/// Proton's, so it is parsed into the same struct that reads it before anything is sealed, and a body that does not parse
/// is refused here rather than encrypted into something Proton would reject.
#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyringNative_encryptXattr<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    keyring: jlong,
    node: jlong,
    signer: jlong,
    attributes: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let attributes = match get_string(env, &attributes) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            respond_string(
                env,
                proton::registry::call(keyring as u64, |ring| {
                    let parsed: proton::ExtendedAttributes = serde_json::from_str(&attributes)
                        .map_err(|e| {
                            crate::error::CryptoError::InvalidInput(format!(
                                "the extension attributes are not the expected JSON: {e}"
                            ))
                        })?;
                    ring.encrypt_xattr(handle_of(node), handle_of(signer), &parsed)
                }),
            )
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// The identity of a node that does not exist yet: its key, the passphrase that key is locked with, and its name.
///
/// Four armors cross back as JSON and nothing else does: the passphrase is encrypted to the folder and dropped inside the
/// library, so a caller can send these values to the service and still cannot open the node it just asked for.
#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyringNative_newNode<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    keyring: jlong,
    parent: jlong,
    signer: jlong,
    name: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let name = match get_string(env, &name) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            respond_string(
                env,
                proton::registry::call(keyring as u64, |ring| {
                    ring.new_node(handle_of(parent), handle_of(signer), &name)
                        .map(|node| proton::new_node_json(&node))
                }),
            )
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// A folder's identity and the hash key its own children will be indexed under.
#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyringNative_newFolder<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    keyring: jlong,
    parent: jlong,
    signer: jlong,
    name: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let name = match get_string(env, &name) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            respond_string(
                env,
                proton::registry::call(keyring as u64, |ring| {
                    ring.new_folder(handle_of(parent), handle_of(signer), &name)
                        .map(|folder| proton::new_folder_json(&folder))
                }),
            )
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// A file's identity and the content key its blocks are encrypted with.
#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyringNative_newFile<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    keyring: jlong,
    parent: jlong,
    signer: jlong,
    name: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let name = match get_string(env, &name) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            respond_string(
                env,
                proton::registry::call(keyring as u64, |ring| {
                    ring.new_file(handle_of(parent), handle_of(signer), &name)
                        .map(|file| proton::new_file_json(&file))
                }),
            )
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// The name and passphrase of a node, re-encrypted to the folder it is moving into.
///
/// A move sends both and needs neither back: the passphrase is opened with the folder the node is leaving and sealed to
/// the folder it is entering, inside the library, so what crosses here is armor on its way to a request body.
#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyringNative_moveNode<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    keyring: jlong,
    old_parent: jlong,
    new_parent: jlong,
    signer: jlong,
    encrypted_passphrase: JByteArray<'local>,
    passphrase_signature: JByteArray<'local>,
    name: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let encrypted_passphrase = match get_bytes(env, &encrypted_passphrase) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let passphrase_signature = match get_bytes(env, &passphrase_signature) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let name = match get_string(env, &name) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            respond_string(
                env,
                proton::registry::call(keyring as u64, |ring| {
                    ring.move_node(
                        handle_of(old_parent),
                        handle_of(new_parent),
                        handle_of(signer),
                        &encrypted_passphrase,
                        &passphrase_signature,
                        &name,
                    )
                    .map(|target| proton::move_node_json(&target))
                }),
            )
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// The detached signature an upload commits: `ManifestSignature` over the digests a revision declares.
///
/// The digests cross as the base64 text the revision carries and the armor comes back as bytes, because the signature is
/// what a request body holds. What a caller never sees is the key that made it.
#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyringNative_signManifest<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    keyring: jlong,
    signer: jlong,
    digests: JObjectArray<'local, JString<'local>>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let digests = match get_strings(env, &digests) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let declared: Vec<&str> = digests.iter().map(String::as_str).collect();
            respond_string(
                env,
                proton::registry::call(keyring as u64, |ring| {
                    ring.sign_manifest(handle_of(signer), &declared)
                }),
            )
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyringNative_publicKeyArmor<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    keyring: jlong,
    handle: jlong,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            match proton::registry::call(keyring as u64, |ring| {
                ring.public_key_armor(handle_of(handle))
            }) {
                Ok(armor) => to_jbyte_array(env, &armor),
                Err(e) => fail(env, e),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyringNative_fingerprint<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    keyring: jlong,
    handle: jlong,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            match proton::registry::call(keyring as u64, |ring| ring.fingerprint(handle_of(handle)))
            {
                Ok(fingerprint) => to_jbyte_array(env, fingerprint.as_bytes()),
                Err(e) => fail(env, e),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyringNative_closeHandle<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    keyring: jlong,
    handle: jlong,
) -> jboolean {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jboolean> {
            match proton::registry::call(keyring as u64, |ring| Ok(ring.close(handle_of(handle)))) {
                Ok(closed) => Ok(if closed { JNI_TRUE } else { JNI_FALSE }),
                Err(e) => fail(env, e),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyringNative_handleCount<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    keyring: jlong,
) -> jint {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jint> {
            match proton::registry::call(keyring as u64, |ring| Ok(ring.len())) {
                Ok(count) => Ok(count as jint),
                Err(e) => fail(env, e),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// The hash Proton indexes a name by, computed with the folder's own hash key inside the crate.
#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyringNative_lookupHash<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    keyring: jlong,
    folder: jlong,
    encrypted_hash_key: JByteArray<'local>,
    name: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let encrypted_hash_key = match get_bytes(env, &encrypted_hash_key) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let name = match get_bytes(env, &name) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let name = match String::from_utf8(name) {
                Ok(value) => value,
                Err(e) => {
                    return fail(
                        env,
                        crate::error::CryptoError::InvalidInput(format!(
                            "the name is not text: {e}"
                        )),
                    )
                }
            };
            match proton::registry::call(keyring as u64, |ring| {
                ring.lookup_hash(handle_of(folder), &encrypted_hash_key, &name)
            }) {
                Ok(hash) => to_jbyte_array(env, hash.as_bytes()),
                Err(e) => fail(env, e),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// The digest a revision declares beside a block, computed over the ciphertext an upload is about to send.
///
/// The writer's half of `verifyBlock`, and answered here for the same reason it is: Proton's block digest is the SHA-256
/// of the ciphertext, which needs no key, and it belongs in the library with the crypto rather than in a Kotlin digest
/// that could disagree with the reader's.
#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyringNative_blockDigest<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    block: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let block = match get_bytes(env, &block) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            to_jbyte_array(env, proton::block_digest(&block).as_bytes())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// The plaintext digest a revision's attributes declare: the hex SHA-1 of the whole file.
#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_ProtonKeyringNative_contentDigest<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    plaintext: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let plaintext = match get_bytes(env, &plaintext) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            to_jbyte_array(env, proton::content_digest(&plaintext).as_bytes())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// The BLAKE3 streaming surface: a hash of a file that is still arriving.
///
/// A streamed copy cannot hand `blake3_hex` the whole file, so the hasher is held here and named by a handle. Nothing
/// hands out the hasher itself, and a handle that was closed is refused rather than quietly beginning a new digest.
#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_Blake3Native_blake3New<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> jlong {
    unowned_env
        .with_env(|_env| -> jni::errors::Result<jlong> { Ok(blake3_stream::create() as jlong) })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_Blake3Native_blake3Update<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
    data: JByteArray<'local>,
) -> jboolean {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jboolean> {
            let bytes = match get_bytes(env, &data) {
                Ok(value) => value,
                Err(_) => return missing_argument(env),
            };
            let updated = blake3_stream::update(handle as u64, &bytes);
            Ok(if updated { JNI_TRUE } else { JNI_FALSE })
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_Blake3Native_blake3FinishHex<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            match blake3_stream::finish_hex(handle as u64) {
                Some(hex) => to_jbyte_array(env, hex.as_bytes()),
                None => Ok(JByteArray::null()),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_Blake3Native_blake3Close<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jboolean {
    unowned_env
        .with_env(|_env| -> jni::errors::Result<jboolean> {
            Ok(if blake3_stream::close(handle as u64) {
                JNI_TRUE
            } else {
                JNI_FALSE
            })
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_Blake3Native_blake3OpenHandles<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> jint {
    unowned_env
        .with_env(|_env| -> jni::errors::Result<jint> { Ok(blake3_stream::open_handles() as jint) })
        .resolve::<ThrowRuntimeExAndDefault>()
}
