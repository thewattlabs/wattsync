//! Proton's key hierarchy, as far as unlocking runs.
//!
//! An account key (`/core/v4/keys`) and every address key under it arrive as an OpenPGP secret key
//! locked with a passphrase. What the passphrase *is* differs by level, and that is the whole of this
//! module's job so far:
//!
//! - The account key is locked with [`crate::srp::key_password`], derived from the login password and
//!   the per-key salt `/core/v4/keys/salts` returns.
//! - An address key is locked with a passphrase stored in the `Token` field of the key: an OpenPGP
//!   message encrypted to the account key, with a detached signature over the same passphrase. The
//!   signature is verified before the address key is unlocked, because without it a server could
//!   substitute a passphrase of its own choosing and hold the address.
//!
//! What sits above an address key is the rest of the hierarchy, and it is unlocked through the same two
//! steps as an address key rather than through a new mechanism: every share, link and node key carries a
//! passphrase encrypted to the level above it, plus a detached signature over that passphrase by the address
//! key. [`unlock_child_key`] is the composed entry point — it decrypts, verifies and unlocks in that order —
//! so a caller cannot perform the unlock while skipping the check that makes it authentic.
//!
//! Names are the other direction: [`decrypt_name`] opens a folder or file name that was encrypted to its
//! parent's key *with the signature inside the message*, and [`lookup_hash`] derives the HMAC-SHA256 the
//! service indexes a name by. A node passphrase is detached and a name is not, which is the detail that
//! decides where the verification goes in each case.
//!
//! A file's own key is the last level, and it carries two things a reader needs: the content key that encrypts
//! the file's blocks ([`unwrap_content_key`], an ECDH + AES-KW unwrap of the PKESK the link carries) and the
//! extended attributes that describe the revision ([`ExtendedAttributes::decrypt`], a JSON envelope of size, block
//! sizes and digests that the address key signs). Both take an armored *public* key, which [`public_key_armor`]
//! derives from the locked key a caller holds, because key material has no business crossing a boundary for a
//! signature check.
//!
//! Every function here that a caller outside Rust needs crosses both bindings (`jni_bindings` and
//! `wasm_bindings`, a feature each). The two halves of [`unlock_child_key`] deliberately do not: a binding for each would
//! let a caller recover a passphrase without ever verifying it, which is the check that makes the unlock authentic.
//!
//! These functions take key material per call, which is right for one unlock and wrong for a tree walk. [`ProtonKeyring`] is
//! the other shape: it keeps each unlocked key and names it by a [`KeyHandle`], so a parent is unlocked once and its
//! children are reached through it without the key travelling anywhere.
//!
//! Unlocking is done by rPGP (`pgp`), not by a parser of our own: a secret-key packet is a format with
//! twenty years of variants (checksum types, S2K flavours, AEAD for v6) and a hand-rolled reader would
//! be a liability. What this module adds is Proton's passphrase derivation and the two rules that make
//! an unlock a *verified* unlock rather than a hopeful one: the private material has to match the
//! public key, and the key's own bindings have to verify.

pub mod block;
mod keyring;

pub use block::verify_block;
pub use keyring::{registry, KeyHandle, ProtonKeyring};

use hmac::{Hmac, KeyInit, Mac};
use pgp::composed::{
    Deserializable, DetachedSignature, Message, PlainSessionKey, SignedPublicKey, SignedSecretKey,
};
use pgp::crypto::sym::SymmetricKeyAlgorithm;
use pgp::packet::{Packet, PacketParser};
use pgp::types::{DecryptionKey, EskType, KeyDetails, Password, PkeskBytes};
use serde::{Deserialize, Serialize};
use sha2::Sha256;
use std::collections::BTreeMap;
use zeroize::Zeroizing;

use crate::error::CryptoError;
use crate::srp;

/// Unlock a Proton account key with the login password and that key's salt.
///
/// Returns the key's fingerprint in hex. The unlocked key material stays in this process: the
/// fingerprint is enough to tell the caller which key it now holds, and handing an unencrypted private
/// key across JNI would put it on the JVM heap for no gain.
pub fn unlock_account_key(
    locked_armor: &[u8],
    password: &[u8],
    key_salt: &[u8],
) -> Result<String, CryptoError> {
    let key_password = srp::key_password(password, key_salt)?;
    unlock_private_key(locked_armor, &key_password)
}

/// Unlock an OpenPGP secret key with a passphrase, returning the primary key's fingerprint in hex.
pub fn unlock_private_key(locked_armor: &[u8], passphrase: &[u8]) -> Result<String, CryptoError> {
    let key = unlocked_key(locked_armor, passphrase)?;
    Ok(fingerprint(&key))
}

/// Unlock an address key by way of the passphrase the server encrypted to the account key.
///
/// `encrypted_token` is the key's `Token` field and `token_signature` its `Signature` field. The
/// signature is verified over the decrypted passphrase *before* the address key is unlocked: a server
/// that could hand over an unsigned passphrase together with a key of its own would hold the address,
/// and that signature is the only thing which stops it.
pub fn unlock_address_key(
    address_key_armor: &[u8],
    encrypted_token: &[u8],
    token_signature: &[u8],
    account_key_armor: &[u8],
    password: &[u8],
    key_salt: &[u8],
) -> Result<String, CryptoError> {
    let key = unlocked_address_key(
        address_key_armor,
        encrypted_token,
        token_signature,
        account_key_armor,
        password,
        key_salt,
    )?;
    Ok(fingerprint(&key))
}

/// The same chain as [`unlock_address_key`], answering with the unlocked key itself.
///
/// Proton's Drive SDK does not accept a fingerprint: its `UserAddressResolver` hands the decrypted
/// private key to the SDK as a `ByteArray`, so this is the one place secret key material has to cross
/// the boundary. The caller is expected to keep it in memory only and to zero it when done, which is
/// what `ProtonDecryptedAddressKeys.close` does.
pub fn unlock_address_key_armored(
    address_key_armor: &[u8],
    encrypted_token: &[u8],
    token_signature: &[u8],
    account_key_armor: &[u8],
    password: &[u8],
    key_salt: &[u8],
) -> Result<Vec<u8>, CryptoError> {
    let key = unlocked_address_key(
        address_key_armor,
        encrypted_token,
        token_signature,
        account_key_armor,
        password,
        key_salt,
    )?;
    key.to_armored_bytes(None.into()).map_err(|e| {
        CryptoError::InvalidInput(format!("the unlocked key could not be armored: {e}"))
    })
}

fn unlocked_address_key(
    address_key_armor: &[u8],
    encrypted_token: &[u8],
    token_signature: &[u8],
    account_key_armor: &[u8],
    password: &[u8],
    key_salt: &[u8],
) -> Result<SignedSecretKey, CryptoError> {
    let key_password = srp::key_password(password, key_salt)?;
    let account_key = unlocked_key(account_key_armor, &key_password)?;

    let passphrase = Zeroizing::new(decrypt_token(encrypted_token, &account_key)?);
    verify_token_signature(token_signature, &passphrase, &account_key)?;
    unlocked_key(address_key_armor, &passphrase)
}

