//! A node's name: encrypted to its parent's key, signed by the address key in the same message, and indexed by a hash
//! that comes from the folder.
//!
//! A name and a passphrase are the two directions the same hierarchy is read in, and they differ in one detail that
//! decides where the verification goes: a name carries its signature *inside* the message, so [`decrypt_name`] verifies it
//! before the bytes are read as text, while a node passphrase is signed detached and is verified beside the decryption in
//! [`crate::proton::hierarchy`]. An unsigned name would let a server rename anything in the tree, which is why there is
//! no way to ask for one.
//!
//! The third piece is what the service indexes names by. No client ever sees a plaintext name: it stores an HMAC-SHA256
//! of it under a key of the folder's own, which is itself a message the folder's node key encrypts
//! ([`decrypt_node_secret`]). So two folders hash the same name differently and the service cannot correlate them across
//! a tree, and a client cannot search one folder with another's hash key.

use hmac::{Hmac, KeyInit, Mac};
use pgp::composed::{Message, SignedPublicKey, SignedSecretKey};
use pgp::types::Password;
use sha2::Sha256;

use crate::error::CryptoError;
use crate::proton::hierarchy::{public_key, unlocked_key};
use crate::proton::node::random_passphrase;
use crate::proton::sealed::seal_signed;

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
pub(crate) fn decrypt_name_with(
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

/// A message a node key encrypts, and nothing this side needs to verify.
///
/// A folder's `NodeHashKey` is the case: the folder's own hash key, encrypted to that folder's node key. Proton's client
/// also signs it, with the same node key that reads it, so the signature says nothing the encryption did not already say —
/// only the folder's owner holds that key, and the hash key proves nothing on its own, being just what makes two names in
/// that folder hash the same way. This reads the value and ignores the signature for exactly that reason.
pub fn decrypt_node_secret(
    encrypted: &[u8],
    node_locked_key: &[u8],
    node_passphrase: &[u8],
) -> Result<Vec<u8>, CryptoError> {
    let node = unlocked_key(node_locked_key, node_passphrase)?;
    decrypt_node_secret_with(&node, encrypted)
}

/// [`decrypt_node_secret`] with the node key already unlocked.
pub(crate) fn decrypt_node_secret_with(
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

/// Generate the hash key a folder's own children will be indexed under.
///
/// The key is 32 random bytes drawn as Proton draws a passphrase — base64 text, so that a key that has to survive being
/// read as text by every client does — and it is encrypted to the folder's *own* node key with that same key's signature
/// inside the message, which is what `generateHashKey` does. Nothing else can read it, so the signature adds no authorship:
/// it is written because Proton writes it, and [`decrypt_node_secret`] ignores it for the same reason.
pub(crate) fn new_hash_key_with(node: &SignedSecretKey) -> Result<String, CryptoError> {
    let hash_key = random_passphrase();
    seal_signed(hash_key.as_bytes(), node, node, "a folder's own hash key")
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

#[cfg(test)]
mod tests {
    use super::*;

    use base64::Engine;

    use crate::proton::fixtures;
    use crate::proton::hierarchy::public_key_armor;

    #[test]
    fn a_node_name_decrypts_and_verifies_in_the_same_call() {
        let vector = fixtures::load("name");
        let signer = public_key_armor(
            fixtures::address_of(&vector).as_bytes(),
            fixtures::text(&vector, &["address", "passphrase"]).as_bytes(),
        )
        .expect("the address key must unlock");

        for case in fixtures::nested(&vector, &["cases"]).as_array().unwrap() {
            let name = decrypt_name(
                fixtures::text(case, &["encryptedName"]).as_bytes(),
                fixtures::text(&vector, &["parent", "lockedKey"]).as_bytes(),
                fixtures::text(&vector, &["parent", "passphrase"]).as_bytes(),
                &signer,
            )
            .expect("the name must decrypt and verify");

            assert_eq!(fixtures::text(case, &["plaintext"]), name);
        }
    }

    #[test]
    fn a_name_without_a_verifying_signature_is_refused() {
        let vector = fixtures::load("name");
        let other = public_key_armor(
            fixtures::text(&vector, &["parent", "lockedKey"]).as_bytes(),
            fixtures::text(&vector, &["parent", "passphrase"]).as_bytes(),
        )
        .expect("the parent key must unlock");
        let case = &fixtures::nested(&vector, &["cases"]).as_array().unwrap()[0];

        let error = decrypt_name(
            fixtures::text(case, &["encryptedName"]).as_bytes(),
            fixtures::text(&vector, &["parent", "lockedKey"]).as_bytes(),
            fixtures::text(&vector, &["parent", "passphrase"]).as_bytes(),
            &other,
        )
        .expect_err("a name signed by another key must be refused");

        assert!(
            error.to_string().contains("not signed by the address key"),
            "the failure must name the signature: {error}"
        );
    }

    #[test]
    fn the_lookup_hash_matches_the_one_protons_hashing_produced() {
        let vector = fixtures::load("name");
        let hash_key = base64::engine::general_purpose::STANDARD
            .decode(fixtures::text(&vector, &["hashKeyBase64"]))
            .unwrap();

        for case in fixtures::nested(&vector, &["cases"]).as_array().unwrap() {
            let hash = lookup_hash(fixtures::text(case, &["plaintext"]), &hash_key);

            assert_eq!(fixtures::text(case, &["lookupHashHex"]), hash);
        }
    }

    #[test]
    fn a_folders_hash_key_decrypts_to_the_key_its_names_are_hashed_under() {
        let vector = fixtures::load("drive-tree");
        let root = &vector["nodes"][0];

        let hash_key = decrypt_node_secret(
            fixtures::text(root, &["encryptedHashKey"]).as_bytes(),
            fixtures::text(root, &["nodeKey"]).as_bytes(),
            fixtures::text(root, &["passphrase"]).as_bytes(),
        )
        .expect("the hash key must decrypt through the folder's own key");

        assert_eq!(
            fixtures::text(root, &["hashKey"]),
            String::from_utf8(hash_key).unwrap()
        );
    }

    #[test]
    fn a_secret_encrypted_to_another_folder_is_refused() {
        let vector = fixtures::load("drive-tree");
        let root = &vector["nodes"][0];
        let other = &vector["nodes"][1];

        let error = decrypt_node_secret(
            fixtures::text(root, &["encryptedHashKey"]).as_bytes(),
            fixtures::text(other, &["nodeKey"]).as_bytes(),
            fixtures::text(other, &["passphrase"]).as_bytes(),
        )
        .expect_err("only the folder it was encrypted to may read it");
        assert!(
            error.to_string().contains("not encrypted to this node key"),
            "the failure must say why: {error}"
        );
    }

    #[test]
    fn the_same_name_hashes_differently_under_a_different_folders_key() {
        let vector = fixtures::load("name");
        let hash_key = base64::engine::general_purpose::STANDARD
            .decode(fixtures::text(&vector, &["hashKeyBase64"]))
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
