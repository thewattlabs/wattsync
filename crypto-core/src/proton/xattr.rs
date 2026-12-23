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
use sha1::{Digest as _, Sha1};

use crate::error::CryptoError;
use crate::proton::hierarchy::{public_key, unlocked_key};
use crate::proton::sealed::seal_signed;

/// The plaintext digest a revision's attributes declare: the lowercase hex SHA-1 of the whole file.
///
/// `Digests.SHA1` is over the *plaintext*, block after block rather than per block, which is why this takes the file and
/// not a block: `@protontech/drive-sdk`'s `UploadDigests` feeds every block into one digest and writes `bytesToHex`, and
/// `go-proton-api`'s uploader sums the same way before putting the hex in the attributes. The XAttr is where the value
/// is read from, so it is where the value is made.
pub fn content_digest(plaintext: &[u8]) -> String {
    hex::encode(Sha1::digest(plaintext))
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

    /// Sign and encrypt these attributes into the `XAttr` an upload commits.
    ///
    /// The mirror of [`ExtendedAttributes::decrypt`]: the same envelope, serialised, encrypted to the node key and signed
    /// by the address key *inside* the same message, so a reader — Proton's own client or this one — decrypts it and
    /// verifies the signature in one pass. The sizes and digests here are what a later download is validated against,
    /// which is why they are signed rather than merely encrypted: the service can hold them, but only the address key can
    /// say they are the file's.
    ///
    /// The plaintext is `@protontech/drive-sdk`'s `generateFileExtendedAttributes`: a `Common` object whose
    /// `ModificationTime` is the ISO 8601 string `Date.toISOString()` answers, whose `Size` and `BlockSizes` are
    /// *plaintext* sizes, and whose `Digests.SHA1` is over the plaintext. No field here is invented — this is the struct
    /// the reader parses, which is why a value that reads also writes.
    pub fn encrypt(
        &self,
        node_locked_key: &[u8],
        node_passphrase: &[u8],
        signer_locked_key: &[u8],
        signer_passphrase: &[u8],
    ) -> Result<String, CryptoError> {
        let node = unlocked_key(node_locked_key, node_passphrase)?;
        let signer = unlocked_key(signer_locked_key, signer_passphrase)?;
        self.encrypt_with(&node, &signer)
    }

    /// [`ExtendedAttributes::encrypt`] with both keys already unlocked.
    ///
    /// The recipient is the first key of the node's block whose algorithm can encrypt and the signer the first whose
    /// algorithm can sign, chosen rather than attempted: a Proton node key is a signing primary with an encryption subkey,
    /// and which is which is public in the key's own algorithm — so this picks the one that can do the job instead of
    /// discovering the same fact from a failure. A key block with neither is refused with that as the reason.
    pub(crate) fn encrypt_with(
        &self,
        node: &SignedSecretKey,
        signer: &SignedSecretKey,
    ) -> Result<String, CryptoError> {
        let plaintext = serde_json::to_vec(self).map_err(|e| {
            CryptoError::InvalidInput(format!("the extension attributes do not serialise: {e}"))
        })?;

        seal_signed(&plaintext, node, signer, "the extension attributes")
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

    /// The attributes a download is validated against, as the writer produces them.
    fn attributes() -> ExtendedAttributes {
        serde_json::from_str(
            r#"{"Common":{"ModificationTime":"2026-01-02T03:04:05.000Z","Size":11,
                "BlockSizes":[11],"Digests":{"SHA1":"2aae6c35c94fcfb415dbe95f408b9ce91ee846ed"}}}"#,
        )
        .expect("the attributes are the JSON Proton writes")
    }

    #[test]
    fn attributes_this_tree_seals_are_attributes_this_tree_reads() {
        let vector = fixtures::load("xattr");
        let written = attributes();

        let armor = written
            .encrypt(
                fixtures::text(&vector, &["node", "lockedKey"]).as_bytes(),
                fixtures::text(&vector, &["node", "passphrase"]).as_bytes(),
                fixtures::text(&vector, &["address", "lockedKey"]).as_bytes(),
                fixtures::text(&vector, &["address", "passphrase"]).as_bytes(),
            )
            .expect("a node key and an address key are all an upload needs");

        assert!(armor.starts_with("-----BEGIN PGP MESSAGE-----"), "{armor}");

        let read = ExtendedAttributes::decrypt(
            armor.as_bytes(),
            fixtures::text(&vector, &["node", "lockedKey"]).as_bytes(),
            fixtures::text(&vector, &["node", "passphrase"]).as_bytes(),
            fixtures::signer_of(&vector).as_bytes(),
        )
        .expect("what this tree writes is what this tree reads");

        assert_eq!(written, read);
    }

    #[test]
    fn the_plaintext_digest_is_the_sha1_of_the_whole_file() {
        assert_eq!(
            "a9993e364706816aba3e25717850c26c9cd0d89d",
            content_digest(b"abc"),
            "the published SHA-1 of abc, which is what the digest has to be before anything else about it matters"
        );
        assert_eq!(
            "da39a3ee5e6b4b0d3255bfef95601890afd80709",
            content_digest(b""),
            "an empty file is a file, and Proton's own attributes carry its digest"
        );
    }

    #[test]
    fn the_digest_a_sealed_attributes_carries_is_the_one_the_writer_computed() {
        let vector = fixtures::load("xattr");
        let plaintext = b"hello world";
        let written = ExtendedAttributes {
            common: ExtendedAttributesCommon {
                modification_time: "2026-01-02T03:04:05.000Z".to_string(),
                size_bytes: plaintext.len() as i64,
                block_sizes: vec![plaintext.len() as i64],
                digests: BTreeMap::from([("SHA1".to_string(), content_digest(plaintext))]),
            },
        };

        let armor = written
            .encrypt(
                fixtures::text(&vector, &["node", "lockedKey"]).as_bytes(),
                fixtures::text(&vector, &["node", "passphrase"]).as_bytes(),
                fixtures::text(&vector, &["address", "lockedKey"]).as_bytes(),
                fixtures::text(&vector, &["address", "passphrase"]).as_bytes(),
            )
            .unwrap();
        let read = ExtendedAttributes::decrypt(
            armor.as_bytes(),
            fixtures::text(&vector, &["node", "lockedKey"]).as_bytes(),
            fixtures::text(&vector, &["node", "passphrase"]).as_bytes(),
            fixtures::signer_of(&vector).as_bytes(),
        )
        .unwrap();

        assert_eq!(
            "2aae6c35c94fcfb415dbe95f408b9ce91ee846ed", read.common.digests["SHA1"],
            "the hex a later download compares itself against"
        );
        assert_eq!(content_digest(plaintext), read.common.digests["SHA1"]);
    }

    #[test]
    fn sealed_attributes_are_signed_inside_the_message_and_not_beside_it() {
        let vector = fixtures::load("xattr");

        let armor = attributes()
            .encrypt(
                fixtures::text(&vector, &["node", "lockedKey"]).as_bytes(),
                fixtures::text(&vector, &["node", "passphrase"]).as_bytes(),
                fixtures::text(&vector, &["address", "lockedKey"]).as_bytes(),
                fixtures::text(&vector, &["address", "passphrase"]).as_bytes(),
            )
            .unwrap();

        assert!(
            !armor.contains("BEGIN PGP SIGNATURE"),
            "a detached signature would be a second value to carry; Proton signs inside the message: {armor}"
        );

        let other = fixtures::signer_of(&fixtures::load("name"));
        let error = ExtendedAttributes::decrypt(
            armor.as_bytes(),
            fixtures::text(&vector, &["node", "lockedKey"]).as_bytes(),
            fixtures::text(&vector, &["node", "passphrase"]).as_bytes(),
            other.as_bytes(),
        )
        .expect_err(
            "the signature is the address key's, so another address cannot read it as its own",
        );

        assert!(
            error.to_string().contains("not signed by the address key"),
            "the refusal names the signature: {error}"
        );
    }

    #[test]
    fn attributes_sealed_to_another_node_key_are_refused() {
        let vector = fixtures::load("xattr");
        let tree = fixtures::load("drive-tree");
        let other = &tree["nodes"].as_array().unwrap()[1];

        let armor = attributes()
            .encrypt(
                fixtures::text(&vector, &["node", "lockedKey"]).as_bytes(),
                fixtures::text(&vector, &["node", "passphrase"]).as_bytes(),
                fixtures::text(&vector, &["address", "lockedKey"]).as_bytes(),
                fixtures::text(&vector, &["address", "passphrase"]).as_bytes(),
            )
            .unwrap();

        let error = ExtendedAttributes::decrypt(
            armor.as_bytes(),
            fixtures::text(other, &["nodeKey"]).as_bytes(),
            fixtures::text(other, &["passphrase"]).as_bytes(),
            fixtures::signer_of(&vector).as_bytes(),
        )
        .expect_err("only the node key they were sealed to may read them");

        assert!(
            error.to_string().contains("not encrypted to this node key"),
            "the refusal says which key was wrong: {error}"
        );
    }
}