fn decrypt_token(
    encrypted_token: &[u8],
    account_key: &SignedSecretKey,
) -> Result<Vec<u8>, CryptoError> {
    let armored = std::str::from_utf8(encrypted_token)
        .map_err(|_| CryptoError::InvalidInput("the address key token is not UTF-8".to_string()))?;
    let (message, _headers) = Message::from_string(armored).map_err(|e| {
        CryptoError::InvalidInput(format!(
            "the address key token is not an OpenPGP message: {e}"
        ))
    })?;
    let mut decrypted = message
        .decrypt(&Password::empty(), account_key)
        .map_err(|e| {
            CryptoError::Decryption(format!(
                "the address key token was not encrypted to this account key: {e}"
            ))
        })?;
    decrypted
        .as_data_vec()
        .map_err(|e| CryptoError::InvalidInput(format!("the address key token holds no data: {e}")))
}

fn verify_token_signature(
    token_signature: &[u8],
    passphrase: &[u8],
    account_key: &SignedSecretKey,
) -> Result<(), CryptoError> {
    let armored = std::str::from_utf8(token_signature).map_err(|_| {
        CryptoError::InvalidInput("the address key token signature is not UTF-8".to_string())
    })?;
    let (signature, _headers) = DetachedSignature::from_string(armored).map_err(|e| {
        CryptoError::InvalidInput(format!(
            "the address key token signature does not parse: {e}"
        ))
    })?;

    let public_key = account_key.to_public_key();
    if signature.verify(&public_key, passphrase).is_ok() {
        return Ok(());
    }
    for subkey in &public_key.public_subkeys {
        if signature.verify(subkey, passphrase).is_ok() {
            return Ok(());
        }
    }
    Err(CryptoError::InvalidInput(
        "the address key token is not signed by the account key".to_string(),
    ))
}

/// Unlock a key one level below `parent`, through its encrypted passphrase.
///
/// This is the whole of a Proton share/link/node key unlock, in the only order that is safe: decrypt the
/// passphrase with the parent key, verify the detached signature over the *recovered* passphrase against the
/// address key that signed it, and only then unlock the key. Every step is Proton's: a child key's passphrase
/// is carried in its `NodePassphrase` field and its signature in `NodePassphraseSignature`, and the signature
/// is over the plaintext passphrase rather than over the ciphertext — which is why it cannot be folded into
/// the decryption step.
///
/// `signer_public_key` is the address key in armor, public or secret; only its public half is used. The wrong
/// sharing key is caught by the decryption rather than by the signature, and the two are separate calls in the
/// vectors because they fail for different reasons.
pub fn unlock_child_key(
    locked_armor: &[u8],
    encrypted_passphrase: &[u8],
    passphrase_signature: &[u8],
    parent_locked_armor: &[u8],
    parent_passphrase: &[u8],
    signer_public_key: &[u8],
) -> Result<String, CryptoError> {
    let parent = unlocked_key(parent_locked_armor, parent_passphrase)?;
    let signer = public_key(signer_public_key)?;
    let child = unlock_child_with(
        &parent,
        locked_armor,
        encrypted_passphrase,
        passphrase_signature,
        &signer,
    )?;
    Ok(fingerprint(&child))
}

/// [`unlock_child_key`] with the parent key and the signer already parsed.
pub(super) fn unlock_child_with(
    parent: &SignedSecretKey,
    locked_armor: &[u8],
    encrypted_passphrase: &[u8],
    passphrase_signature: &[u8],
    signer: &SignedPublicKey,
) -> Result<SignedSecretKey, CryptoError> {
    let passphrase = passphrase_from_parent(parent, encrypted_passphrase)?;
    verify_signature_with(passphrase_signature, &passphrase, signer)?;
    unlocked_key(locked_armor, &passphrase)
}

/// Decrypt a child key's passphrase with the key above it.
///
/// The result is the passphrase the child key is locked with. It is returned in a [`Zeroizing`] buffer
/// because it is key material: whoever holds it holds every node below it.
pub fn decrypt_node_passphrase(
    encrypted_passphrase: &[u8],
    parent_locked_armor: &[u8],
    parent_passphrase: &[u8],
) -> Result<Zeroizing<Vec<u8>>, CryptoError> {
    let parent = unlocked_key(parent_locked_armor, parent_passphrase)?;
    passphrase_from_parent(&parent, encrypted_passphrase)
}

/// [`decrypt_node_passphrase`] with the parent key already unlocked.
pub(super) fn passphrase_from_parent(
    parent: &SignedSecretKey,
    encrypted_passphrase: &[u8],
) -> Result<Zeroizing<Vec<u8>>, CryptoError> {
    let armored = std::str::from_utf8(encrypted_passphrase).map_err(|_| {
        CryptoError::InvalidInput("the encrypted passphrase is not UTF-8".to_string())
    })?;
    let (message, _headers) = Message::from_string(armored).map_err(|e| {
        CryptoError::InvalidInput(format!("the encrypted passphrase is not a message: {e}"))
    })?;
    let mut decrypted = message.decrypt(&Password::empty(), parent).map_err(|e| {
        CryptoError::Decryption(format!(
            "the passphrase was not encrypted to this key, which means this is the wrong key for \
                 this node rather than merely the wrong passphrase: {e}"
        ))
    })?;
    let data = decrypted
        .as_data_vec()
        .map_err(|e| CryptoError::InvalidInput(format!("the passphrase holds no data: {e}")))?;
    Ok(Zeroizing::new(data))
}

/// Verify the detached signature Proton puts next to an encrypted passphrase.
///
/// The signed data is the *plaintext* passphrase, so this runs after [`decrypt_node_passphrase`] and never
/// against the ciphertext. A signature that verifies against the address key is what says the passphrase came
/// from somebody holding the address, not from whoever served the node.
pub fn verify_passphrase_signature(
    signature: &[u8],
    passphrase: &[u8],
    signer_public_key: &[u8],
) -> Result<(), CryptoError> {
    let signer = public_key(signer_public_key)?;
    verify_signature_with(signature, passphrase, &signer)
}

/// [`verify_passphrase_signature`] with the signer already parsed.
pub(super) fn verify_signature_with(
    signature: &[u8],
    passphrase: &[u8],
    signer: &SignedPublicKey,
) -> Result<(), CryptoError> {
    let armored_signature = std::str::from_utf8(signature).map_err(|_| {
        CryptoError::InvalidInput("the passphrase signature is not UTF-8".to_string())
    })?;
    let (detached, _headers) = DetachedSignature::from_string(armored_signature).map_err(|e| {
        CryptoError::InvalidInput(format!("the passphrase signature does not parse: {e}"))
    })?;

    if detached.verify(signer, passphrase).is_ok() {
        return Ok(());
    }
    for subkey in &signer.public_subkeys {
        if detached.verify(subkey, passphrase).is_ok() {
            return Ok(());
        }
    }
    Err(CryptoError::InvalidInput(
        "the passphrase is not signed by the address key this node names".to_string(),
    ))
}

