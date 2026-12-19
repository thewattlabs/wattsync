use jni::objects::{JByteArray, JClass};
use jni::sys::jbyteArray;
use jni::JNIEnv;
use zeroize::Zeroize;

use crate::kdf::{derive_scrypt, ScryptConfig};
use crate::names::NameCipher;

fn to_jbyte_array(env: &mut JNIEnv, bytes: &[u8]) -> jbyteArray {
    match env.byte_array_from_slice(bytes) {
        Ok(array) => array.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_CryptoCore_deriveScrypt(
    mut env: JNIEnv,
    _class: JClass,
    passphrase: JByteArray,
    salt: JByteArray,
    log_n: i32,
    r: i32,
    p: i32,
) -> jbyteArray {
    let mut passphrase = match env.convert_byte_array(&passphrase) {
        Ok(bytes) => bytes,
        Err(_) => return std::ptr::null_mut(),
    };
    let salt = match env.convert_byte_array(&salt) {
        Ok(bytes) => bytes,
        Err(_) => return std::ptr::null_mut(),
    };
    let config = ScryptConfig {
        log_n: log_n as u8,
        r: r as u32,
        p: p as u32,
    };
    let result = derive_scrypt(&passphrase, &salt, &config);
    passphrase.zeroize();
    match result {
        Ok(kek) => to_jbyte_array(&mut env, &kek.0),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_CryptoCore_encryptName(
    mut env: JNIEnv,
    _class: JClass,
    key: JByteArray,
    plaintext: JByteArray,
) -> jbyteArray {
    let key = match env.convert_byte_array(&key) {
        Ok(bytes) => bytes,
        Err(_) => return std::ptr::null_mut(),
    };
    let plaintext = match env.convert_byte_array(&plaintext) {
        Ok(bytes) => bytes,
        Err(_) => return std::ptr::null_mut(),
    };
    let result = NameCipher::new(&key).and_then(|cipher| cipher.encrypt_name(&plaintext));
    match result {
        Ok(ciphertext) => to_jbyte_array(&mut env, &ciphertext),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_wattsync_crypto_CryptoCore_decryptName(
    mut env: JNIEnv,
    _class: JClass,
    key: JByteArray,
    ciphertext: JByteArray,
) -> jbyteArray {
    let key = match env.convert_byte_array(&key) {
        Ok(bytes) => bytes,
        Err(_) => return std::ptr::null_mut(),
    };
    let ciphertext = match env.convert_byte_array(&ciphertext) {
        Ok(bytes) => bytes,
        Err(_) => return std::ptr::null_mut(),
    };
    let result = NameCipher::new(&key).and_then(|cipher| cipher.decrypt_name(&ciphertext));
    match result {
        Ok(plaintext) => to_jbyte_array(&mut env, &plaintext),
        Err(_) => std::ptr::null_mut(),
    }
}
