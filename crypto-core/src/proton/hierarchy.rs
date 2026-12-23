//! A Proton key chain, unlocked one level at a time.
//!
//! Two shapes of unlock live here and they are the same two steps in the same order: decrypt the passphrase with the key
//! above, verify the detached signature over that *recovered* passphrase, and only then unlock the key itself.
//!
//! - An address key is unlocked through the `Token` its account key holds ([`unlock_address_with`]): the token is a
//!   message encrypted to the account key, and the `Signature` beside it is the account key's over the passphrase it
//!   yields. The two halves are private for that reason — a caller that could recover the passphrase without ever
//!   verifying the signature would have exactly what the signature exists to prevent.
//! - A share, link or node key is unlocked through the passphrase of the level above ([`unlock_child_key`]), which is
//!   the composed entry point so that no caller can unlock while skipping the verification.
//!
//! [`detached_signature_verifies`] is the one loop the three detached signatures in this tree share (an address key's
//! token, a node's passphrase, a revision's manifest over in [`crate::proton::manifest`]), because Proton signs with a
//! subkey and every check has to look there. It answers *whether*, and each caller words the refusal for the value it
//! stands behind.
//!
//! A key is unlocked only after its own bindings verify ([`unlocked_key`]): a secret key whose subkeys do not belong to
//! it is refused rather than trusted. Nothing here returns key material to a caller that did not already hold it, and
//! [`public_key_armor`] exists so that a signature check takes a public key rather than the private one it came from.

use pgp::composed::{Deserializable, DetachedSignature, Message, SignedPublicKey, SignedSecretKey};
use pgp::types::{KeyDetails, Password};
use zeroize::Zeroizing;

use crate::error::CryptoError;