/// Decrypt a node name and check the signature that travels inside it.
///
/// A name is encrypted to its parent's key and signed by the address key in the same message, so the
/// signature is verified by [`Message::verify`] before the bytes are read as text. Both halves matter: an
/// unsignatured name would let a server rename anything in the tree.
pub fn decrypt_name(
    encrypted_name: &[u8],
    parent_locked_armor: &[u8],
    parent_passphrase: &[u8],
    signer_public_key: &[u8],
) -> Result<String, CryptoError> {
    let parent = unlocked_key(parent_locked_armor, parent_passphrase)?;
    let signer = public_key(signer_public_key)?;
    decrypt_name_with(&parent, encrypted_name, &signer)
}

/// [`decrypt_name`] with the parent key and the signer already parsed.
pub(super) fn decrypt_name_with(
    parent: &SignedSecretKey,
    encrypted_name: &[u8],
    signer: &SignedPublicKey,
) -> Result<String, CryptoError> {
    let armored = std::str::from_utf8(encrypted_name)
        .map_err(|_| CryptoError::InvalidInput("the encrypted name is not UTF-8".to_string()))?;
    let (message, _headers) = Message::from_string(armored).map_err(|e| {
        CryptoError::InvalidInput(format!("the encrypted name is not a message: {e}"))
    })?;
    let mut decrypted = message.decrypt(&Password::empty(), parent).map_err(|e| {
        CryptoError::Decryption(format!("the name was not encrypted to this key: {e}"))
    })?;

    let name = decrypted
        .as_data_string()
        .map_err(|e| CryptoError::InvalidInput(format!("the name holds no text: {e}")))?;

    decrypted.verify(signer).map_err(|e| {
        CryptoError::InvalidInput(format!(
            "the name is not signed by the address key this node names: {e}"
        ))
    })?;
    Ok(name)
}

/// A message a node key encrypts, with nothing signed inside it.
///
/// A folder's `NodeHashKey` is the case: Proton encrypts the folder's own hash key to that folder's node key and signs
/// nothing, because the hash key proves nothing on its own — it is only what makes two names in that folder hash the
/// same way. So unlike a name or a passphrase there is nothing here to verify, and the check that matters is the one
/// the decryption itself performs: only the folder's key can read it.
pub fn decrypt_node_secret(
    encrypted: &[u8],
    node_locked_key: &[u8],
    node_passphrase: &[u8],
) -> Result<Vec<u8>, CryptoError> {
    let node = unlocked_key(node_locked_key, node_passphrase)?;
    decrypt_node_secret_with(&node, encrypted)
}

/// [`decrypt_node_secret`] with the node key already unlocked.
pub(super) fn decrypt_node_secret_with(
    node: &SignedSecretKey,
    encrypted: &[u8],
) -> Result<Vec<u8>, CryptoError> {
    let armored = std::str::from_utf8(encrypted)
        .map_err(|_| CryptoError::InvalidInput("the encrypted secret is not UTF-8".to_string()))?;
    let (message, _headers) = Message::from_string(armored).map_err(|e| {
        CryptoError::InvalidInput(format!("the encrypted secret is not a message: {e}"))
    })?;
    let mut decrypted = message.decrypt(&Password::empty(), node).map_err(|e| {
        CryptoError::Decryption(format!(
            "the secret was not encrypted to this node key: {e}"
        ))
    })?;
    decrypted
        .as_data_vec()
        .map_err(|e| CryptoError::InvalidInput(format!("the secret holds no data: {e}")))
}

/// The armored public key of a private key block, which is what a signature check takes.
///
/// It gets its own call because the checks beside it must not be handed key material: `decrypt_name` and
/// `ExtendedAttributes::decrypt` take an armored public key, and what a caller holds is the address key, locked.
pub fn public_key_armor(locked_armor: &[u8], passphrase: &[u8]) -> Result<Vec<u8>, CryptoError> {
    let key = unlocked_key(locked_armor, passphrase)?;
    key.to_public_key()
        .to_armored_string(Default::default())
        .map(|armor| armor.into_bytes())
        .map_err(|e| CryptoError::InvalidInput(format!("the public key does not armor: {e}")))
}

/// The HMAC-SHA256 a name is indexed by, in the hex Proton stores it as.
///
/// The key is the parent folder's `NodeHashKey` (32 random bytes, themselves encrypted to the folder key), so
/// two folders hash the same name differently and the service cannot correlate them.
pub fn lookup_hash(name: &str, hash_key: &[u8]) -> String {
    let mut mac = <Hmac<Sha256> as KeyInit>::new_from_slice(hash_key)
        .expect("HMAC accepts a key of any length");
    mac.update(name.as_bytes());
    hex::encode(mac.finalize().into_bytes())
}

/// A content key as `{"algorithm","data"}` JSON, the shape both bindings hand back.
///
/// Gated with the bindings because it exists for them: Rust callers take the `ContentKey` itself.
///
/// The bytes cannot cross a JSON string as bytes, so `data` is base64; the algorithm travels beside them because a
/// caller holding only the bytes cannot tell which cipher they are for.
#[cfg(any(feature = "jni-bindings", feature = "wasm-bindings"))]
pub(crate) fn content_key_json(content_key: &ContentKey) -> String {
    use base64::Engine;
    format!(
        "{{\"algorithm\":\"{}\",\"data\":\"{}\"}}",
        content_key.algorithm,
        base64::engine::general_purpose::STANDARD.encode(content_key.data.as_slice())
    )
}

/// The session key a file's blocks are encrypted with, and the algorithm it is for.
///
/// Kept as one value because a session key without its algorithm is not usable: the same bytes under a different
/// cipher decrypt to nonsense rather than to an error. The bytes are zeroized when this is dropped, and no
/// `Debug` prints them.
pub struct ContentKey {
    pub data: Zeroizing<Vec<u8>>,
    pub algorithm: String,
}

impl std::fmt::Debug for ContentKey {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("ContentKey")
            .field("algorithm", &self.algorithm)
            .field("length", &self.data.len())
            .finish()
    }
}

/// Unwrap the content-key packet a file link carries.
///
/// The packet is a v3 PKESK encrypted to the node key — ECDH over curve25519 for Proton's keys, with the session
/// key wrapped by AES key wrap — so this unlocks the node key first and lets the packet decryption do the
/// arithmetic. `EskType::V3_4` is what a v3 PKESK is, and the algorithm octet inside the unwrapped value is
/// checked against the key's own algorithm rather than trusted, because that octet is chosen by whoever built
/// the packet.
pub fn unwrap_content_key(
    content_key_packet_base64: &str,
    node_locked_key: &[u8],
    node_passphrase: &[u8],
) -> Result<ContentKey, CryptoError> {
    let node = unlocked_key(node_locked_key, node_passphrase)?;
    unwrap_content_key_with(&node, content_key_packet_base64)
}

