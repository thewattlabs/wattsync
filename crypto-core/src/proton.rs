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
//! Still missing: per-file content-key packets (the ECDH + AES-KW unwrap of the PKESK a file carries) and
//! extended attributes.
//!
//! Unlocking is done by rPGP (`pgp`), not by a parser of our own: a secret-key packet is a format with
//! twenty years of variants (checksum types, S2K flavours, AEAD for v6) and a hand-rolled reader would
//! be a liability. What this module adds is Proton's passphrase derivation and the two rules that make
//! an unlock a *verified* unlock rather than a hopeful one: the private material has to match the
//! public key, and the key's own bindings have to verify.

use hmac::{Hmac, KeyInit, Mac};
use pgp::composed::{Deserializable, DetachedSignature, Message, SignedPublicKey, SignedSecretKey};
use pgp::types::{KeyDetails, Password};
use sha2::Sha256;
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
    let passphrase =
        decrypt_node_passphrase(encrypted_passphrase, parent_locked_armor, parent_passphrase)?;
    verify_passphrase_signature(passphrase_signature, &passphrase, signer_public_key)?;
    unlock_private_key(locked_armor, &passphrase)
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
    let armored = std::str::from_utf8(encrypted_passphrase).map_err(|_| {
        CryptoError::InvalidInput("the encrypted passphrase is not UTF-8".to_string())
    })?;
    let (message, _headers) = Message::from_string(armored).map_err(|e| {
        CryptoError::InvalidInput(format!("the encrypted passphrase is not a message: {e}"))
    })?;
    let mut decrypted = message.decrypt(&Password::empty(), &parent).map_err(|e| {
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
    let armored_signature = std::str::from_utf8(signature).map_err(|_| {
        CryptoError::InvalidInput("the passphrase signature is not UTF-8".to_string())
    })?;
    let (detached, _headers) = DetachedSignature::from_string(armored_signature).map_err(|e| {
        CryptoError::InvalidInput(format!("the passphrase signature does not parse: {e}"))
    })?;
    let signer = public_key(signer_public_key)?;

    if detached.verify(&signer, passphrase).is_ok() {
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
    let armored = std::str::from_utf8(encrypted_name)
        .map_err(|_| CryptoError::InvalidInput("the encrypted name is not UTF-8".to_string()))?;
    let (message, _headers) = Message::from_string(armored).map_err(|e| {
        CryptoError::InvalidInput(format!("the encrypted name is not a message: {e}"))
    })?;
    let mut decrypted = message.decrypt(&Password::empty(), &parent).map_err(|e| {
        CryptoError::Decryption(format!("the name was not encrypted to this key: {e}"))
    })?;

    let name = decrypted
        .as_data_string()
        .map_err(|e| CryptoError::InvalidInput(format!("the name holds no text: {e}")))?;

    let signer = public_key(signer_public_key)?;
    decrypted.verify(&signer).map_err(|e| {
        CryptoError::InvalidInput(format!(
            "the name is not signed by the address key this node names: {e}"
        ))
    })?;
    Ok(name)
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

fn fingerprint(key: &SignedSecretKey) -> String {
    hex::encode(key.primary_key.fingerprint().as_bytes())
}

/// Unlock a secret key and verify that it is internally consistent.
///
/// The bindings are verified after the passphrase is removed, so a key whose subkeys do not really
/// belong to it is refused rather than trusted.
fn unlocked_key(locked_armor: &[u8], passphrase: &[u8]) -> Result<SignedSecretKey, CryptoError> {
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
        serde_json::from_str(include_str!("../tests/vectors/proton/user-key.json")).unwrap()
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
        serde_json::from_str(include_str!("../tests/vectors/proton/address-key.json")).unwrap()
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
            "share-key" => include_str!("../tests/vectors/proton/share-key.json"),
            "link-key" => include_str!("../tests/vectors/proton/link-key.json"),
            "node-key" => include_str!("../tests/vectors/proton/node-key.json"),
            "name" => include_str!("../tests/vectors/proton/name.json"),
            "content-key" => include_str!("../tests/vectors/proton/content-key.json"),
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
