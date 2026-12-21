//! Proton's key hierarchy, as far as unlocking runs.
//!
//! An account key (`/core/v4/keys`) and every address key under it arrive as an OpenPGP secret key
//! locked with a passphrase. What the passphrase *is* differs by level, and that is the whole of this
//! module's job so far:
//!
//! - The account key is locked with [`crate::srp::key_password`], derived from the login password and
//!   the per-key salt `/core/v4/keys/salts` returns.
//! - An address key is locked with a passphrase stored in the `Token` field of the key, itself an
//!   OpenPGP message encrypted to the account key and signed by it. That unwrapping needs message
//!   decryption and signature verification and is not implemented yet.
//!
//! Unlocking is done by rPGP (`pgp`), not by a parser of our own: a secret-key packet is a format with
//! twenty years of variants (checksum types, S2K flavours, AEAD for v6) and a hand-rolled reader would
//! be a liability. What this module adds is Proton's passphrase derivation and the two rules that make
//! an unlock a *verified* unlock rather than a hopeful one: the private material has to match the
//! public key, and the key's own bindings have to verify.

use pgp::composed::{Deserializable, SignedSecretKey};
use pgp::types::{KeyDetails, Password};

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
///
/// The bindings are verified after the passphrase is removed, so a key whose subkeys do not really
/// belong to it is refused rather than trusted.
pub fn unlock_private_key(locked_armor: &[u8], passphrase: &[u8]) -> Result<String, CryptoError> {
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

    Ok(hex::encode(key.primary_key.fingerprint().as_bytes()))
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

    #[test]
    fn something_that_is_not_an_armored_key_is_refused() {
        let error = unlock_private_key(b"-----BEGIN NOT A KEY-----", b"abc123")
            .expect_err("garbage is not a key");
        assert!(matches!(error, CryptoError::InvalidInput(_)), "{error}");
    }
}
