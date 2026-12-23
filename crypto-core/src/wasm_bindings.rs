use wasm_bindgen::prelude::*;

use crate::error::CryptoError;
use crate::filen;
use crate::proton;
use crate::proton::KeyHandle;
use crate::srp;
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
pub fn filen_random_alphanumeric(length: usize) -> Vec<u8> {
    filen::random_alphanumeric(length).into_bytes()
}

#[wasm_bindgen]
pub fn filen_random_hex(length: usize) -> Vec<u8> {
    filen::random_hex(length).into_bytes()
}

#[wasm_bindgen]
pub fn filen_new_uuid() -> Vec<u8> {
    vault::new_uuid().into_bytes()
}

#[wasm_bindgen]
pub fn proton_srp_login(
    password: &[u8],
    salt: &[u8],
    modulus: &[u8],
    server_ephemeral: &[u8],
    client_secret: &[u8],
) -> Result<Vec<u8>, JsError> {
    let proofs = if client_secret.is_empty() {
        srp::login(password, salt, modulus, server_ephemeral)
    } else {
        srp::login_with_secret(password, salt, modulus, server_ephemeral, client_secret)
    };
    proofs
        .map(|proofs| srp::concat_proofs(&proofs))
        .map_err(to_js_error)
}

#[wasm_bindgen]
pub fn proton_srp_server_proof_matches(expected: &[u8], received: &[u8]) -> bool {
    srp::server_proof_matches(expected, received)
}

#[wasm_bindgen]
pub fn proton_srp_modulus(armored: &[u8]) -> Result<Vec<u8>, JsError> {
    srp::modulus_from_clear_signed(armored).map_err(to_js_error)
}

#[wasm_bindgen]
pub fn proton_unlock_child_key(
    locked_key: &[u8],
    encrypted_passphrase: &[u8],
    passphrase_signature: &[u8],
    parent_locked_key: &[u8],
    parent_passphrase: &[u8],
    signer_public_key: &[u8],
) -> Result<Vec<u8>, JsError> {
    proton::unlock_child_key(
        locked_key,
        encrypted_passphrase,
        passphrase_signature,
        parent_locked_key,
        parent_passphrase,
        signer_public_key,
    )
    .map(|fingerprint| fingerprint.into_bytes())
    .map_err(to_js_error)
}

#[wasm_bindgen]
pub fn proton_decrypt_name(
    encrypted_name: &[u8],
    parent_locked_key: &[u8],
    parent_passphrase: &[u8],
    signer_public_key: &[u8],
) -> Result<Vec<u8>, JsError> {
    proton::decrypt_name(
        encrypted_name,
        parent_locked_key,
        parent_passphrase,
        signer_public_key,
    )
    .map(|name| name.into_bytes())
    .map_err(to_js_error)
}

#[wasm_bindgen]
pub fn proton_lookup_hash(name: &[u8], hash_key: &[u8]) -> Result<Vec<u8>, JsError> {
    let name = to_string(name)?;
    Ok(proton::lookup_hash(&name, hash_key).into_bytes())
}

#[wasm_bindgen]
pub fn proton_unwrap_content_key(
    content_key_packet: &[u8],
    node_locked_key: &[u8],
    node_passphrase: &[u8],
) -> Result<Vec<u8>, JsError> {
    let packet = to_string(content_key_packet)?;
    proton::unwrap_content_key(&packet, node_locked_key, node_passphrase)
        .map(|content_key| proton::content_key_json(&content_key).into_bytes())
        .map_err(to_js_error)
}

#[wasm_bindgen]
pub fn proton_decrypt_xattr(
    encrypted_xattr: &[u8],
    node_locked_key: &[u8],
    node_passphrase: &[u8],
    signer_public_key: &[u8],
) -> Result<Vec<u8>, JsError> {
    proton::ExtendedAttributes::decrypt(
        encrypted_xattr,
        node_locked_key,
        node_passphrase,
        signer_public_key,
    )
    .and_then(|attributes| {
        serde_json::to_vec(&attributes).map_err(|e| {
            CryptoError::InvalidInput(format!(
                "the extension attributes could not be serialised: {e}"
            ))
        })
    })
    .map_err(to_js_error)
}

#[wasm_bindgen]
pub fn proton_public_key_armor(locked_key: &[u8], passphrase: &[u8]) -> Result<Vec<u8>, JsError> {
    proton::public_key_armor(locked_key, passphrase).map_err(to_js_error)
}

