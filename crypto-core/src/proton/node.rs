//! A node's own identity, generated: the key it will be opened by, the passphrase that key is locked with, and the name
//! it is created under.
//!
//! Proton creates a node in three moves, and this module is the three of them: a fresh OpenPGP key whose private half is
//! locked with a random passphrase (`generateKey`), that passphrase encrypted to the *parent* folder's key with a detached
//! signature over it by the address key (`encryptPassphrase`), and the name encrypted to the same parent key with the
//! signature inside the message (`encryptNodeName`). The four values a create request carries fall out of those three:
//! `NodeKey`, `NodePassphrase`, `NodePassphraseSignature` and `Name`.
//!
//! Two properties are why this lives in the crate rather than beside the request that sends the values. The passphrase
//! never leaves it: it is drawn, used to lock the new key, encrypted to the parent and dropped, so no caller can hold the
//! one value that opens a file's own key. And the name and the passphrase are signed by the *address* key while the node
//! key never signs either — a node that could vouch for its own name would be a node whose name the service could invent,
//! because the service can read the parent key it was created with.
//!
//! The key itself is Proton's shape: an EdDSA legacy primary that signs and certifies, one ECDH subkey on curve25519 that
//! encrypts, and the user id `Drive key`. That is what `@protontech/drive-sdk`'s `generateKey` asks Proton's crypto for
//! (`type: 'ecc'`, `curve: 'ed25519Legacy'`), and it is what every node key in a Proton account is, so a key this tree
//! generates is one the other clients can read rather than merely one this crate can.
//!
//! What is deliberately left at the default: the SEIPD feature flag. Proton's client sets `aeadProtect` on the key, which
//! advertises v2/AEAD to whoever encrypts to it; a key that advertises only v1 is encrypted to in the generation every
//! client reads, which is the same choice this tree makes for the messages it writes itself (see
//! [`crate::proton::sealed`]). `crypto-core/tests/vectors/README.md` records which implementations read back what this
//! produces.

use base64::Engine;
use pgp::composed::{
    EncryptionCaps, KeyType, SecretKeyParamsBuilder, SignedSecretKey, SubkeyParamsBuilder,
};
use pgp::crypto::ecc_curve::ECCCurve;
use zeroize::Zeroizing;

use crate::error::CryptoError;
use crate::proton::hierarchy::unlocked_key;
use crate::proton::sealed::{detached_signature, seal, seal_signed};
use crate::random::{fill_os_random, os_rng};

/// The identity as the JSON the two bindings hand over.
///
/// Four strings and no key material: the armor the service stores, which is what a create request sends. The camelCase
/// names are this boundary's, not Proton's — nothing here is a wire field of the service's — and they are the ones the
/// Kotlin mirror decodes.
#[cfg(any(feature = "jni-bindings", feature = "wasm-bindings"))]
pub(crate) fn new_node_json(node: &NewNode) -> String {
    serde_json::json!({
        "name": node.name,
        "nodeKey": node.node_key,
        "nodePassphrase": node.node_passphrase,
        "nodePassphraseSignature": node.node_passphrase_signature,
    })
    .to_string()
}

/// The user id every node key Proton creates carries.
const NODE_KEY_USER_ID: &str = "Drive key";

/// The identity a create request needs for a node that does not exist yet.
///
/// Four values and no key material: the armor here is what the service stores, and the passphrase that opens the node key
/// was encrypted to the parent and dropped. A caller can send these; it cannot open the node with them, which is why an
/// upload's later steps still go through [`crate::proton::ProtonKeyring`] and the parent's key.
pub struct NewNode {
    /// `Name`: encrypted to the parent folder's key, signed by the address key inside the message.
    pub name: String,
    /// `NodeKey`: the node's own private key, locked with a passphrase nobody outside this call will hold.
    pub node_key: String,
    /// `NodePassphrase`: that passphrase, encrypted to the parent folder's key.
    pub node_passphrase: String,
    /// `NodePassphraseSignature`: the address key's detached signature over the passphrase.
    pub node_passphrase_signature: String,
}

impl std::fmt::Debug for NewNode {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("NewNode")
            .field("name", &self.name)
            .field("node_key", &"<armor>")
            .field("node_passphrase", &"<armor>")
            .field("node_passphrase_signature", &self.node_passphrase_signature)
            .finish()
    }
}

