//! What a revision says about its ciphertext, and the signature that makes it the owner's word.
//!
//! The envelope is Proton's: `{"Common": {...}}`, where `Common` carries the file's *real* modification time — the API's
//! own `ModifyTime` is the upload time — the plaintext size, the size of each block and the digests the whole file is
//! checked against. Reading it as a struct rather than as a `Value` is what makes a missing field an error instead of a
//! silent zero, and the digests and sizes here are what a download is validated against.
//!
//! It is read the same way a name is: encrypted to the node key, signed by the address key *inside* the same message, and
//! verified before the values are used. An unsigned XAttr would let a server hand over attributes of its own choosing, and
//! those attributes are the only description of the file that the service could not have written on its own behalf.

use std::collections::BTreeMap;

use pgp::composed::{Message, SignedPublicKey, SignedSecretKey};
use pgp::types::Password;
use serde::{Deserialize, Serialize};

use crate::error::CryptoError;
use crate::proton::hierarchy::{public_key, unlocked_key};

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

#[cfg(test)]
mod tests {
    use super::*;

    use crate::proton::fixtures;

    #[test]
    fn the_extension_attributes_decrypt_into_the_values_proton_wrote() {
        let vector = fixtures::load("xattr");
        let signer = fixtures::signer_of(&vector);
        let attributes = ExtendedAttributes::decrypt(
            fixtures::text(&vector, &["matching", "encryptedXattr"]).as_bytes(),
            fixtures::text(&vector, &["node", "lockedKey"]).as_bytes(),
            fixtures::text(&vector, &["node", "passphrase"]).as_bytes(),
            signer.as_bytes(),
        )
        .expect("the reference attributes must decrypt and verify");

        assert_eq!(
            fixtures::text(&vector, &["matching", "modificationTime"]),
            attributes.common.modification_time
        );
        assert_eq!(
            fixtures::nested(&vector, &["matching", "sizeBytes"])
                .as_i64()
                .unwrap(),
            attributes.common.size_bytes
        );
        let sizes: Vec<i64> = fixtures::nested(&vector, &["matching", "blockSizes"])
            .as_array()
            .unwrap()
            .iter()
            .map(|value| value.as_i64().unwrap())
            .collect();
        assert_eq!(sizes, attributes.common.block_sizes);
        assert_eq!(
            fixtures::text(&vector, &["matching", "digests", "SHA1"]),
            attributes.common.digests["SHA1"]
        );
    }

    #[test]
    fn attributes_that_disagree_with_the_blocks_are_still_read() {
        let vector = fixtures::load("xattr");
        let signer = fixtures::signer_of(&vector);
        let attributes = ExtendedAttributes::decrypt(
            fixtures::text(&vector, &["mismatching", "encryptedXattr"]).as_bytes(),
            fixtures::text(&vector, &["node", "lockedKey"]).as_bytes(),
            fixtures::text(&vector, &["node", "passphrase"]).as_bytes(),
            signer.as_bytes(),
        )
        .expect("a revision that disagrees with its blocks is still a well-formed answer");

        assert_eq!(12, attributes.common.size_bytes);
        assert_ne!(
            attributes.common.digests["SHA1"],
            fixtures::text(&vector, &["matching", "digests", "SHA1"]),
            "the fixture's mismatching case must actually differ",
        );
    }

    #[test]
    fn attributes_signed_by_another_key_are_refused() {
        let vector = fixtures::load("xattr");
        let other = fixtures::signer_of(&fixtures::load("name"));
        let error = ExtendedAttributes::decrypt(
            fixtures::text(&vector, &["matching", "encryptedXattr"]).as_bytes(),
            fixtures::text(&vector, &["node", "lockedKey"]).as_bytes(),
            fixtures::text(&vector, &["node", "passphrase"]).as_bytes(),
            other.as_bytes(),
        )
        .expect_err("attributes signed by another key must be refused");

        assert!(
            error.to_string().contains("not signed by the address key"),
            "the failure must name the signature: {error}"
        );
    }
}