/// [`unwrap_content_key`] with the node key already unlocked.
pub(super) fn unwrap_content_key_with(
    node: &SignedSecretKey,
    content_key_packet_base64: &str,
) -> Result<ContentKey, CryptoError> {
    let packet_bytes = decode_base64(content_key_packet_base64)?;
    let values = first_pkesk(&packet_bytes)?;

    let mut failure: Option<CryptoError> = None;
    let primary: &dyn DecryptionKey = &node.primary_key;
    if let Ok(session) = session_key_from(primary, &values) {
        return content_key_from(session);
    }
    for subkey in &node.secret_subkeys {
        let key: &dyn DecryptionKey = &subkey.key;
        match session_key_from(key, &values) {
            Ok(session) => return content_key_from(session),
            Err(e) => failure = Some(e),
        }
    }
    Err(failure.unwrap_or_else(|| {
        CryptoError::InvalidInput("the node key has no key that can hold a content key".to_string())
    }))
}

fn session_key_from(
    key: &dyn DecryptionKey,
    values: &PkeskBytes,
) -> Result<PlainSessionKey, CryptoError> {
    match key.decrypt(&Password::empty(), values, EskType::V3_4) {
        Ok(Ok(session)) => Ok(session),
        Ok(Err(e)) => Err(CryptoError::Decryption(format!(
            "the content key packet was not encrypted to this node key: {e}"
        ))),
        Err(e) => Err(CryptoError::Decryption(format!(
            "the content key packet could not be decrypted: {e}"
        ))),
    }
}

fn content_key_from(session: PlainSessionKey) -> Result<ContentKey, CryptoError> {
    let (sym_alg, raw) = match &session {
        PlainSessionKey::V3_4 { sym_alg, key } => (*sym_alg, key.as_ref().to_vec()),
        _ => {
            return Err(CryptoError::InvalidInput(
                "the content key packet is not a v3 PKESK".to_string(),
            ))
        }
    };
    let raw = raw.as_slice();
    let expected = sym_alg.key_size();
    let data = if raw.len() == expected {
        raw.to_vec()
    } else if raw.len() == expected + 1 && raw[0] == u8::from(sym_alg) {
        raw[1..].to_vec()
    } else {
        return Err(CryptoError::InvalidInput(format!(
            "the unwrapped content key is {} bytes, which is not the {} bytes {} needs",
            raw.len(),
            expected,
            algorithm_name(sym_alg)
        )));
    };
    Ok(ContentKey {
        data: Zeroizing::new(data),
        algorithm: algorithm_name(sym_alg).to_string(),
    })
}

fn algorithm_name(algorithm: SymmetricKeyAlgorithm) -> &'static str {
    match algorithm {
        SymmetricKeyAlgorithm::AES128 => "aes128",
        SymmetricKeyAlgorithm::AES192 => "aes192",
        SymmetricKeyAlgorithm::AES256 => "aes256",
        _ => "unsupported",
    }
}

fn first_pkesk(bytes: &[u8]) -> Result<PkeskBytes, CryptoError> {
    for packet in PacketParser::new(bytes) {
        let packet = packet.map_err(|e| {
            CryptoError::InvalidInput(format!("the content key packet does not parse: {e}"))
        })?;
        if let Packet::PublicKeyEncryptedSessionKey(pkesk) = packet {
            let values = pkesk.values().map_err(|e| {
                CryptoError::InvalidInput(format!("the content key packet holds no values: {e}"))
            })?;
            return Ok(values.clone());
        }
    }
    Err(CryptoError::InvalidInput(
        "the content key packet is not a PKESK".to_string(),
    ))
}

fn decode_base64(value: &str) -> Result<Vec<u8>, CryptoError> {
    use base64::Engine;
    base64::engine::general_purpose::STANDARD
        .decode(value.trim())
        .map_err(|e| CryptoError::InvalidInput(format!("the value is not base64: {e}")))
}

/// What a revision says about its ciphertext.
///
/// The envelope is Proton's: `{"Common": {...}}`, where `Common` carries the real modification time (the API's
/// own `ModifyTime` is the upload time), the plaintext size, the size of each block and the digests the whole
/// file is checked against. Reading it as a struct rather than as a `Value` is what makes a missing field an
/// error instead of a silent zero.
#[derive(Debug, Clone, PartialEq, Eq, Deserialize, Serialize)]
pub struct ExtendedAttributes {
    #[serde(rename = "Common")]
    pub common: ExtendedAttributesCommon,
}

#[derive(Debug, Clone, PartialEq, Eq, Deserialize, Serialize)]
pub struct ExtendedAttributesCommon {
    #[serde(rename = "ModificationTime")]
    pub modification_time: String,
    #[serde(rename = "Size")]
    pub size_bytes: i64,
    #[serde(rename = "BlockSizes")]
    pub block_sizes: Vec<i64>,
    #[serde(rename = "Digests")]
    pub digests: BTreeMap<String, String>,
}

impl ExtendedAttributes {
    /// Decrypt an `XAttr` field and check the signature that came with it.
    ///
    /// Same shape as a name — encrypted to the node key, signed by the address key in the same message — and the
    /// same reason for verifying before reading: the sizes and digests here are what a download is validated
    /// against, so an unsigned one would let a server hand over attributes of its own choosing.
    pub fn decrypt(
        encrypted_xattr: &[u8],
        node_locked_key: &[u8],
        node_passphrase: &[u8],
        signer_public_key: &[u8],
    ) -> Result<Self, CryptoError> {
        let node = unlocked_key(node_locked_key, node_passphrase)?;
        let signer = public_key(signer_public_key)?;
        Self::decrypt_with(&node, encrypted_xattr, &signer)
    }

    /// [`ExtendedAttributes::decrypt`] with the node key and the signer already parsed.
    pub(super) fn decrypt_with(
        node: &SignedSecretKey,
        encrypted_xattr: &[u8],
        signer: &SignedPublicKey,
    ) -> Result<Self, CryptoError> {
        let armored = std::str::from_utf8(encrypted_xattr).map_err(|_| {
            CryptoError::InvalidInput("the extension attributes are not UTF-8".to_string())
        })?;
        let (message, _headers) = Message::from_string(armored).map_err(|e| {
            CryptoError::InvalidInput(format!("the extension attributes are not a message: {e}"))
        })?;
        let mut decrypted = message.decrypt(&Password::empty(), node).map_err(|e| {
            CryptoError::Decryption(format!(
                "the extension attributes were not encrypted to this node key: {e}"
            ))
        })?;
        let json = decrypted.as_data_string().map_err(|e| {
            CryptoError::InvalidInput(format!("the extension attributes hold no text: {e}"))
        })?;

        decrypted.verify(signer).map_err(|e| {
            CryptoError::InvalidInput(format!(
                "the extension attributes are not signed by the address key this node names: {e}"
            ))
        })?;

        serde_json::from_str(&json).map_err(|e| {
            CryptoError::InvalidInput(format!(
                "the extension attributes are not the expected JSON: {e}"
            ))
        })
    }
}