/// Generate a node's identity under the folder whose key is `parent_locked_key`.
///
/// `signer_locked_key` is the address key of the account, which signs the name inside its message and the passphrase
/// beside it. The parent key is the folder the node is created in: it encrypts both, because a name is only ever readable
/// by whoever can already read the folder it sits in.
pub fn new_node(
    parent_locked_key: &[u8],
    parent_passphrase: &[u8],
    signer_locked_key: &[u8],
    signer_passphrase: &[u8],
    name: &str,
) -> Result<NewNode, CryptoError> {
    let parent = unlocked_key(parent_locked_key, parent_passphrase)?;
    let signer = unlocked_key(signer_locked_key, signer_passphrase)?;
    new_node_with(&parent, &signer, name)
}

/// [`new_node`] with both keys already unlocked.
pub(crate) fn new_node_with(
    parent: &SignedSecretKey,
    signer: &SignedSecretKey,
    name: &str,
) -> Result<NewNode, CryptoError> {
    let passphrase = Zeroizing::new(random_passphrase());
    let node_key = generate_node_key(&passphrase)?;

    let armored_name = seal_signed(name.as_bytes(), parent, signer, "a node's name")?;
    let armored_passphrase = seal(passphrase.as_bytes(), parent, "a node's passphrase")?;
    let armored_passphrase_signature = detached_signature(passphrase.as_bytes(), signer)?;

    Ok(NewNode {
        name: armored_name,
        node_key,
        node_passphrase: armored_passphrase,
        node_passphrase_signature: armored_passphrase_signature,
    })
}

/// A passphrase in the shape Proton's own client draws it: 32 random bytes, base64.
///
/// Base64 rather than the raw bytes because a passphrase in this format has to survive being read as text by every client
/// that unlocks the key — the SDK's own comment says the raw-bytes form waits on that.
fn random_passphrase() -> String {
    let mut bytes = Zeroizing::new([0u8; 32]);
    fill_os_random(bytes.as_mut());
    base64::engine::general_purpose::STANDARD.encode(bytes.as_ref())
}

/// A new node key, locked with `passphrase`, as the armor the service stores.
///
/// The primary signs and certifies and the one subkey encrypts, which is Proton's shape: a node key that could not encrypt
/// could not hold a file's content key, and one whose primary could encrypt would make the key block ambiguous to every
/// reader that picks a key by its algorithm.
fn generate_node_key(passphrase: &str) -> Result<String, CryptoError> {
    let mut encryption = SubkeyParamsBuilder::default();
    encryption
        .key_type(KeyType::ECDH(ECCCurve::Curve25519Legacy))
        .can_sign(false)
        .can_encrypt(EncryptionCaps::All)
        .can_authenticate(false);
    let subkey = encryption.build().map_err(|e| {
        CryptoError::InvalidInput(format!(
            "a node's encryption subkey cannot be described: {e}"
        ))
    })?;

    let mut params = SecretKeyParamsBuilder::default();
    params
        .key_type(KeyType::Ed25519Legacy)
        .can_sign(true)
        .can_certify(true)
        .can_encrypt(EncryptionCaps::None)
        .primary_user_id(NODE_KEY_USER_ID.to_string())
        .passphrase(Some(passphrase.to_string()))
        .subkeys(vec![subkey]);
    let params = params
        .build()
        .map_err(|e| CryptoError::InvalidInput(format!("a node key cannot be described: {e}")))?;

    let mut rng = os_rng();
    let key: SignedSecretKey = params.generate(&mut rng).map_err(|e| {
        CryptoError::InvalidInput(format!("a node key could not be generated: {e}"))
    })?;
    key.to_armored_string(Default::default())
        .map_err(|e| CryptoError::InvalidInput(format!("a node key does not armor: {e}")))
}

#[cfg(test)]
mod tests {
    use super::*;

    use pgp::composed::Deserializable;
    use pgp::types::KeyDetails;

    use crate::proton::hierarchy::unlock_child_key;
    use crate::proton::names::decrypt_name;
    use crate::proton::{fixtures, public_key_armor};

    /// The parent every generated node in these tests is created in: the recorded link key, and the address key of the
    /// same vector as the signer.
    fn parent_locked_key() -> String {
        fixtures::text(&fixtures::load("name"), &["parent", "lockedKey"]).to_string()
    }