/// The chain an address key is unlocked by, with both keys already parsed.
///
/// The account key is the parent and the signer at once: the address key's passphrase is carried in a
/// `Token` encrypted *to* the account key, and the detached `Signature` beside it is the account key's
/// over that passphrase. So the passphrase is recovered first, the signature over it verified second,
/// and the address key unlocked third — in that order, because a server that could hand over a
/// passphrase it chose together with a key of its choosing would hold the address.
///
/// [`decrypt_token`] and [`verify_token_signature`] stay private for the same reason they are two
/// halves of this one call: a caller that could recover the passphrase without ever verifying the
/// signature would have exactly what the signature exists to prevent.
pub(crate) fn unlock_address_with(
    account_key: &SignedSecretKey,
    address_key_armor: &[u8],
    encrypted_token: &[u8],
    token_signature: &[u8],
) -> Result<SignedSecretKey, CryptoError> {
    let passphrase = Zeroizing::new(decrypt_token(encrypted_token, account_key)?);
    verify_token_signature(token_signature, &passphrase, account_key)?;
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
    let account_public_key = account_key.to_public_key();
    if detached_signature_verifies(
        token_signature,
        passphrase,
        &account_public_key,
        "the address key token signature",
    )? {
        return Ok(());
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
pub(crate) fn unlock_child_with(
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
    if detached_signature_verifies(signature, passphrase, signer, "the passphrase signature")? {
        return Ok(());
    }
    Err(CryptoError::InvalidInput(
        "the passphrase is not signed by the address key this node names".to_string(),
    ))
}

/// Whether a detached signature over `data` was made by `signer` or one of its subkeys.
///
/// Detached signatures arrive in three places — an address key's token, a node's passphrase and a revision's manifest —
/// and they are verified here once so that all three check the signer's subkeys, which is where Proton puts the key that
/// actually signs. `what` names the signature in a parse error, because a malformed signature and a signature by the
/// wrong key are different answers: the first is input this client cannot read, the second is a refusal, and each caller
/// words the refusal for the value it stands behind. An answer of `Ok(false)` is therefore the second case, not an error.
pub(crate) fn detached_signature_verifies(
    armored_signature: &[u8],
    data: &[u8],
    signer: &SignedPublicKey,
    what: &str,
) -> Result<bool, CryptoError> {
    let armored = std::str::from_utf8(armored_signature)
        .map_err(|_| CryptoError::InvalidInput(format!("{what} is not UTF-8")))?;
    let (detached, _headers) = DetachedSignature::from_string(armored)
        .map_err(|e| CryptoError::InvalidInput(format!("{what} does not parse: {e}")))?;

    if detached.verify(signer, data).is_ok() {
        return Ok(true);
    }
    for subkey in &signer.public_subkeys {
        if detached.verify(subkey, data).is_ok() {
            return Ok(true);
        }
    }
    Ok(false)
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

pub(crate) fn public_key(armor: &[u8]) -> Result<SignedPublicKey, CryptoError> {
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

pub(crate) fn public_key_of(key: &SignedSecretKey) -> SignedPublicKey {
    key.to_public_key()
}

/// Parse a secret key that carries no passphrase — the form the keyring keeps.
pub(crate) fn parse_unlocked(armor: &[u8]) -> Result<SignedSecretKey, CryptoError> {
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
pub(crate) fn armor_unlocked(key: &SignedSecretKey) -> Result<Vec<u8>, CryptoError> {
    key.to_armored_bytes(None.into()).map_err(|e| {
        CryptoError::InvalidInput(format!("the unlocked key could not be armored: {e}"))
    })
}

pub(crate) fn fingerprint(key: &SignedSecretKey) -> String {
    hex::encode(key.primary_key.fingerprint().as_bytes())
}

/// Unlock a secret key and verify that it is internally consistent.
///
/// The bindings are verified after the passphrase is removed, so a key whose subkeys do not really
/// belong to it is refused rather than trusted.
pub(crate) fn unlocked_key(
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

    use crate::proton::fixtures;
    use crate::srp;

    fn user_key() -> Value {
        fixtures::load("user-key")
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
        let vector = user_key();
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
    fn the_share_key_unlocks_through_its_encrypted_passphrase() {
        let vector = fixtures::load("share-key");
        let fingerprint = unlock_child_key(
            fixtures::text(&vector, &["share", "lockedKey"]).as_bytes(),
            fixtures::text(&vector, &["share", "encryptedPassphrase"]).as_bytes(),
            fixtures::text(&vector, &["share", "passphraseSignature"]).as_bytes(),
            fixtures::address_of(&vector).as_bytes(),
            fixtures::text(&vector, &["address", "passphrase"]).as_bytes(),
            fixtures::address_of(&vector).as_bytes(),
        )
        .expect("the reference share key must unlock");

        assert_eq!(
            fixtures::text(&vector, &["share", "fingerprintHex"]),
            fingerprint
        );
    }

    #[test]
    fn the_recovered_passphrase_is_the_one_the_key_is_locked_with() {
        let vector = fixtures::load("share-key");
        let passphrase = decrypt_node_passphrase(
            fixtures::text(&vector, &["share", "encryptedPassphrase"]).as_bytes(),
            fixtures::address_of(&vector).as_bytes(),
            fixtures::text(&vector, &["address", "passphrase"]).as_bytes(),
        )
        .expect("the passphrase must decrypt");

        assert_eq!(
            fixtures::text(&vector, &["share", "passphrase"]).as_bytes(),
            passphrase.as_slice(),
            "the passphrase signature is over this plaintext, not over the ciphertext",
        );
    }

    #[test]
    fn a_passphrase_signed_over_something_else_is_refused() {
        let vector = fixtures::load("share-key");
        let error = unlock_child_key(
            fixtures::text(&vector, &["share", "lockedKey"]).as_bytes(),
            fixtures::text(&vector, &["share", "encryptedPassphrase"]).as_bytes(),
            fixtures::text(&vector, &["share", "wrongSignature"]).as_bytes(),
            fixtures::address_of(&vector).as_bytes(),
            fixtures::text(&vector, &["address", "passphrase"]).as_bytes(),
            fixtures::address_of(&vector).as_bytes(),
        )
        .expect_err("a signature over different data must not unlock the key");

        assert!(
            error.to_string().contains("not signed by the address key"),
            "the failure must name the signature: {error}"
        );
    }

    #[test]
    fn the_link_key_unlocks_through_the_share_key_above_it() {
        let vector = fixtures::load("link-key");
        let fingerprint = unlock_child_key(
            fixtures::text(&vector, &["link", "lockedKey"]).as_bytes(),
            fixtures::text(&vector, &["link", "encryptedPassphrase"]).as_bytes(),
            fixtures::text(&vector, &["link", "passphraseSignature"]).as_bytes(),
            fixtures::text(&vector, &["share", "lockedKey"]).as_bytes(),
            fixtures::text(&vector, &["share", "passphrase"]).as_bytes(),
            fixtures::address_of(&vector).as_bytes(),
        )
        .expect("the reference link key must unlock");

        assert_eq!(
            fixtures::text(&vector, &["link", "fingerprintHex"]),
            fingerprint
        );
    }

    #[test]
    fn a_different_share_key_cannot_open_the_link_passphrase() {
        let vector = fixtures::load("link-key");
        let error = decrypt_node_passphrase(
            fixtures::text(&vector, &["link", "encryptedPassphrase"]).as_bytes(),
            fixtures::text(&vector, &["otherShare", "lockedKey"]).as_bytes(),
            fixtures::text(&vector, &["otherShare", "passphrase"]).as_bytes(),
        )
        .expect_err("the wrong share key must not decrypt the link passphrase");

        assert!(
            matches!(error, CryptoError::Decryption(_)),
            "the refusal must be a decryption failure: {error}"
        );
    }

    #[test]
    fn the_whole_chain_unlocks_down_to_the_node_key() {
        let vector = fixtures::load("node-key");
        let share = unlock_child_key(
            fixtures::text(&vector, &["share", "lockedKey"]).as_bytes(),
            fixtures::text(&vector, &["share", "encryptedPassphrase"]).as_bytes(),
            fixtures::text(&vector, &["share", "passphraseSignature"]).as_bytes(),
            fixtures::address_of(&vector).as_bytes(),
            fixtures::text(&vector, &["address", "passphrase"]).as_bytes(),
            fixtures::address_of(&vector).as_bytes(),
        )
        .expect("the share key must unlock");
        assert_eq!(fixtures::text(&vector, &["share", "fingerprintHex"]), share);

        let link = unlock_child_key(
            fixtures::text(&vector, &["link", "lockedKey"]).as_bytes(),
            fixtures::text(&vector, &["link", "encryptedPassphrase"]).as_bytes(),
            fixtures::text(&vector, &["link", "passphraseSignature"]).as_bytes(),
            fixtures::text(&vector, &["share", "lockedKey"]).as_bytes(),
            fixtures::text(&vector, &["share", "passphrase"]).as_bytes(),
            fixtures::address_of(&vector).as_bytes(),
        )
        .expect("the link key must unlock");

        let node = unlock_child_key(
            fixtures::text(&vector, &["node", "lockedKey"]).as_bytes(),
            fixtures::text(&vector, &["node", "encryptedPassphrase"]).as_bytes(),
            fixtures::text(&vector, &["node", "passphraseSignature"]).as_bytes(),
            fixtures::text(&vector, &["link", "lockedKey"]).as_bytes(),
            fixtures::text(&vector, &["link", "passphrase"]).as_bytes(),
            fixtures::address_of(&vector).as_bytes(),
        )
        .expect("the node key must unlock");

        assert_eq!(fixtures::text(&vector, &["link", "fingerprintHex"]), link);
        assert_eq!(fixtures::text(&vector, &["node", "fingerprintHex"]), node);
    }

    #[test]
    fn a_public_key_armors_from_the_private_one_it_belongs_to() {
        let vector = fixtures::load("name");
        let armor = public_key_armor(
            fixtures::text(&vector, &["address", "lockedKey"]).as_bytes(),
            fixtures::text(&vector, &["address", "passphrase"]).as_bytes(),
        )
        .expect("the address key must unlock");

        assert_eq!(
            fixtures::signer_of(&vector),
            String::from_utf8(armor).unwrap()
        );
    }
}
