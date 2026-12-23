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
use crate::proton::contentkey::{new_content_key_with, ContentKey};
use crate::proton::hierarchy::{
    passphrase_from_parent, public_key_of, unlocked_key, verify_signature_with,
};
use crate::proton::names::new_hash_key_with;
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

/// The two values a move sends, in the same envelope the other node shapes use.
#[cfg(any(feature = "jni-bindings", feature = "wasm-bindings"))]
pub(crate) fn move_node_json(target: &MoveTarget) -> String {
    serde_json::json!({
        "name": target.name,
        "nodePassphrase": target.node_passphrase,
    })
    .to_string()
}

/// A folder's identity and hash key, in the same envelope with one field added.
#[cfg(any(feature = "jni-bindings", feature = "wasm-bindings"))]
pub(crate) fn new_folder_json(folder: &NewFolder) -> String {
    let mut envelope: serde_json::Value =
        serde_json::from_str(&new_node_json(&folder.identity)).expect("a JSON object");
    envelope["hashKey"] = serde_json::Value::String(folder.hash_key.clone());
    envelope.to_string()
}

/// A file's identity, its content key and the two values that carry that key to its node.
#[cfg(any(feature = "jni-bindings", feature = "wasm-bindings"))]
pub(crate) fn new_file_json(file: &NewFile) -> String {
    let mut envelope: serde_json::Value =
        serde_json::from_str(&new_node_json(&file.identity)).expect("a JSON object");
    envelope["contentKey"] = serde_json::json!({
        "algorithm": file.content_key.algorithm,
        "data": base64::engine::general_purpose::STANDARD.encode(file.content_key.data.as_slice()),
    });
    envelope["contentKeyPacket"] = serde_json::Value::String(file.content_key_packet.clone());
    envelope["contentKeyPacketSignature"] =
        serde_json::Value::String(file.content_key_packet_signature.clone());
    envelope.to_string()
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
    Ok(identity_with(parent, signer, name)?.0)
}

/// What changes about a node when it moves: its name, and the passphrase that opens it.
///
/// Two values and no third, because everything else about a node is addressed by something the move does not touch. Its
/// own key is unchanged, and so is the detached signature over the passphrase — that signature is over the *plaintext*, so
/// re-encrypting the passphrase to a new parent leaves it just as true. Which is also why a move sends no new
/// `NodePassphraseSignature`: both clients Proton ships send one only for a node whose signatures are missing (an
/// anonymous upload), and a node this tree created always has one.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MoveTarget {
    /// `Name`: the node's name under its new parent, signed by the address key inside the message.
    pub name: String,
    /// `NodePassphrase`: the same passphrase, encrypted to the new parent's key.
    pub node_passphrase: String,
}

/// The name and passphrase of a node, re-encrypted to the folder it is moving into.
///
/// Three keys and two values, which is why this takes handles rather than armor: the folders are the run's, and
/// [`crate::proton::ProtonKeyring::move_node`] is the only caller. The passphrase is recovered from the *old* parent and
/// re-sealed to the new one inside this call, so it is opened, checked against the signature the link already carries, and
/// dropped without ever reaching a caller — a move is exactly the operation that would otherwise have to hand out the one
/// value that opens a node's key.
pub(crate) fn move_node_with(
    old_parent: &SignedSecretKey,
    new_parent: &SignedSecretKey,
    signer: &SignedSecretKey,
    encrypted_passphrase: &[u8],
    passphrase_signature: &[u8],
    name: &str,
) -> Result<MoveTarget, CryptoError> {
    let passphrase = passphrase_from_parent(old_parent, encrypted_passphrase)?;
    verify_signature_with(passphrase_signature, &passphrase, &public_key_of(signer))?;
    Ok(MoveTarget {
        name: seal_signed(name.as_bytes(), new_parent, signer, "a node's name")?,
        node_passphrase: seal(&passphrase, new_parent, "a node's passphrase")?,
    })
}

/// A folder's identity together with the hash key its own children will be indexed under.
///
/// The two are generated in one call because the second needs the first's private half: the hash key is encrypted to the
/// folder's own node key, and that key exists unlocked only while this call runs.
pub struct NewFolder {
    pub identity: NewNode,
    /// `NodeHashKey`: the key the names below this folder hash under, encrypted to the folder's own key.
    pub hash_key: String,
}

/// A file's identity together with the content key its blocks will be encrypted with.
///
/// Same reason as [`NewFolder`]: the content key is wrapped for the node key that is only unlocked in here. What the
/// caller keeps is [NewFile::content_key] — the blocks of this revision are encrypted with it — while the packet and its
/// signature are what the create request sends so that a later reader can recover the same key.
pub struct NewFile {
    pub identity: NewNode,
    pub content_key: ContentKey,
    /// `ContentKeyPacket`: the base64 PKESK that carries the content key to the node key.
    pub content_key_packet: String,
    /// `ContentKeyPacketSignature`: the node key's armored signature over the content key's own bytes.
    pub content_key_packet_signature: String,
}

