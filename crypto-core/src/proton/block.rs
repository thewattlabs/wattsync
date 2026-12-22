//! A downloaded block, checked against the digest its revision declares.
//!
//! This is the one part of Proton's block format that can be implemented from public evidence alone, and it is the
//! part that matters first: a transfer that is cut short, or a service that answers with something other than the
//! block it named, produces a file that decrypts to garbage. Proton's own client (`go-proton-api`,
//! `block_types.go`) records `Block.Hash` as "Encrypted block's sha256 hash, in base64", so the check is over the
//! bytes as they arrive, before any content key is involved.
//!
//! What is deliberately absent is the block cipher itself: the nonce and associated-data layout Proton's uploader
//! uses is not published in any client this tree could read, so it is not guessed here. A block that passes this
//! check is intact; it is not yet decrypted.

use base64::Engine;
use sha2::{Digest, Sha256};
use subtle::ConstantTimeEq;

use crate::error::CryptoError;

/// The base64 SHA-256 Proton stores beside a block, over the bytes it served.
///
/// The comparison is constant-time, and the declared value is decoded first: a digest that is not base64 is
/// malformed input rather than a mismatch, and the two are different answers to a caller deciding whether to try
/// the block again.
pub fn verify_block(declared_base64: &str, encrypted: &[u8]) -> Result<(), CryptoError> {
    let declared = base64::engine::general_purpose::STANDARD
        .decode(declared_base64.trim())
        .map_err(|e| CryptoError::InvalidInput(format!("a block digest is not base64: {e}")))?;
    let actual = Sha256::digest(encrypted);
    if bool::from(declared.ct_eq(actual.as_slice())) {
        Ok(())
    } else {
        Err(CryptoError::BlockDigestMismatch)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::Value;

    fn file() -> Value {
        serde_json::from_str(include_str!("../../tests/vectors/proton/drive/file.json")).unwrap()
    }

    fn declared(value: &Value) -> &str {
        value["Revision"]["Blocks"][0]["Hash"].as_str().unwrap()
    }

    fn encrypted(value: &Value) -> Vec<u8> {
        base64::engine::general_purpose::STANDARD
            .decode(value["BlockContent"]["0"].as_str().unwrap())
            .unwrap()
    }

    #[test]
    fn the_recorded_block_hashes_to_the_digest_its_revision_declares() {
        let file = file();

        verify_block(declared(&file), &encrypted(&file))
            .expect("the fixture's block must match its own digest");
    }

    #[test]
    fn a_block_that_was_cut_short_is_refused() {
        let file = file();
        let mut bytes = encrypted(&file);
        bytes.truncate(bytes.len() - 1);

        assert!(
            matches!(
                verify_block(declared(&file), &bytes),
                Err(CryptoError::BlockDigestMismatch)
            ),
            "a truncated block must be refused"
        );
    }

    #[test]
    fn a_block_from_another_revision_is_refused() {
        let file = file();
        let bytes = encrypted(&file);
        let elsewhere =
            base64::engine::general_purpose::STANDARD.encode(Sha256::digest(b"another block"));

        assert!(
            matches!(
                verify_block(&elsewhere, &bytes),
                Err(CryptoError::BlockDigestMismatch)
            ),
            "a digest from somewhere else must be refused"
        );
    }

    #[test]
    fn a_digest_that_is_not_base64_is_malformed_rather_than_a_mismatch() {
        let failure = verify_block("not base64 at all!", b"whatever").unwrap_err();

        assert!(
            matches!(failure, CryptoError::InvalidInput(_)),
            "a malformed declaration is not a mismatch: {failure}"
        );
    }

    #[test]
    fn a_declared_digest_of_the_wrong_length_is_refused_rather_than_truncating_the_hash() {
        let file = file();
        let bytes = encrypted(&file);
        let short = base64::engine::general_purpose::STANDARD.encode(&Sha256::digest(&bytes)[..16]);

        assert!(
            matches!(
                verify_block(&short, &bytes),
                Err(CryptoError::BlockDigestMismatch)
            ),
            "a short digest must not be read as a prefix match"
        );
    }
}