/// One content block, decrypted with the revision's content key.
///
/// The algorithm travels beside the key for the same reason it does over JNI: the same bytes under another cipher are
/// not a key. Both packet generations Proton's clients write are accepted.
#[wasm_bindgen]
pub fn proton_decrypt_block(
    algorithm: &[u8],
    key: &[u8],
    encrypted: &[u8],
) -> Result<Vec<u8>, JsError> {
    let algorithm = to_string(algorithm)?;
    proton::decrypt_block(&content_key(algorithm, key.to_vec()), encrypted).map_err(to_js_error)
}

/// One content block, encrypted with the revision's content key.
#[wasm_bindgen]
pub fn proton_encrypt_block(
    algorithm: &[u8],
    key: &[u8],
    plaintext: &[u8],
) -> Result<Vec<u8>, JsError> {
    let algorithm = to_string(algorithm)?;
    proton::encrypt_block(&content_key(algorithm, key.to_vec()), plaintext).map_err(to_js_error)
}

fn content_key(algorithm: String, key: Vec<u8>) -> proton::ContentKey {
    proton::ContentKey {
        algorithm,
        data: zeroize::Zeroizing::new(key),
    }
}

/// The keyring over the Wasm boundary: keys are unlocked once, then named by handle.
///
/// Nothing here answers private key material. A handle means nothing outside this object, and a closed handle is
/// refused rather than naming whatever key came after it.
#[wasm_bindgen]
pub struct WasmKeyring {
    inner: crate::proton::ProtonKeyring,
}

impl Default for WasmKeyring {
    fn default() -> Self {
        Self::new()
    }
}

#[wasm_bindgen]
impl WasmKeyring {
    #[wasm_bindgen(constructor)]
    pub fn new() -> Self {
        Self {
            inner: crate::proton::ProtonKeyring::new(),
        }
    }

    pub fn unlock(&mut self, locked_key: &[u8], passphrase: &[u8]) -> Result<u64, JsError> {
        self.inner
            .unlock(locked_key, passphrase)
            .map(|handle| handle.value())
            .map_err(to_js_error)
    }

    pub fn unlock_account(
        &mut self,
        locked_key: &[u8],
        password: &[u8],
        key_salt: &[u8],
    ) -> Result<u64, JsError> {
        self.inner
            .unlock_account(locked_key, password, key_salt)
            .map(|handle| handle.value())
            .map_err(to_js_error)
    }

    pub fn unlock_address(
        &mut self,
        account: u64,
        address_key: &[u8],
        encrypted_token: &[u8],
        token_signature: &[u8],
    ) -> Result<u64, JsError> {
        self.inner
            .unlock_address(
                KeyHandle::from_value(account),
                address_key,
                encrypted_token,
                token_signature,
            )
            .map(|handle| handle.value())
            .map_err(to_js_error)
    }

    pub fn unlock_child(
        &mut self,
        parent: u64,
        locked_key: &[u8],
        encrypted_passphrase: &[u8],
        passphrase_signature: &[u8],
        signer: u64,
    ) -> Result<u64, JsError> {
        self.inner
            .unlock_child(
                KeyHandle::from_value(parent),
                locked_key,
                encrypted_passphrase,
                passphrase_signature,
                KeyHandle::from_value(signer),
            )
            .map(|handle| handle.value())
            .map_err(to_js_error)
    }

    pub fn decrypt_name(
        &self,
        parent: u64,
        encrypted_name: &[u8],
        signer: u64,
    ) -> Result<String, JsError> {
        self.inner
            .decrypt_name(
                KeyHandle::from_value(parent),
                encrypted_name,
                KeyHandle::from_value(signer),
            )
            .map_err(to_js_error)
    }

    pub fn unwrap_content_key(
        &self,
        node: u64,
        content_key_packet: &[u8],
    ) -> Result<Vec<u8>, JsError> {
        let packet = to_string(content_key_packet)?;
        self.inner
            .unwrap_content_key(KeyHandle::from_value(node), &packet)
            .map(|content_key| proton::content_key_json(&content_key).into_bytes())
            .map_err(to_js_error)
    }

    pub fn decrypt_xattr(
        &self,
        node: u64,
        encrypted_xattr: &[u8],
        signer: u64,
    ) -> Result<Vec<u8>, JsError> {
        self.inner
            .decrypt_xattr(
                KeyHandle::from_value(node),
                encrypted_xattr,
                KeyHandle::from_value(signer),
            )
            .and_then(|attributes| {
                serde_json::to_vec(&attributes).map_err(|e| {
                    CryptoError::InvalidInput(format!(
                        "the extension attributes could not be serialised: {e}"
                    ))
                })
            })
            .map_err(to_js_error)
    }