/// Generate a folder's identity and its own hash key under `parent_locked_key`.
pub fn new_folder(
    parent_locked_key: &[u8],
    parent_passphrase: &[u8],
    signer_locked_key: &[u8],
    signer_passphrase: &[u8],
    name: &str,
) -> Result<NewFolder, CryptoError> {
    let parent = unlocked_key(parent_locked_key, parent_passphrase)?;
    let signer = unlocked_key(signer_locked_key, signer_passphrase)?;
    new_folder_with(&parent, &signer, name)
}

/// [`new_folder`] with both keys already unlocked.
pub(crate) fn new_folder_with(
    parent: &SignedSecretKey,
    signer: &SignedSecretKey,
    name: &str,
) -> Result<NewFolder, CryptoError> {
    let (identity, node) = identity_with(parent, signer, name)?;
    Ok(NewFolder {
        identity,
        hash_key: new_hash_key_with(&node)?,
    })
}

/// Generate a file's identity and the content key its blocks are encrypted with.
pub fn new_file(
    parent_locked_key: &[u8],
    parent_passphrase: &[u8],
    signer_locked_key: &[u8],
    signer_passphrase: &[u8],
    name: &str,
) -> Result<NewFile, CryptoError> {
    let parent = unlocked_key(parent_locked_key, parent_passphrase)?;
    let signer = unlocked_key(signer_locked_key, signer_passphrase)?;
    new_file_with(&parent, &signer, name)
}

/// [`new_file`] with both keys already unlocked.
pub(crate) fn new_file_with(
    parent: &SignedSecretKey,
    signer: &SignedSecretKey,
    name: &str,
) -> Result<NewFile, CryptoError> {
    let (identity, node) = identity_with(parent, signer, name)?;
    let content = new_content_key_with(&node)?;
    Ok(NewFile {
        identity,
        content_key: content.key,
        content_key_packet: content.packet_base64,
        content_key_packet_signature: content.signature,
    })
}

/// The identity of a node, with the key it was given: unlocked, and dropped when this call returns.
///
/// The generated key leaves this function only as armor, and the unlocked copy exists for the one caller that still has
/// something to seal to it — a folder's hash key or a file's content key.
fn identity_with(
    parent: &SignedSecretKey,
    signer: &SignedSecretKey,
    name: &str,
) -> Result<(NewNode, SignedSecretKey), CryptoError> {
    let passphrase = Zeroizing::new(random_passphrase());
    let node_key = generate_node_key(&passphrase)?;

    let armored_name = seal_signed(name.as_bytes(), parent, signer, "a node's name")?;
    let armored_passphrase = seal(passphrase.as_bytes(), parent, "a node's passphrase")?;
    let armored_passphrase_signature = detached_signature(passphrase.as_bytes(), signer)?;

    let unlocked = unlocked_key(node_key.as_bytes(), passphrase.as_bytes())?;

    Ok((
        NewNode {
            name: armored_name,
            node_key,
            node_passphrase: armored_passphrase,
            node_passphrase_signature: armored_passphrase_signature,
        },
        unlocked,
    ))
}

