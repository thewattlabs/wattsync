//! A revision's manifest: the detached signature that says who uploaded a file.
//!
//! Proton signs a *manifest* rather than each block. The value is the digests a revision declares for its blocks — the
//! base64 SHA-256 of each block's ciphertext, decoded — concatenated in block order and signed detached by the uploader's
//! address key, and the revision carries the result as `ManifestSignature`. It is the integrity root of a download: the
//! digests are in the revision body, so a manifest that verifies pins every block before a single one is fetched, and each
//! block is then checked against its own digest separately.
//!
//! Every fact here comes from a client that can be read. `@protontech/drive-sdk` (MIT) collects the digests of a
//! revision into one array — `Uint8Array.fromBase64(block.Base64sha256Hash)` in `fileDownloader.ts` — and verifies
//! `ManifestSignature` over it with `openPGPCrypto.verifyArmored`, and the Go clients that write revisions sign
//! `sha256(encrypted block)` the same way (`SignDetached` over the digest bytes). Two consequences of that shape, both of
//! which a reimplementation gets wrong by default: the signed bytes are the 32 raw bytes of each digest and not the base64
//! text, and the order is the revision's own block order rather than any order the digests could be sorted into.
//!
//! What a manifest covers is the *data* blocks, and on the current SDK the thumbnail's digest as well — it is pushed into
//! the same array before the check. The v1 revision body this client reads carries one thumbnail digest in a field of its
//! own (`ThumbnailHash`), with nothing saying where it sits in the concatenation, so a revision that has one is refused
//! by the caller rather than verified against a guess; see [`crate::proton`]'s note in `docs/plan.md` for the endpoint
//! that would settle it.

use base64::Engine;

use crate::error::CryptoError;
use crate::proton::{detached_signature_verifies, public_key, SignedPublicKey};

/// The bytes a revision's manifest signature covers: its block digests, decoded and concatenated in order.
///
/// A digest that is not base64 is malformed input rather than a mismatch, because a caller reconstructing a manifest it
/// cannot has learned something different from a signature that did not verify.
pub fn manifest_bytes(digests_base64: &[&str]) -> Result<Vec<u8>, CryptoError> {
    let mut manifest = Vec::with_capacity(digests_base64.len() * 32);
    for digest in digests_base64 {
        let decoded = base64::engine::general_purpose::STANDARD
            .decode(digest.trim())
            .map_err(|e| CryptoError::InvalidInput(format!("a block digest is not base64: {e}")))?;
        manifest.extend_from_slice(&decoded);
    }
    Ok(manifest)
}

/// Verify the detached signature a revision carries over its block digests.
///
/// `signer_public_key` is the uploader's address key in armor, public or secret; only its public half is used. The
/// digests are the ones the revision declares, in its own block order.
pub fn verify_manifest(
    digests_base64: &[&str],
    manifest_signature: &[u8],
    signer_public_key: &[u8],
) -> Result<(), CryptoError> {
    let signer = public_key(signer_public_key)?;
    verify_manifest_with(digests_base64, manifest_signature, &signer)
}

/// [`verify_manifest`] with the signer already parsed.
pub(super) fn verify_manifest_with(
    digests_base64: &[&str],
    manifest_signature: &[u8],
    signer: &SignedPublicKey,
) -> Result<(), CryptoError> {
    let manifest = manifest_bytes(digests_base64)?;
    if detached_signature_verifies(
        manifest_signature,
        &manifest,
        signer,
        "the manifest signature",
    )? {
        return Ok(());
    }
    Err(CryptoError::InvalidInput(
        "the revision's blocks are not covered by the manifest signature next to them".to_string(),
    ))
}

#[cfg(test)]
mod tests {
    use super::*;

    use serde_json::Value;

    fn file() -> Value {
        serde_json::from_str(include_str!("../../tests/vectors/proton/drive/file.json")).unwrap()
    }

    fn tree() -> Value {
        serde_json::from_str(include_str!("../../tests/vectors/proton/drive-tree.json")).unwrap()
    }

