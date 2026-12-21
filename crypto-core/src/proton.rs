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
//! Still missing: the share/volume keys above an address key, per-file content-key packets, and name
//! encryption with its hash.
//!
//! Unlocking is done by rPGP (`pgp`), not by a parser of our own: a secret-key packet is a format with
//! twenty years of variants (checksum types, S2K flavours, AEAD for v6) and a hand-rolled reader would
//! be a liability. What this module adds is Proton's passphrase derivation and the two rules that make
//! an unlock a *verified* unlock rather than a hopeful one: the private material has to match the
//! public key, and the key's own bindings have to verify.

use pgp::composed::{Deserializable, DetachedSignature, Message, SignedSecretKey};
use pgp::types::{KeyDetails, Password};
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
}
