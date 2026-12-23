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
use pgp::composed::{DetachedSignature, SignedSecretKey};
use pgp::types::{Password, SigningKey};

use crate::error::CryptoError;
use crate::proton::{detached_signature_verifies, public_key, unlocked_key, SignedPublicKey};
use crate::random::os_rng;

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

/// Sign a revision's manifest, which is what an upload commits.
///
/// The mirror of [`verify_manifest`] and the same value: the digests the revision declares, decoded and concatenated, under
/// a detached signature by the address key that is uploading. `signer_locked_armor` is that key as the service hands it
/// over, locked with `passphrase`.
///
/// A signature is not reproducible — creation time and, for some keys, a fresh salt — so what a test can measure is that
/// the value this produces is one [`verify_manifest`] accepts, and that an implementation this tree does not share accepts
/// it too; `crypto-core/tests/vectors/README.md` records the second check.
pub fn sign_manifest(
    digests_base64: &[&str],
    signer_locked_armor: &[u8],
    passphrase: &[u8],
) -> Result<String, CryptoError> {
    let signer = unlocked_key(signer_locked_armor, passphrase)?;
    sign_manifest_with(digests_base64, &signer)
}

/// [`sign_manifest`] with the key already unlocked.
///
/// The signing key is the primary key when it can sign and a signing subkey otherwise, tried in that order rather than
/// chosen from the key's flags: a key whose primary is encryption-only has one usable signer, and a key that offers two is
/// not a case this client can tell apart from the outside. Proton signs with the address key it uploaded under, and this
/// always answers a signature by *some* key of that key block, which is what the verifier resolves the same way.
pub(crate) fn sign_manifest_with(
    digests_base64: &[&str],
    signer: &SignedSecretKey,
) -> Result<String, CryptoError> {
    let manifest = manifest_bytes(digests_base64)?;
    let mut rng = os_rng();

    let mut failure = match sign_with(&manifest, &signer.primary_key, &mut rng) {
        Ok(armor) => return Ok(armor),
        Err(e) => e,
    };
    for subkey in &signer.secret_subkeys {
        match sign_with(&manifest, &subkey.key, &mut rng) {
            Ok(armor) => return Ok(armor),
            Err(e) => failure = e,
        }
    }
    Err(failure)
}

fn sign_with<K: SigningKey, RNG: rand::CryptoRng + ?Sized>(
    manifest: &[u8],
    key: &K,
    rng: &mut RNG,
) -> Result<String, CryptoError> {
    let signature =
        DetachedSignature::sign_binary_data(rng, key, &Password::empty(), key.hash_alg(), manifest)
            .map_err(|e| {
                CryptoError::InvalidInput(format!("the manifest cannot be signed: {e}"))
            })?;
    signature
        .to_armored_string(Default::default())
        .map_err(|e| {
            CryptoError::InvalidInput(format!("the manifest signature does not armor: {e}"))
        })
}

#[cfg(test)]
mod tests {
    use super::*;

    use pgp::composed::Deserializable;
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

    /// The address key of the recorded tree, locked, with the passphrase that opens it.
    fn locked_address(tree: &Value) -> (&str, &str) {
        (
            text(tree, &["address", "lockedKey"]),
            text(tree, &["address", "passphrase"]),
        )
    }

    #[test]
    fn a_manifest_this_tree_signs_is_one_this_tree_verifies() {
        let digests = digests();
        let tree = tree();
        let (locked, passphrase) = locked_address(&tree);

        let signature = sign_manifest(
            &digest_refs(&digests),
            locked.as_bytes(),
            passphrase.as_bytes(),
        )
        .expect("the address key of the recorded tree signs");

        verify_manifest(
            &digest_refs(&digests),
            signature.as_bytes(),
            &address_public(&tree),
        )
        .expect("a signature this tree produces is one it accepts");
    }

    #[test]
    fn a_manifest_signature_begins_like_the_one_proton_writes() {
        let digests = digests();
        let tree = tree();
        let (locked, passphrase) = locked_address(&tree);

        let signature = sign_manifest(
            &digest_refs(&digests),
            locked.as_bytes(),
            passphrase.as_bytes(),
        )
        .unwrap();

        assert!(
            signature.starts_with("-----BEGIN PGP SIGNATURE-----"),
            "the armor a revision carries is what Proton's own clients expect: {signature}"
        );
        let (parsed, _headers) = DetachedSignature::from_string(&signature)
            .expect("the signature parses as the detached signature it claims to be");
        assert_eq!(
            Some(pgp::packet::SignatureType::Binary),
            parsed.signature.typ(),
            "Proton signs the manifest as binary data, not as text whose line endings could move"
        );
    }

    #[test]
    fn an_empty_manifest_is_a_signature_over_no_bytes() {
        let tree = tree();
        let (locked, passphrase) = locked_address(&tree);

        let signature = sign_manifest(&[], locked.as_bytes(), passphrase.as_bytes())
            .expect("an empty file has an empty manifest, which is still signed");

        verify_manifest(&[], signature.as_bytes(), &address_public(&tree))
            .expect("the empty manifest verifies like any other");

        let one = digests();
        let one: Vec<&str> = one.iter().take(1).map(String::as_str).collect();
        assert!(
            verify_manifest(&one, signature.as_bytes(), &address_public(&tree)).is_err(),
            "a signature over nothing does not cover one digest"
        );
    }

    #[test]
    fn a_manifest_signature_from_another_key_does_not_verify() {
        let digests = digests();
        let nodes = tree()["nodes"].as_array().unwrap().to_vec();
        let folder = nodes
            .iter()
            .find(|node| node["type"].as_i64() == Some(1))
            .expect("the recorded tree holds folders");

        let signature = sign_manifest(
            &digest_refs(&digests),
            text(folder, &["nodeKey"]).as_bytes(),
            text(folder, &["passphrase"]).as_bytes(),
        )
        .expect("a folder key signs too — the refusal is whose signature it is, not whether one was made");

        assert!(
            verify_manifest(
                &digest_refs(&digests),
                signature.as_bytes(),
                &address_public(&tree()),
            )
            .is_err(),
            "the address key did not sign this manifest"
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