    /// Whether a revision's `ManifestSignature` covers the digests its blocks declare.
    pub fn verify_manifest(
        &self,
        signer: u64,
        digests: Vec<String>,
        signature: &[u8],
    ) -> Result<(), JsError> {
        let digests: Vec<&str> = digests.iter().map(String::as_str).collect();
        self.inner
            .verify_manifest(KeyHandle::from_value(signer), &digests, signature)
            .map_err(to_js_error)
    }

    /// The detached signature an upload commits, over the same digests.
    pub fn sign_manifest(&self, signer: u64, digests: Vec<String>) -> Result<String, JsError> {
        let digests: Vec<&str> = digests.iter().map(String::as_str).collect();
        self.inner
            .sign_manifest(KeyHandle::from_value(signer), &digests)
            .map_err(to_js_error)
    }

    /// The `XAttr` an upload commits, sealed from the attributes the caller describes.
    pub fn encrypt_xattr(
        &self,
        node: u64,
        signer: u64,
        attributes_json: &[u8],
    ) -> Result<Vec<u8>, JsError> {
        let json = to_string(attributes_json)?;
        let attributes: proton::ExtendedAttributes = serde_json::from_str(&json).map_err(|e| {
            CryptoError::InvalidInput(format!(
                "the extension attributes are not the expected JSON: {e}"
            ))
        })?;
        self.inner
            .encrypt_xattr(
                KeyHandle::from_value(node),
                KeyHandle::from_value(signer),
                &attributes,
            )
            .map(|armor| armor.into_bytes())
            .map_err(to_js_error)
    }

    /// The identity of a node that does not exist yet, as the JSON the other binding also answers.
    pub fn new_node(&self, parent: u64, signer: u64, name: &str) -> Result<String, JsError> {
        self.inner
            .new_node(
                KeyHandle::from_value(parent),
                KeyHandle::from_value(signer),
                name,
            )
            .map(|node| proton::new_node_json(&node))
            .map_err(to_js_error)
    }

    /// A folder's identity and the hash key its own children will be indexed under.
    pub fn new_folder(&self, parent: u64, signer: u64, name: &str) -> Result<String, JsError> {
        self.inner
            .new_folder(
                KeyHandle::from_value(parent),
                KeyHandle::from_value(signer),
                name,
            )
            .map(|folder| proton::new_folder_json(&folder))
            .map_err(to_js_error)
    }

    /// A file's identity and the content key its blocks are encrypted with.
    pub fn new_file(&self, parent: u64, signer: u64, name: &str) -> Result<String, JsError> {
        self.inner
            .new_file(
                KeyHandle::from_value(parent),
                KeyHandle::from_value(signer),
                name,
            )
            .map(|file| proton::new_file_json(&file))
            .map_err(to_js_error)
    }

    /// The name and passphrase of a node, re-encrypted to the folder it is moving into.
    pub fn move_node(
        &self,
        old_parent: u64,
        new_parent: u64,
        signer: u64,
        encrypted_passphrase: &[u8],
        passphrase_signature: &[u8],
        name: &str,
    ) -> Result<String, JsError> {
        self.inner
            .move_node(
                KeyHandle::from_value(old_parent),
                KeyHandle::from_value(new_parent),
                KeyHandle::from_value(signer),
                encrypted_passphrase,
                passphrase_signature,
                name,
            )
            .map(|target| proton::move_node_json(&target))
            .map_err(to_js_error)
    }

    pub fn lookup_hash(
        &self,
        folder: u64,
        encrypted_hash_key: &[u8],
        name: &str,
    ) -> Result<String, JsError> {
        self.inner
            .lookup_hash(KeyHandle::from_value(folder), encrypted_hash_key, name)
            .map_err(to_js_error)
    }

    pub fn public_key_armor(&self, handle: u64) -> Result<Vec<u8>, JsError> {
        self.inner
            .public_key_armor(KeyHandle::from_value(handle))
            .map_err(to_js_error)
    }

    pub fn fingerprint(&self, handle: u64) -> Result<String, JsError> {
        self.inner
            .fingerprint(KeyHandle::from_value(handle))
            .map_err(to_js_error)
    }

    pub fn close_handle(&mut self, handle: u64) -> bool {
        self.inner.close(KeyHandle::from_value(handle))
    }

    pub fn handle_count(&self) -> usize {
        self.inner.len()
    }
}