    fn parent_passphrase() -> String {
        fixtures::text(&fixtures::load("name"), &["parent", "passphrase"]).to_string()
    }

    fn signer() -> String {
        fixtures::signer_of(&fixtures::load("name"))
    }

    fn node(name: &str) -> NewNode {
        new_node(
            parent_locked_key().as_bytes(),
            parent_passphrase().as_bytes(),
            fixtures::text(&fixtures::load("name"), &["address", "lockedKey"]).as_bytes(),
            fixtures::text(&fixtures::load("name"), &["address", "passphrase"]).as_bytes(),
            name,
        )
        .expect("a node must be generated")
    }

    #[test]
    fn the_node_a_create_would_send_is_one_a_reader_can_open() {
        let generated = node("wattsync-report.txt");

        unlock_child_key(
            generated.node_key.as_bytes(),
            generated.node_passphrase.as_bytes(),
            generated.node_passphrase_signature.as_bytes(),
            parent_locked_key().as_bytes(),
            parent_passphrase().as_bytes(),
            signer().as_bytes(),
        )
        .expect("the generated node must unlock through the folder it was created in, as a download unlocks it");

        assert!(
            generated
                .node_key
                .starts_with("-----BEGIN PGP PRIVATE KEY BLOCK-----"),
            "a node key is armor the service stores"
        );
    }

    #[test]
    fn the_generated_key_is_the_shape_protons_own_client_creates() {
        let generated = node("wattsync-report.txt");
        let (key, _headers) = SignedSecretKey::from_string(&generated.node_key)
            .expect("the generated key must parse as armor");

        assert!(
            key.primary_key.algorithm().can_sign() && !key.primary_key.algorithm().can_encrypt(),
            "a node key is a signing primary, so a name or passphrase cannot be encrypted to the primary itself"
        );
        assert_eq!(
            1,
            key.secret_subkeys.len(),
            "Proton creates one encryption subkey and no others"
        );
        assert!(
            key.secret_subkeys[0].key.algorithm().can_encrypt(),
            "the subkey is what a file's content key and an XAttr are sealed to"
        );
        assert_eq!(
            vec!["Drive key".to_string()],
            key.details
                .users
                .iter()
                .map(|user| String::from_utf8_lossy(user.id.id()).to_string())
                .collect::<Vec<_>>(),
            "the user id is the one Proton's client asks for"
        );
    }

    #[test]
    fn the_name_the_node_was_created_under_comes_back_from_the_parent_key() {
        let generated = node("wattsync-report.txt");

        let name = decrypt_name(
            generated.name.as_bytes(),
            parent_locked_key().as_bytes(),
            parent_passphrase().as_bytes(),
            signer().as_bytes(),
        )
        .expect("the generated name must decrypt and verify");

        assert_eq!("wattsync-report.txt", name);
    }

    #[test]
    fn a_passphrase_signature_by_another_key_refuses_the_unlock() {
        let generated = node("wattsync-report.txt");
        let vector = fixtures::load("share-key");
        let share = public_key_armor(
            fixtures::text(&vector, &["share", "lockedKey"]).as_bytes(),
            fixtures::text(&vector, &["share", "passphrase"]).as_bytes(),
        )
        .expect("the share key must armor");

        assert!(
            unlock_child_key(
                generated.node_key.as_bytes(),
                generated.node_passphrase.as_bytes(),
                generated.node_passphrase_signature.as_bytes(),
                parent_locked_key().as_bytes(),
                parent_passphrase().as_bytes(),
                &share,
            )
            .is_err(),
            "a passphrase signed by a key this node does not name must refuse the unlock rather than be ignored"
        );
    }

    #[test]
    fn two_nodes_share_neither_a_passphrase_nor_a_message() {
        let first = node("wattsync-report.txt");
        let second = node("wattsync-report.txt");

        assert_ne!(first.node_key, second.node_key);
        assert_ne!(
            first.node_passphrase, second.node_passphrase,
            "a passphrase drawn once and reused would make two nodes openable with one secret"
        );
        assert_ne!(
            first.name, second.name,
            "the same name encrypted twice must not be the same message, or the service could tell two uploads apart"
        );
    }
}