/// A passphrase in the shape Proton's own client draws it: 32 random bytes, base64.
///
/// Base64 rather than the raw bytes because a passphrase in this format has to survive being read as text by every client
/// that unlocks the key — the SDK's own comment says the raw-bytes form waits on that.
pub(super) fn random_passphrase() -> String {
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

    /// The key a generated node was given, unlocked the way a download unlocks it: through the folder that holds it and the
    /// address key that signed its passphrase.
    fn unlocked_through_parent(identity: &NewNode) -> SignedSecretKey {
        let parent = unlocked_key(
            parent_locked_key().as_bytes(),
            parent_passphrase().as_bytes(),
        )
        .expect("the folder key must unlock");
        let signer = crate::proton::public_key(signer().as_bytes()).expect("the signer must parse");
        crate::proton::hierarchy::unlock_child_with(
            &parent,
            identity.node_key.as_bytes(),
            identity.node_passphrase.as_bytes(),
            identity.node_passphrase_signature.as_bytes(),
            &signer,
        )
        .expect("the generated node must unlock through the folder it was created in")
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

    /// One folder key from the recorded tree, as the armor and the passphrase that opens it.
    ///
    /// The tree is the one fixture with two folders in it, which is what a move needs: a node that is readable through the
    /// folder it leaves is the thing a move has to change.
    fn tree_folder(index: usize) -> (String, String) {
        let tree = fixtures::load("drive-tree");
        let node = &tree["nodes"].as_array().unwrap()[index];
        (
            fixtures::text(node, &["nodeKey"]).to_string(),
            fixtures::text(node, &["passphrase"]).to_string(),
        )
    }

    fn address() -> (String, String) {
        let vector = fixtures::load("name");
        (
            fixtures::text(&vector, &["address", "lockedKey"]).to_string(),
            fixtures::text(&vector, &["address", "passphrase"]).to_string(),
        )
    }

    #[test]
    fn a_moved_node_is_readable_through_the_folder_it_moved_into_and_not_the_one_it_left() {
        let (photos_key, photos_passphrase) = tree_folder(1);
        let (root_key, root_passphrase) = tree_folder(0);
        let (address_key, address_passphrase) = address();
        let created = new_node(
            photos_key.as_bytes(),
            photos_passphrase.as_bytes(),
            address_key.as_bytes(),
            address_passphrase.as_bytes(),
            "moving.txt",
        )
        .expect("a node must be generated under the folder it starts in");

        let old_parent = unlocked_key(photos_key.as_bytes(), photos_passphrase.as_bytes())
            .expect("the folder unlocks");
        let new_parent = unlocked_key(root_key.as_bytes(), root_passphrase.as_bytes())
            .expect("the folder unlocks");
        let signing = unlocked_key(address_key.as_bytes(), address_passphrase.as_bytes())
            .expect("the address key unlocks");
        let moved = move_node_with(
            &old_parent,
            &new_parent,
            &signing,
            created.node_passphrase.as_bytes(),
            created.node_passphrase_signature.as_bytes(),
            "renamed.txt",
        )
        .expect("a move re-encrypts the name and the passphrase, and needs nothing else");

        assert_eq!(
            "renamed.txt",
            decrypt_name(
                moved.name.as_bytes(),
                root_key.as_bytes(),
                root_passphrase.as_bytes(),
                signer().as_bytes(),
            )
            .expect("the folder the node moved into reads its name"),
            "a move is also a rename, and the new parent's key is what the name is encrypted to"
        );
        assert!(
            decrypt_name(
                moved.name.as_bytes(),
                photos_key.as_bytes(),
                photos_passphrase.as_bytes(),
                signer().as_bytes(),
            )
            .is_err(),
            "the folder the node left must not be able to read the name it carried there"
        );

        unlock_child_key(
            created.node_key.as_bytes(),
            moved.node_passphrase.as_bytes(),
            created.node_passphrase_signature.as_bytes(),
            root_key.as_bytes(),
            root_passphrase.as_bytes(),
            signer().as_bytes(),
        )
        .expect(
            "the node opens through the folder it moved into, with the passphrase signature the link already carries",
        );
        assert!(
            unlock_child_key(
                created.node_key.as_bytes(),
                created.node_passphrase.as_bytes(),
                created.node_passphrase_signature.as_bytes(),
                root_key.as_bytes(),
                root_passphrase.as_bytes(),
                signer().as_bytes(),
            )
            .is_err(),
            "the old passphrase is sealed to the folder the node left, so the new one cannot open it"
        );
    }

    #[test]
    fn a_move_refuses_a_passphrase_the_address_key_did_not_sign() {
        let (photos_key, photos_passphrase) = tree_folder(1);
        let (root_key, root_passphrase) = tree_folder(0);
        let (address_key, address_passphrase) = address();
        let created = new_node(
            photos_key.as_bytes(),
            photos_passphrase.as_bytes(),
            address_key.as_bytes(),
            address_passphrase.as_bytes(),
            "moving.txt",
        )
        .expect("a node must be generated");

        let tree = fixtures::load("drive-tree");
        let old_parent = unlocked_key(photos_key.as_bytes(), photos_passphrase.as_bytes())
            .expect("the folder unlocks");
        let new_parent = unlocked_key(root_key.as_bytes(), root_passphrase.as_bytes())
            .expect("the folder unlocks");
        let other = unlocked_key(
            fixtures::text(&tree, &["address", "lockedKey"]).as_bytes(),
            fixtures::text(&tree, &["address", "passphrase"]).as_bytes(),
        )
        .expect("another address key unlocks");
        let failure = move_node_with(
            &old_parent,
            &new_parent,
            &other,
            created.node_passphrase.as_bytes(),
            created.node_passphrase_signature.as_bytes(),
            "renamed.txt",
        )
        .expect_err("another address key is not the one that signed this node's passphrase");

        assert!(
            failure
                .to_string()
                .contains("not signed by the address key"),
            "the refusal names the signature: {failure}"
        );
    }

    #[test]
    fn a_move_through_the_wrong_folder_cannot_open_the_passphrase() {
        let (photos_key, photos_passphrase) = tree_folder(1);
        let (root_key, root_passphrase) = tree_folder(0);
        let (address_key, address_passphrase) = address();
        let created = new_node(
            photos_key.as_bytes(),
            photos_passphrase.as_bytes(),
            address_key.as_bytes(),
            address_passphrase.as_bytes(),
            "moving.txt",
        )
        .expect("a node must be generated");

        let wrong_old = unlocked_key(root_key.as_bytes(), root_passphrase.as_bytes())
            .expect("the folder unlocks");
        let new_parent = unlocked_key(photos_key.as_bytes(), photos_passphrase.as_bytes())
            .expect("the folder unlocks");
        let signing = unlocked_key(address_key.as_bytes(), address_passphrase.as_bytes())
            .expect("the address key unlocks");
        let failure = move_node_with(
            &wrong_old,
            &new_parent,
            &signing,
            created.node_passphrase.as_bytes(),
            created.node_passphrase_signature.as_bytes(),
            "renamed.txt",
        )
        .expect_err("the wrong old parent cannot open a passphrase sealed to another folder");

        assert!(
            failure.to_string().contains("wrong key for this node"),
            "the refusal says which key was wrong: {failure}"
        );
    }

    #[test]
    fn a_folders_hash_key_is_the_key_its_own_children_are_indexed_under() {
        let folder = new_folder(
            parent_locked_key().as_bytes(),
            parent_passphrase().as_bytes(),
            fixtures::text(&fixtures::load("name"), &["address", "lockedKey"]).as_bytes(),
            fixtures::text(&fixtures::load("name"), &["address", "passphrase"]).as_bytes(),
            "a-subfolder",
        )
        .expect("a folder must be generated");

        let node = unlocked_through_parent(&folder.identity);

        let hash_key =
            crate::proton::names::decrypt_node_secret_with(&node, folder.hash_key.as_bytes())
                .expect("a folder's own hash key must decrypt with the folder's key");

        assert_eq!(
            32,
            base64::engine::general_purpose::STANDARD
                .decode(String::from_utf8(hash_key.clone()).expect("the key is base64 text"))
                .expect("the key decodes")
                .len(),
            "Proton draws the hash key as 32 random bytes in base64, so that it survives being read as text"
        );

        let other = new_folder(
            parent_locked_key().as_bytes(),
            parent_passphrase().as_bytes(),
            fixtures::text(&fixtures::load("name"), &["address", "lockedKey"]).as_bytes(),
            fixtures::text(&fixtures::load("name"), &["address", "passphrase"]).as_bytes(),
            "another-subfolder",
        )
        .expect("a second folder must be generated");
        assert_ne!(
            folder.hash_key, other.hash_key,
            "two folders that shared a hash key would make the same name hash the same way in both"
        );
    }

    #[test]
    fn a_files_content_key_is_the_one_its_packet_carries() {
        let file = new_file(
            parent_locked_key().as_bytes(),
            parent_passphrase().as_bytes(),
            fixtures::text(&fixtures::load("name"), &["address", "lockedKey"]).as_bytes(),
            fixtures::text(&fixtures::load("name"), &["address", "passphrase"]).as_bytes(),
            "wattsync-report.txt",
        )
        .expect("a file must be generated");

        let node = unlocked_through_parent(&file.identity);

        let unwrapped =
            crate::proton::contentkey::unwrap_content_key_with(&node, &file.content_key_packet)
                .expect(
                "the packet an upload sends must unwrap to the key its blocks are encrypted with",
            );

        assert_eq!("aes256", unwrapped.algorithm);
        assert_eq!(
            file.content_key.data.as_slice(),
            unwrapped.data.as_slice(),
            "a download that unwraps this packet must find the key the upload encrypted with"
        );
    }

    #[test]
    fn a_block_encrypted_with_a_generated_content_key_is_one_the_same_key_reads() {
        let file = new_file(
            parent_locked_key().as_bytes(),
            parent_passphrase().as_bytes(),
            fixtures::text(&fixtures::load("name"), &["address", "lockedKey"]).as_bytes(),
            fixtures::text(&fixtures::load("name"), &["address", "passphrase"]).as_bytes(),
            "wattsync-report.txt",
        )
        .expect("a file must be generated");

        let plaintext = b"hello world";
        let block = crate::proton::encrypt_block(&file.content_key, plaintext)
            .expect("a generated content key must encrypt a block");

        let read = crate::proton::decrypt_block(&file.content_key, &block)
            .expect("the key the packet carries must read the block back");
        assert_eq!(plaintext.as_slice(), read.as_slice());

        let node = unlocked_through_parent(&file.identity);
        let public =
            crate::proton::hierarchy::armor_unlocked(&node).expect("the node key must armor");
        crate::proton::hierarchy::verify_passphrase_signature(
            file.content_key_packet_signature.as_bytes(),
            file.content_key.data.as_slice(),
            &public,
        )
        .expect("the content key's signature must be the node key's over the key's own bytes");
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