fn public_key(armor: &[u8]) -> Result<SignedPublicKey, CryptoError> {
    let text = std::str::from_utf8(armor)
        .map_err(|_| CryptoError::InvalidInput("the signer key is not UTF-8".to_string()))?;
    if text.contains("BEGIN PGP PRIVATE KEY") {
        let (secret, _headers) = SignedSecretKey::from_string(text)
            .map_err(|e| CryptoError::InvalidInput(format!("the signer key: {e}")))?;
        return Ok(secret.to_public_key());
    }
    let (public, _headers) = SignedPublicKey::from_string(text)
        .map_err(|e| CryptoError::InvalidInput(format!("the signer key: {e}")))?;
    Ok(public)
}

pub(super) fn public_key_of(key: &SignedSecretKey) -> SignedPublicKey {
    key.to_public_key()
}

/// Parse a secret key that carries no passphrase — the form the keyring keeps.
pub(super) fn parse_unlocked(armor: &[u8]) -> Result<SignedSecretKey, CryptoError> {
    let text = std::str::from_utf8(armor)
        .map_err(|_| CryptoError::InvalidInput("the armored key is not UTF-8".to_string()))?;
    let (key, _headers) = SignedSecretKey::from_string(text)
        .map_err(|e| CryptoError::InvalidInput(format!("armored key: {e}")))?;
    key.verify_bindings().map_err(|e| {
        CryptoError::InvalidInput(format!("the key's own bindings do not verify: {e}"))
    })?;
    Ok(key)
}

/// The armor a keyring entry holds: the private key with its passphrase removed.
pub(super) fn armor_unlocked(key: &SignedSecretKey) -> Result<Vec<u8>, CryptoError> {
    key.to_armored_bytes(None.into()).map_err(|e| {
        CryptoError::InvalidInput(format!("the unlocked key could not be armored: {e}"))
    })
}

pub(super) fn fingerprint(key: &SignedSecretKey) -> String {
    hex::encode(key.primary_key.fingerprint().as_bytes())
}

/// Unlock a secret key and verify that it is internally consistent.
///
/// The bindings are verified after the passphrase is removed, so a key whose subkeys do not really
/// belong to it is refused rather than trusted.
pub(super) fn unlocked_key(
    locked_armor: &[u8],
    passphrase: &[u8],
) -> Result<SignedSecretKey, CryptoError> {
    let armored = std::str::from_utf8(locked_armor)
        .map_err(|_| CryptoError::InvalidInput("the armored key is not UTF-8".to_string()))?;
    let (mut key, _headers) = SignedSecretKey::from_string(armored)
        .map_err(|e| CryptoError::InvalidInput(format!("armored key: {e}")))?;

    let password = Password::from(passphrase);
    key.primary_key
        .remove_password(&password)
        .map_err(wrong_passphrase)?;
    for subkey in &mut key.secret_subkeys {
        subkey
            .key
            .remove_password(&password)
            .map_err(wrong_passphrase)?;
    }

    key.verify_bindings().map_err(|e| {
        CryptoError::InvalidInput(format!("the key's own bindings do not verify: {e}"))
    })?;

    Ok(key)
}

fn wrong_passphrase(error: pgp::errors::Error) -> CryptoError {
    CryptoError::Decryption(format!(
        "the key could not be unlocked, which usually means the passphrase is wrong: {error}"
    ))
}

#[cfg(test)]
mod tests {
    use super::*;
    use base64::Engine;
    use serde_json::Value;

    fn vector() -> Value {
        serde_json::from_str(include_str!("../../tests/vectors/proton/user-key.json")).unwrap()
    }