    fn text<'a>(value: &'a Value, path: &[&str]) -> &'a str {
        let mut node = value;
        for step in path {
            node = node
                .get(step)
                .unwrap_or_else(|| panic!("no {step} in {node}"));
        }
        node.as_str()
            .unwrap_or_else(|| panic!("{path:?} is not a string"))
    }

    fn digests() -> Vec<String> {
        file()["Revision"]["Blocks"]
            .as_array()
            .unwrap()
            .iter()
            .map(|block| block["Hash"].as_str().unwrap().to_string())
            .collect()
    }

    fn signature() -> String {
        text(&file(), &["Revision", "ManifestSignature"]).to_string()
    }

    /// The address key the recorded revision was signed with, as armor.
    fn address_public(tree: &Value) -> Vec<u8> {
        crate::proton::public_key_armor(
            text(tree, &["address", "lockedKey"]).as_bytes(),
            text(tree, &["address", "passphrase"]).as_bytes(),
        )
        .expect("the address key must unlock")
    }

    fn digest_refs(digests: &'_ [String]) -> Vec<&'_ str> {
        digests.iter().map(String::as_str).collect()
    }

    #[test]
    fn the_recorded_revision_verifies_over_its_own_block_digests() {
        let digests = digests();
        verify_manifest(
            &digest_refs(&digests),
            signature().as_bytes(),
            &address_public(&tree()),
        )
        .expect("the recorded manifest must verify");
    }

    #[test]
    fn the_manifest_is_the_decoded_digests_and_not_the_base64_text() {
        let digests = digests();
        let manifest =
            manifest_bytes(&digest_refs(&digests)).expect("the recorded digests are base64");

        assert_eq!(32, manifest.len(), "one digest of 32 bytes");
        assert_ne!(
            digests[0].as_bytes(),
            manifest.as_slice(),
            "the signed bytes are the digest, not the text of it"
        );
    }

    #[test]
    fn two_digests_are_concatenated_in_the_order_they_are_given() {
        let first = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";
        let second = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=";

        let forward = manifest_bytes(&[first, second]).unwrap();
        let backward = manifest_bytes(&[second, first]).unwrap();

        assert_eq!(64, forward.len());
        assert_eq!(0, forward[0]);
        assert_eq!(1, forward[32]);
        assert_eq!(1, backward[0], "the order is the caller's, not sorted");
        assert_eq!(0, backward[32]);
    }

    #[test]
    fn a_manifest_over_other_digests_is_refused() {
        let recorded = digests();
        let other = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";

        for order in [
            vec![recorded[0].clone(), other.to_string()],
            vec![other.to_string(), recorded[0].clone()],
        ] {
            let failure = verify_manifest(
                &digest_refs(&order),
                signature().as_bytes(),
                &address_public(&tree()),
            )
            .expect_err("a manifest the revision's digests do not make up must not verify");

            assert!(
                failure.to_string().contains("manifest"),
                "the refusal names the manifest: {failure}"
            );
        }
    }

    #[test]
    fn a_digest_added_to_the_manifest_is_refused() {
        let mut digests = digests();
        digests.push(digests[0].clone());

        assert!(
            verify_manifest(
                &digest_refs(&digests),
                signature().as_bytes(),
                &address_public(&tree()),
            )
            .is_err(),
            "a manifest with a digest nobody signed is not the manifest"
        );
    }

    #[test]
    fn a_signature_from_another_key_is_refused() {
        let digests = digests();
        let nodes = tree()["nodes"].as_array().unwrap().to_vec();
        let file = nodes
            .iter()
            .find(|node| node["type"].as_i64() == Some(2))
            .expect("the recorded tree holds one file");

        let file_public = crate::proton::public_key_armor(
            text(file, &["nodeKey"]).as_bytes(),
            text(file, &["passphrase"]).as_bytes(),
        )
        .expect("the file's own key must unlock");

        assert!(
            verify_manifest(&digest_refs(&digests), signature().as_bytes(), &file_public).is_err(),
            "the file's own key is not the address that signed the revision"
        );
    }

    #[test]
    fn a_digest_that_is_not_base64_is_malformed_rather_than_a_mismatch() {
        let failure = verify_manifest(
            &["not base64 at all!"],
            signature().as_bytes(),
            &address_public(&tree()),
        )
        .expect_err("a digest that is not base64 cannot be part of a manifest");

        assert!(
            failure.to_string().contains("base64"),
            "the refusal says what could not be read: {failure}"
        );
    }

    #[test]
    fn a_manifest_signature_that_does_not_parse_is_malformed() {
        let digests = digests();

        let failure = verify_manifest(
            &digest_refs(&digests),
            b"not armor at all",
            &address_public(&tree()),
        )
        .expect_err("a signature that is not armor is malformed input");

        assert!(
            failure.to_string().contains("manifest signature"),
            "the refusal names the signature: {failure}"
        );
    }
}
