//! The messages a write produces: one signed inside, one encrypted alone, and the detached signature beside either.
//!
//! Proton has two shapes for the same job, and which shape a value takes is not a matter of taste — it is what the
//! reader on the other side is written to expect. A *name* and a revision's *attributes* carry their signature inside
//! the message (`encryptAndSignArmored` in the SDK), so a reader decrypts and verifies in one pass; a *node passphrase*
//! carries its signature beside the ciphertext (`encryptAndSignDetachedArmored`), so a reader recovers the passphrase
//! first and verifies it before unlocking anything with it.
//!
//! Both are written the same way underneath: a v1 SEIPD with AES-256, uncompressed, addressed to whichever key of the
//! recipient's block can encrypt and signed by whichever key of the signer's block can sign. The packet generation is
//! deliberate. Proton's current client writes v2/AEAD when the recipient's key advertises it, and this tree writes the
//! generation every client in the field still reads; `crypto-core/tests/vectors/README.md` records which implementations
//! read back what this produces.
//!
//! Choosing a key by its own algorithm rather than attempting one and reading the failure is the point of the loop in
//! each function: a Proton node key is a signing primary with an encryption subkey, and which is which is public
//! information in the key block.

use pgp::composed::{MessageBuilder, SignedSecretKey};
use pgp::crypto::sym::SymmetricKeyAlgorithm;
use pgp::types::{EncryptionKey, KeyDetails, Password, SigningKey};

use crate::error::CryptoError;
use crate::random::os_rng;

/// Encrypt `plaintext` to `recipient`'s encryption key and sign it inside the same message with `signer`'s signing key.
pub(super) fn seal_signed(
    plaintext: &[u8],
    recipient: &SignedSecretKey,
    signer: &SignedSecretKey,
    what: &str,
) -> Result<String, CryptoError> {
    if recipient.primary_key.algorithm().can_encrypt() {
        return seal_message(
            plaintext,
            recipient.primary_key.public_key(),
            Some(signer),
            what,
        );
    }
    for subkey in &recipient.secret_subkeys {
        if subkey.key.algorithm().can_encrypt() {
            return seal_message(plaintext, subkey.key.public_key(), Some(signer), what);
        }
    }
    Err(CryptoError::InvalidInput(format!(
        "{what} cannot be sealed: the recipient's key has no key that can encrypt"
    )))
}

/// Encrypt `plaintext` to `recipient`'s encryption key into an armored message with no signature.
///
/// The passphrase's shape: the detached signature over the *plaintext* travels beside it, because a reader has to recover
/// the passphrase before it can check anything with it.
pub(super) fn seal(
    plaintext: &[u8],
    recipient: &SignedSecretKey,
    what: &str,
) -> Result<String, CryptoError> {
    if recipient.primary_key.algorithm().can_encrypt() {
        return seal_message(plaintext, recipient.primary_key.public_key(), None, what);
    }
    for subkey in &recipient.secret_subkeys {
        if subkey.key.algorithm().can_encrypt() {
            return seal_message(plaintext, subkey.key.public_key(), None, what);
        }
    }
    Err(CryptoError::InvalidInput(format!(
        "{what} cannot be sealed: the recipient's key has no key that can encrypt"
    )))
}

/// The armored detached signature `signer` makes over `data`.
///
/// Detached means the signature covers the plaintext and travels beside the ciphertext — a node passphrase's own shape,
/// and a revision's manifest. The signing key is the primary when it can sign and a signing subkey otherwise, tried in
/// that order rather than chosen from the key's flags: a key whose primary is encryption-only has one usable signer, and a
/// key that offers two is not a case this client can tell apart from the outside.
pub(super) fn detached_signature(
    data: &[u8],
    signer: &SignedSecretKey,
) -> Result<String, CryptoError> {
    if signer.primary_key.algorithm().can_sign() {
        let mut rng = os_rng();
        return sign_with(data, &signer.primary_key, &mut rng);
    }
    for subkey in &signer.secret_subkeys {
        if subkey.key.algorithm().can_sign() {
            let mut rng = os_rng();
            return sign_with(data, &subkey.key, &mut rng);
        }
    }
    Err(CryptoError::InvalidInput(
        "the key has no key that can sign, so nothing can say these bytes are its".to_string(),
    ))
}

/// One message: encrypted to `recipient`, signed inside when `signer` is given.
///
/// The value is small — a name, a passphrase, a revision's block layout — so the message is one uncompressed literal in a
/// v1 SEIPD with AES-256: the generation every client in the field reads, and the one the recorded vectors are.
fn seal_message<E: EncryptionKey>(
    plaintext: &[u8],
    recipient: &E,
    signer: Option<&SignedSecretKey>,
    what: &str,
) -> Result<String, CryptoError> {
    let mut rng = os_rng();
    let mut builder = MessageBuilder::from_bytes("", plaintext.to_vec())
        .seipd_v1(&mut rng, SymmetricKeyAlgorithm::AES256);
    builder.encrypt_to_key(&mut rng, recipient).map_err(|e| {
        CryptoError::InvalidInput(format!(
            "{what} could not be encrypted to the key it is for: {e}"
        ))
    })?;

    if let Some(signer) = signer {
        let mut signed = false;
        if signer.primary_key.algorithm().can_sign() {
            builder.sign(
                &signer.primary_key,
                Password::empty(),
                signer.primary_key.hash_alg(),
            );
            signed = true;
        }
        if !signed {
            for subkey in &signer.secret_subkeys {
                if subkey.key.algorithm().can_sign() {
                    builder.sign(&subkey.key, Password::empty(), subkey.key.hash_alg());
                    signed = true;
                    break;
                }
            }
        }
        if !signed {
            return Err(CryptoError::InvalidInput(format!(
                "{what} cannot be signed: the signing key has no key that can sign, so nothing can say these bytes are its"
            )));
        }
    }

    builder
        .to_armored_string(&mut rng, Default::default())
        .map_err(|e| CryptoError::InvalidInput(format!("{what} does not armor: {e}")))
}

fn sign_with<K: SigningKey, RNG: rand::CryptoRng + ?Sized>(
    data: &[u8],
    key: &K,
    rng: &mut RNG,
) -> Result<String, CryptoError> {
    use pgp::composed::DetachedSignature;

    let signature =
        DetachedSignature::sign_binary_data(rng, key, &Password::empty(), key.hash_alg(), data)
            .map_err(|e| {
                CryptoError::InvalidInput(format!("the bytes could not be signed: {e}"))
            })?;
    signature
        .to_armored_string(Default::default())
        .map_err(|e| CryptoError::InvalidInput(format!("the signature does not armor: {e}")))
}