    fn field<'a>(vector: &'a Value, name: &str) -> &'a str {
        vector[name].as_str().unwrap()
    }

    fn key_salt(vector: &Value) -> Vec<u8> {
        base64::engine::general_purpose::STANDARD
            .decode(field(vector, "keySalt"))
            .unwrap()
    }

    #[test]
    fn the_key_password_matches_the_reference_derivation() {
        let vector = vector();
        let derived =
            srp::key_password(field(&vector, "password").as_bytes(), &key_salt(&vector)).unwrap();

        assert_eq!(
            field(&vector, "keyPasswordHex"),
            hex::encode(derived.as_slice()),
            "the trailing 31 bytes of the bcrypt string are the key passphrase",
        );
        assert_eq!(
            field(&vector, "keyPasswordAscii").as_bytes(),
            derived.as_slice(),
            "and they are the ASCII that Proton stores, not a digest",
        );
    }

    #[test]
    fn the_account_key_unlocks_with_the_derived_passphrase() {
        let vector = vector();
        let fingerprint = unlock_account_key(
            field(&vector, "lockedPrivateKey").as_bytes(),
            field(&vector, "password").as_bytes(),
            &key_salt(&vector),
        )
        .expect("the reference key must unlock");

        assert_eq!(field(&vector, "fingerprintHex"), fingerprint);
        assert_eq!("true", vector["checkOk"].to_string());
    }

    #[test]
    fn the_same_key_unlocks_with_the_passphrase_alone() {
        let vector = vector();
        let fingerprint = unlock_private_key(
            field(&vector, "lockedPrivateKey").as_bytes(),
            field(&vector, "keyPasswordAscii").as_bytes(),
        )
        .expect("the reference key must unlock");

        assert_eq!(field(&vector, "fingerprintHex"), fingerprint);
    }

    #[test]
    fn a_wrong_password_does_not_unlock_and_says_so() {
        let vector = vector();
        let error = unlock_account_key(
            field(&vector, "lockedPrivateKey").as_bytes(),
            b"correct horse battery staple",
            &key_salt(&vector),
        )
        .expect_err("a wrong password must not unlock the key");

        assert!(
            matches!(error, CryptoError::Decryption(_)),
            "the failure must be a decryption failure: {error}"
        );
        assert!(
            error.to_string().contains("passphrase"),
            "the message must point at the passphrase: {error}"
        );
    }

    #[test]
    fn a_salt_of_the_wrong_size_is_refused() {
        let vector = vector();
        let error = unlock_account_key(
            field(&vector, "lockedPrivateKey").as_bytes(),
            field(&vector, "password").as_bytes(),
            &[0u8; 8],
        )
        .expect_err("a short key salt is not the shape Proton sends");

        assert!(matches!(error, CryptoError::InvalidInput(_)), "{error}");
    }

    fn address_vector() -> Value {
        serde_json::from_str(include_str!("../../tests/vectors/proton/address-key.json")).unwrap()
    }

    #[test]
    fn the_address_key_unlocks_through_the_token_the_account_key_holds() {
        let vector = address_vector();
        let address = unlock_address_key(
            field(&vector, "addressKey").as_bytes(),
            field(&vector, "encryptedToken").as_bytes(),
            field(&vector, "tokenSignature").as_bytes(),
            field(&vector, "accountKey").as_bytes(),
            field(&vector, "password").as_bytes(),
            &key_salt(&vector),
        )
        .expect("the reference address key must unlock");

        assert_eq!(field(&vector, "addressFingerprint"), address);
        assert_eq!("true", vector["addressCheckOk"].to_string());
    }

    #[test]
    fn the_armored_answer_is_the_same_key_under_no_passphrase() {
        let vector = address_vector();
        let armored = unlock_address_key_armored(
            field(&vector, "addressKey").as_bytes(),
            field(&vector, "encryptedToken").as_bytes(),
            field(&vector, "tokenSignature").as_bytes(),
            field(&vector, "accountKey").as_bytes(),
            field(&vector, "password").as_bytes(),
            &key_salt(&vector),
        )
        .expect("the reference address key must unlock");

        assert!(
            armored.starts_with(b"-----BEGIN PGP PRIVATE KEY BLOCK-----"),
            "the SDK expects armored private keys"
        );
        assert_eq!(
            field(&vector, "addressFingerprint"),
            unlock_private_key(&armored, b"")
                .expect("an unencrypted key unlocks with no passphrase"),
            "the armor must carry the same key the fingerprint names"
        );
    }

    #[test]
    fn the_account_key_in_the_same_vector_still_unlocks_to_its_own_fingerprint() {
        let vector = address_vector();
        let account = unlock_account_key(
            field(&vector, "accountKey").as_bytes(),
            field(&vector, "password").as_bytes(),
            &key_salt(&vector),
        )
        .expect("the reference account key must unlock");

        assert_eq!(field(&vector, "accountFingerprint"), account);
    }

    /// The token decrypts and the address key would accept its passphrase, so the only thing that can
    /// refuse this is the signature check. That is the property worth pinning: verification comes
    /// before the unlock, not after.
    #[test]
    fn a_token_signed_over_something_else_is_refused() {
        let vector = address_vector();
        let error = unlock_address_key(
            field(&vector, "addressKey").as_bytes(),
            field(&vector, "encryptedToken").as_bytes(),
            field(&vector, "wrongSignature").as_bytes(),
            field(&vector, "accountKey").as_bytes(),
            field(&vector, "password").as_bytes(),
            &key_salt(&vector),
        )
        .expect_err("a signature over other data must not vouch for the token");

        assert!(
            error.to_string().contains("not signed by the account key"),
            "the failure must say the signature did not verify: {error}"
        );
    }

    #[test]
    fn a_token_that_is_not_a_message_is_refused() {
        let vector = address_vector();
        let error = unlock_address_key(
            field(&vector, "addressKey").as_bytes(),
            b"-----BEGIN NOT A MESSAGE-----",
            field(&vector, "tokenSignature").as_bytes(),
            field(&vector, "accountKey").as_bytes(),
            field(&vector, "password").as_bytes(),
            &key_salt(&vector),
        )
        .expect_err("garbage is not a token");

        assert!(matches!(error, CryptoError::InvalidInput(_)), "{error}");
    }

    #[test]
    fn the_wrong_account_password_stops_the_chain_at_the_account_key() {
        let vector = address_vector();
        let error = unlock_address_key(
            field(&vector, "addressKey").as_bytes(),
            field(&vector, "encryptedToken").as_bytes(),
            field(&vector, "tokenSignature").as_bytes(),
            field(&vector, "accountKey").as_bytes(),
            b"correct horse battery staple",
            &key_salt(&vector),
        )
        .expect_err("a wrong password must not reach the address key");

        assert!(
            error.to_string().contains("passphrase"),
            "the failure must name the passphrase: {error}"
        );
    }

    #[test]
    fn something_that_is_not_an_armored_key_is_refused() {
        let error = unlock_private_key(b"-----BEGIN NOT A KEY-----", b"abc123")
            .expect_err("garbage is not a key");
        assert!(matches!(error, CryptoError::InvalidInput(_)), "{error}");
    }

    fn vector_from(name: &str) -> Value {
        let text = match name {
            "share-key" => include_str!("../../tests/vectors/proton/share-key.json"),
            "link-key" => include_str!("../../tests/vectors/proton/link-key.json"),
            "node-key" => include_str!("../../tests/vectors/proton/node-key.json"),
            "name" => include_str!("../../tests/vectors/proton/name.json"),
            "content-key" => include_str!("../../tests/vectors/proton/content-key.json"),
            "drive-tree" => include_str!("../../tests/vectors/proton/drive-tree.json"),
            other => panic!("no such vector: {other}"),
        };
        serde_json::from_str(text).unwrap()
    }

    fn nested<'a>(vector: &'a Value, path: &[&str]) -> &'a Value {
        let mut node = vector;
        for key in path {
            node = &node[*key];
        }
        node
    }

    fn text<'a>(vector: &'a Value, path: &[&str]) -> &'a str {
        nested(vector, path).as_str().unwrap()
    }

    fn address_of(vector: &Value) -> &str {
        text(vector, &["address", "lockedKey"])
    }

    #[test]
    fn the_share_key_unlocks_through_its_encrypted_passphrase() {
        let vector = vector_from("share-key");
        let fingerprint = unlock_child_key(
            text(&vector, &["share", "lockedKey"]).as_bytes(),
            text(&vector, &["share", "encryptedPassphrase"]).as_bytes(),
            text(&vector, &["share", "passphraseSignature"]).as_bytes(),
            address_of(&vector).as_bytes(),
            text(&vector, &["address", "passphrase"]).as_bytes(),
            address_of(&vector).as_bytes(),
        )
        .expect("the reference share key must unlock");

        assert_eq!(text(&vector, &["share", "fingerprintHex"]), fingerprint);
    }

    #[test]
    fn the_recovered_passphrase_is_the_one_the_key_is_locked_with() {
        let vector = vector_from("share-key");
        let passphrase = decrypt_node_passphrase(
            text(&vector, &["share", "encryptedPassphrase"]).as_bytes(),
            address_of(&vector).as_bytes(),
            text(&vector, &["address", "passphrase"]).as_bytes(),
        )
        .expect("the passphrase must decrypt");

        assert_eq!(
            text(&vector, &["share", "passphrase"]).as_bytes(),
            passphrase.as_slice(),
            "the passphrase signature is over this plaintext, not over the ciphertext",
        );
    }

    #[test]
    fn a_passphrase_signed_over_something_else_is_refused() {
        let vector = vector_from("share-key");
        let error = unlock_child_key(
            text(&vector, &["share", "lockedKey"]).as_bytes(),
            text(&vector, &["share", "encryptedPassphrase"]).as_bytes(),
            text(&vector, &["share", "wrongSignature"]).as_bytes(),
            address_of(&vector).as_bytes(),
            text(&vector, &["address", "passphrase"]).as_bytes(),
            address_of(&vector).as_bytes(),
        )
        .expect_err("a signature over different data must not unlock the key");

        assert!(
            error.to_string().contains("not signed by the address key"),
            "the failure must name the signature: {error}"
        );
    }

    #[test]
    fn the_link_key_unlocks_through_the_share_key_above_it() {
        let vector = vector_from("link-key");
        let fingerprint = unlock_child_key(
            text(&vector, &["link", "lockedKey"]).as_bytes(),
            text(&vector, &["link", "encryptedPassphrase"]).as_bytes(),
            text(&vector, &["link", "passphraseSignature"]).as_bytes(),
            text(&vector, &["share", "lockedKey"]).as_bytes(),
            text(&vector, &["share", "passphrase"]).as_bytes(),
            address_of(&vector).as_bytes(),
        )
        .expect("the reference link key must unlock");

        assert_eq!(text(&vector, &["link", "fingerprintHex"]), fingerprint);
    }

    #[test]
    fn a_different_share_key_cannot_open_the_link_passphrase() {
        let vector = vector_from("link-key");
        let error = decrypt_node_passphrase(
            text(&vector, &["link", "encryptedPassphrase"]).as_bytes(),
            text(&vector, &["otherShare", "lockedKey"]).as_bytes(),
            text(&vector, &["otherShare", "passphrase"]).as_bytes(),
        )
        .expect_err("the wrong share key must not decrypt the link passphrase");

        assert!(
            matches!(error, CryptoError::Decryption(_)),
            "the refusal must be a decryption failure: {error}"
        );
    }

    #[test]
    fn the_whole_chain_unlocks_down_to_the_node_key() {
        let vector = vector_from("node-key");
        let share = unlock_child_key(
            text(&vector, &["share", "lockedKey"]).as_bytes(),
            text(&vector, &["share", "encryptedPassphrase"]).as_bytes(),
            text(&vector, &["share", "passphraseSignature"]).as_bytes(),
            address_of(&vector).as_bytes(),
            text(&vector, &["address", "passphrase"]).as_bytes(),
            address_of(&vector).as_bytes(),
        )
        .expect("the share key must unlock");
        assert_eq!(text(&vector, &["share", "fingerprintHex"]), share);

        let link = unlock_child_key(
            text(&vector, &["link", "lockedKey"]).as_bytes(),
            text(&vector, &["link", "encryptedPassphrase"]).as_bytes(),
            text(&vector, &["link", "passphraseSignature"]).as_bytes(),
            text(&vector, &["share", "lockedKey"]).as_bytes(),
            text(&vector, &["share", "passphrase"]).as_bytes(),
            address_of(&vector).as_bytes(),
        )
        .expect("the link key must unlock");

        let node = unlock_child_key(
            text(&vector, &["node", "lockedKey"]).as_bytes(),
            text(&vector, &["node", "encryptedPassphrase"]).as_bytes(),
            text(&vector, &["node", "passphraseSignature"]).as_bytes(),
            text(&vector, &["link", "lockedKey"]).as_bytes(),
            text(&vector, &["link", "passphrase"]).as_bytes(),
            address_of(&vector).as_bytes(),
        )
        .expect("the node key must unlock");

        assert_eq!(text(&vector, &["link", "fingerprintHex"]), link);
        assert_eq!(text(&vector, &["node", "fingerprintHex"]), node);
    }

    #[test]
    fn a_node_name_decrypts_and_verifies_in_the_same_call() {
        let vector = vector_from("name");
        let signer = {
            let key = unlocked_key(
                address_of(&vector).as_bytes(),
                text(&vector, &["address", "passphrase"]).as_bytes(),
            )
            .expect("the address key must unlock");
            key.to_public_key()
                .to_armored_string(Default::default())
                .expect("the public key must armor")
        };

        for case in nested(&vector, &["cases"]).as_array().unwrap() {
            let name = decrypt_name(
                text(case, &["encryptedName"]).as_bytes(),
                text(&vector, &["parent", "lockedKey"]).as_bytes(),
                text(&vector, &["parent", "passphrase"]).as_bytes(),
                signer.as_bytes(),
            )
            .expect("the name must decrypt and verify");

            assert_eq!(text(case, &["plaintext"]), name);
        }
    }

    #[test]
    fn a_name_without_a_verifying_signature_is_refused() {
        let vector = vector_from("name");
        let other = {
            let key = unlocked_key(
                text(&vector, &["parent", "lockedKey"]).as_bytes(),
                text(&vector, &["parent", "passphrase"]).as_bytes(),
            )
            .expect("the parent key must unlock");
            key.to_public_key()
                .to_armored_string(Default::default())
                .expect("the public key must armor")
        };
        let case = &nested(&vector, &["cases"]).as_array().unwrap()[0];

        let error = decrypt_name(
            text(case, &["encryptedName"]).as_bytes(),
            text(&vector, &["parent", "lockedKey"]).as_bytes(),
            text(&vector, &["parent", "passphrase"]).as_bytes(),
            other.as_bytes(),
        )
        .expect_err("a name signed by another key must be refused");

        assert!(
            error.to_string().contains("not signed by the address key"),
            "the failure must name the signature: {error}"
        );
    }

    #[test]
    fn the_lookup_hash_matches_the_one_protons_hashing_produced() {
        let vector = vector_from("name");
        let hash_key = base64::engine::general_purpose::STANDARD
            .decode(text(&vector, &["hashKeyBase64"]))
            .unwrap();

        for case in nested(&vector, &["cases"]).as_array().unwrap() {
            let hash = lookup_hash(text(case, &["plaintext"]), &hash_key);

            assert_eq!(text(case, &["lookupHashHex"]), hash);
        }
    }

    fn content_key_vector() -> Value {
        vector_from("content-key")
    }

    fn xattr_vector() -> Value {
        serde_json::from_str(include_str!("../../tests/vectors/proton/xattr.json")).unwrap()
    }

    fn signer_of(vector: &Value) -> String {
        let key = unlocked_key(
            text(vector, &["address", "lockedKey"]).as_bytes(),
            text(vector, &["address", "passphrase"]).as_bytes(),
        )
        .expect("the address key must unlock");
        key.to_public_key()
            .to_armored_string(Default::default())
            .expect("the public key must armor")
    }

    #[test]
    fn a_folders_hash_key_decrypts_to_the_key_its_names_are_hashed_under() {
        let vector = vector_from("drive-tree");
        let root = &vector["nodes"][0];

        let hash_key = decrypt_node_secret(
            text(root, &["encryptedHashKey"]).as_bytes(),
            text(root, &["nodeKey"]).as_bytes(),
            text(root, &["passphrase"]).as_bytes(),
        )
        .expect("the hash key must decrypt through the folder's own key");

        assert_eq!(
            text(root, &["hashKey"]),
            String::from_utf8(hash_key).unwrap()
        );
    }

    #[test]
    fn a_secret_encrypted_to_another_folder_is_refused() {
        let vector = vector_from("drive-tree");
        let root = &vector["nodes"][0];
        let other = &vector["nodes"][1];

        let error = decrypt_node_secret(
            text(root, &["encryptedHashKey"]).as_bytes(),
            text(other, &["nodeKey"]).as_bytes(),
            text(other, &["passphrase"]).as_bytes(),
        )
        .expect_err("only the folder it was encrypted to may read it");
        assert!(
            error.to_string().contains("not encrypted to this node key"),
            "the failure must say why: {error}"
        );
    }

    #[test]
    fn a_public_key_armors_from_the_private_one_it_belongs_to() {
        let vector = vector_from("name");
        let armor = public_key_armor(
            text(&vector, &["address", "lockedKey"]).as_bytes(),
            text(&vector, &["address", "passphrase"]).as_bytes(),
        )
        .expect("the address key must unlock");

        assert_eq!(signer_of(&vector), String::from_utf8(armor).unwrap());
    }

    #[test]
    fn a_content_key_packet_unwraps_to_the_session_key_it_wraps() {
        let vector = content_key_vector();
        let content_key = unwrap_content_key(
            text(&vector, &["contentKeyPacket"]),
            text(&vector, &["node", "lockedKey"]).as_bytes(),
            text(&vector, &["node", "passphrase"]).as_bytes(),
        )
        .expect("the reference content key packet must unwrap");

        assert_eq!(
            text(&vector, &["sessionKeyHex"]),
            hex::encode(content_key.data.as_slice()),
            "the unwrapped session key is the one Proton wrapped",
        );
        assert_eq!(
            text(&vector, &["sessionKeyAlgorithm"]),
            content_key.algorithm
        );
    }

    #[test]
    fn a_content_key_debug_line_does_not_print_the_key() {
        let vector = content_key_vector();
        let content_key = unwrap_content_key(
            text(&vector, &["contentKeyPacket"]),
            text(&vector, &["node", "lockedKey"]).as_bytes(),
            text(&vector, &["node", "passphrase"]).as_bytes(),
        )
        .unwrap();

        let printed = format!("{content_key:?}");
        let key_hex = hex::encode(content_key.data.as_slice());

        assert!(printed.contains("aes256"), "{printed}");
        assert!(
            !printed.contains(&key_hex[..8]),
            "the debug line printed the key: {printed}"
        );
    }

    #[test]
    fn a_content_key_packet_needs_the_key_it_was_encrypted_to() {
        let other = vector_from("share-key");
        let error = unwrap_content_key(
            text(&content_key_vector(), &["contentKeyPacket"]),
            text(&other, &["share", "lockedKey"]).as_bytes(),
            text(&other, &["share", "passphrase"]).as_bytes(),
        )
        .expect_err("a different node key must not unwrap the packet");

        assert!(
            error.to_string().contains("not encrypted to this node key")
                || error.to_string().contains("could not be decrypted"),
            "the failure must say the packet was not for this key: {error}"
        );
    }

    #[test]
    fn something_that_is_not_a_key_packet_is_refused() {
        let vector = content_key_vector();
        let error = unwrap_content_key(
            "bm90IGEgcGFja2V0",
            text(&vector, &["node", "lockedKey"]).as_bytes(),
            text(&vector, &["node", "passphrase"]).as_bytes(),
        )
        .expect_err("plain text is not a PKESK");

        assert!(matches!(error, CryptoError::InvalidInput(_)), "{error}");
    }

    #[test]
    fn the_extension_attributes_decrypt_into_the_values_proton_wrote() {
        let vector = xattr_vector();
        let signer = signer_of(&vector);
        let attributes = ExtendedAttributes::decrypt(
            text(&vector, &["matching", "encryptedXattr"]).as_bytes(),
            text(&vector, &["node", "lockedKey"]).as_bytes(),
            text(&vector, &["node", "passphrase"]).as_bytes(),
            signer.as_bytes(),
        )
        .expect("the reference attributes must decrypt and verify");

        assert_eq!(
            text(&vector, &["matching", "modificationTime"]),
            attributes.common.modification_time
        );
        assert_eq!(
            nested(&vector, &["matching", "sizeBytes"])
                .as_i64()
                .unwrap(),
            attributes.common.size_bytes
        );
        let sizes: Vec<i64> = nested(&vector, &["matching", "blockSizes"])
            .as_array()
            .unwrap()
            .iter()
            .map(|value| value.as_i64().unwrap())
            .collect();
        assert_eq!(sizes, attributes.common.block_sizes);
        assert_eq!(
            text(&vector, &["matching", "digests", "SHA1"]),
            attributes.common.digests["SHA1"]
        );
    }

    #[test]
    fn attributes_that_disagree_with_the_blocks_are_still_read() {
        let vector = xattr_vector();
        let signer = signer_of(&vector);
        let attributes = ExtendedAttributes::decrypt(
            text(&vector, &["mismatching", "encryptedXattr"]).as_bytes(),
            text(&vector, &["node", "lockedKey"]).as_bytes(),
            text(&vector, &["node", "passphrase"]).as_bytes(),
            signer.as_bytes(),
        )
        .expect("a revision that disagrees with its blocks is still a well-formed answer");

        assert_eq!(12, attributes.common.size_bytes);
        assert_ne!(
            attributes.common.digests["SHA1"],
            text(&vector, &["matching", "digests", "SHA1"]),
            "the fixture's mismatching case must actually differ",
        );
    }

    #[test]
    fn attributes_signed_by_another_key_are_refused() {
        let vector = xattr_vector();
        let other = signer_of(&vector_from("name"));
        let error = ExtendedAttributes::decrypt(
            text(&vector, &["matching", "encryptedXattr"]).as_bytes(),
            text(&vector, &["node", "lockedKey"]).as_bytes(),
            text(&vector, &["node", "passphrase"]).as_bytes(),
            other.as_bytes(),
        )
        .expect_err("attributes signed by another key must be refused");

        assert!(
            error.to_string().contains("not signed by the address key"),
            "the failure must name the signature: {error}"
        );
    }

    #[test]
    fn the_same_name_hashes_differently_under_a_different_folders_key() {
        let vector = vector_from("name");
        let hash_key = base64::engine::general_purpose::STANDARD
            .decode(text(&vector, &["hashKeyBase64"]))
            .unwrap();
        let mut other_key = hash_key.clone();
        other_key[0] ^= 1;

        assert_ne!(
            lookup_hash("root", &hash_key),
            lookup_hash("root", &other_key),
            "two folders must not hash the same name the same way",
        );
    }
}
