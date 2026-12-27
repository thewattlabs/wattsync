//! Proton's key hierarchy as a registry of handles.
//!
//! The functions beside this file take key material as bytes: a node key arrives locked with a passphrase, is
//! unlocked, and answers its fingerprint, because nothing outside Rust needs the key itself. That is enough for a
//! single unlock and not enough for a tree walk, where a parent key is needed again for each of its children and
//! passing it back in each time would mean handing it out first.
//!
//! [`ProtonKeyring`] keeps the unlocked keys instead and answers a [`KeyHandle`] for each one. A child is unlocked
//! *through its parent's handle*, a name is decrypted through its parent's handle, and no decrypted key travels to a
//! caller or back. A handle means nothing outside the registry that issued it — it is not a fingerprint and not an
//! offset a caller could compute — and [`ProtonKeyring::close`] retires one, after which using it is
//! [`CryptoError::UnknownHandle`] rather than an accidental success.
//!
//! An entry is the armored private key in a buffer that `zeroize` wipes when the entry is dropped. Armor rather than
//! an rPGP key type because that type does not zeroize on drop and this does; the armor is re-parsed on each use,
//! which is the cheaper half of every operation that uses it.

use std::collections::HashMap;

use zeroize::Zeroizing;

use crate::error::CryptoError;
use crate::proton::{
    self, armor_unlocked, fingerprint, parse_unlocked, public_key_of, unlocked_key, ContentKey,
    ExtendedAttributes, MoveTarget, NewFile, NewFolder, NewNode, SignedPublicKey, SignedSecretKey,
};
use crate::srp;

/// A key the registry holds, as an opaque number.
///
/// The value is what a caller stores between calls; it carries no key material and says nothing about the key it
/// names. Handles are never reused within a registry, so a handle that was closed stays unknown rather than naming
/// whatever key came after it.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct KeyHandle(u64);

impl KeyHandle {
    /// The number itself, for a boundary that has to carry a handle as a primitive.
    pub fn value(self) -> u64 {
        self.0
    }

    /// Rebuild a handle from a number a boundary carried, as `KeyHandle::from` would not: a `From<u64>` would make
    /// it easy to pass an unrelated number where a handle belongs.
    pub fn from_value(value: u64) -> Self {
        Self(value)
    }
}

/// The unlocked keys a run holds, addressed by handle.
pub struct ProtonKeyring {
    entries: HashMap<u64, Zeroizing<Vec<u8>>>,
    next: u64,
}

impl Default for ProtonKeyring {
    fn default() -> Self {
        Self::new()
    }
}

impl ProtonKeyring {
    pub fn new() -> Self {
        Self {
            entries: HashMap::new(),
            next: 1,
        }
    }

    /// Unlock a key with a passphrase it is locked with and keep it.
    ///
    /// This is the entry point for an address key, whose passphrase is either derived from the login password or
    /// carried in the key's `Token`; the levels below it are reached through [`ProtonKeyring::unlock_child`].
    pub fn unlock(
        &mut self,
        locked_armor: &[u8],
        passphrase: &[u8],
    ) -> Result<KeyHandle, CryptoError> {
        let key = unlocked_key(locked_armor, passphrase)?;
        self.insert(&key)
    }

    /// Unlock the account key with the login password and its own salt, and keep it.
    ///
    /// The account key's passphrase is not one a caller ever holds: it is derived from the login password and the
    /// per-key salt `/core/v4/keys/salts` returns. That derivation therefore lives beside the ring rather than being
    /// repeated by every caller that wants the key, and it is the whole of what stands in front of the address keys
    /// below it.
    pub fn unlock_account(
        &mut self,
        locked_armor: &[u8],
        password: &[u8],
        key_salt: &[u8],
    ) -> Result<KeyHandle, CryptoError> {
        let key_password = srp::key_password(password, key_salt)?;
        let key = unlocked_key(locked_armor, &key_password)?;
        self.insert(&key)
    }

    /// Unlock an address key through the passphrase the server encrypted to the account key it belongs to.
    ///
    /// The passphrase is carried rather than derived: `encrypted_token` is the key's `Token` field, an OpenPGP
    /// message encrypted *to* the account key, and `token_signature` is the detached signature over that passphrase.
    /// The account key is the parent and the signer at once, and the signature is verified before the address key is
    /// unlocked — a server that could hand over a passphrase it chose together with a key of its choosing would hold
    /// the address.
    pub fn unlock_address(
        &mut self,
        account: KeyHandle,
        address_key_armor: &[u8],
        encrypted_token: &[u8],
        token_signature: &[u8],
    ) -> Result<KeyHandle, CryptoError> {
        let account_key = self.key(account)?;
        let address = proton::unlock_address_with(
            &account_key,
            address_key_armor,
            encrypted_token,
            token_signature,
        )?;
        self.insert(&address)
    }

    /// Unlock a key one level below `parent`, through the passphrase that parent descends from.
    ///
    /// The signature over the recovered passphrase is verified against `signer` before the key is unlocked, the same
    /// order as [`proton::unlock_child_key`], which is the point of keeping that order in one place per call.
    pub fn unlock_child(
        &mut self,
        parent: KeyHandle,
        locked_armor: &[u8],
        encrypted_passphrase: &[u8],
        passphrase_signature: &[u8],
        signer: KeyHandle,
    ) -> Result<KeyHandle, CryptoError> {
        let parent_key = self.key(parent)?;
        let signer_key = self.public_key(signer)?;
        let child = proton::unlock_child_with(
            &parent_key,
            locked_armor,
            encrypted_passphrase,
            passphrase_signature,
            &signer_key,
        )?;
        self.insert(&child)
    }

    /// A node name, decrypted with its parent's key and verified against the signer.
    pub fn decrypt_name(
        &self,
        parent: KeyHandle,
        encrypted_name: &[u8],
        signer: KeyHandle,
    ) -> Result<String, CryptoError> {
        let parent_key = self.key(parent)?;
        let signer_key = self.public_key(signer)?;
        proton::decrypt_name_with(&parent_key, encrypted_name, &signer_key)
    }

    /// The content key a file's revisions are encrypted with.
    pub fn unwrap_content_key(
        &self,
        node: KeyHandle,
        content_key_packet_base64: &str,
    ) -> Result<ContentKey, CryptoError> {
        let node_key = self.key(node)?;
        proton::unwrap_content_key_with(&node_key, content_key_packet_base64)
    }

    /// A revision's extended attributes, verified against the signer.
    pub fn decrypt_xattr(
        &self,
        node: KeyHandle,
        encrypted_xattr: &[u8],
        signer: KeyHandle,
    ) -> Result<ExtendedAttributes, CryptoError> {
        let node_key = self.key(node)?;
        let signer_key = self.public_key(signer)?;
        ExtendedAttributes::decrypt_with(&node_key, encrypted_xattr, &signer_key)
    }

    /// The hash Proton indexes a name by, computed with the folder's own hash key, which never crosses this boundary.
    ///
    /// `encrypted_hash_key` is the folder's `NodeHashKey` — a message the folder's key encrypts — and the answer is the
    /// hex digest the service stores. A hash key is a symmetric secret no caller has any use for on its own, so it is
    /// decrypted, used and dropped here rather than handed out.
    pub fn lookup_hash(
        &self,
        folder: KeyHandle,
        encrypted_hash_key: &[u8],
        name: &str,
    ) -> Result<String, CryptoError> {
        let key = self.key(folder)?;
        let hash_key = proton::decrypt_node_secret_with(&key, encrypted_hash_key)?;
        Ok(proton::lookup_hash(name, &hash_key))
    }

    /// Verify the detached signature a revision carries over its block digests.
    ///
    /// The signed bytes are the digests themselves, decoded and concatenated in block order, so a caller hands over the
    /// digests the revision declares rather than a buffer it assembled — the framing is Proton's and it stays in the
    /// library with the rest of the wire knowledge. A digest that is not base64, a signature that does not parse and a
    /// signature by another key are each a refusal: nothing is downloaded on the strength of any of them.
    pub fn verify_manifest(
        &self,
        signer: KeyHandle,
        digests_base64: &[&str],
        manifest_signature: &[u8],
    ) -> Result<(), CryptoError> {
        let signer_key = self.public_key(signer)?;
        proton::manifest::verify_manifest_with(digests_base64, manifest_signature, &signer_key)
    }

    /// Seal a revision's attributes into the `XAttr` an upload commits.
    ///
    /// [`ProtonKeyring::decrypt_xattr`]'s mirror: encrypted to the node key, signed by the address key inside the same
    /// message. Both keys are already held, so nothing here takes key material — which is also why an upload cannot seal
    /// attributes to a key it does not hold.
    pub fn encrypt_xattr(
        &self,
        node: KeyHandle,
        signer: KeyHandle,
        attributes: &ExtendedAttributes,
    ) -> Result<String, CryptoError> {
        let node_key = self.key(node)?;
        let signer_key = self.key(signer)?;
        attributes.encrypt_with(&node_key, &signer_key)
    }

    /// The identity of a node that does not exist yet: its key, the passphrase that key is locked with, and its name.
    ///
    /// A create request needs four values and this is where they come from: `Name`, `NodeKey`, `NodePassphrase` and
    /// `NodePassphraseSignature`. The passphrase is drawn, used to lock the new key, encrypted to the folder the node is
    /// created in, and dropped inside this call — what comes back is armor a caller can send and cannot open, so the one
    /// value that would let it read the node it just asked for never leaves the crate.
    ///
    /// [parent] is the folder's key and [signer] the address key: the parent encrypts the name and the passphrase, the
    /// address key signs both. A node that signed its own name would be a node whose name the service could invent,
    /// because the service can read the parent it was created with.
    pub fn new_node(
        &self,
        parent: KeyHandle,
        signer: KeyHandle,
        name: &str,
    ) -> Result<NewNode, CryptoError> {
        let parent_key = self.key(parent)?;
        let signer_key = self.key(signer)?;
        super::node::new_node_with(&parent_key, &signer_key, name)
    }

    /// A folder's identity and the hash key its own children will be indexed under.
    ///
    /// [`ProtonKeyring::new_node`] plus the one value a folder needs that a file does not. Both are generated here because
    /// the hash key is sealed to the folder's own key, which is unlocked only for the length of this call.
    pub fn new_folder(
        &self,
        parent: KeyHandle,
        signer: KeyHandle,
        name: &str,
    ) -> Result<NewFolder, CryptoError> {
        let parent_key = self.key(parent)?;
        let signer_key = self.key(signer)?;
        super::node::new_folder_with(&parent_key, &signer_key, name)
    }

    /// A file's identity and the content key its blocks are encrypted with.
    ///
    /// The content key is the only key material a write needs to hold: the blocks of the revision are encrypted with it, and
    /// the packet beside it is what lets a later reader recover the same key from the file's node key. It comes back as a
    /// [`ContentKey`] rather than through a handle because the block cipher takes it by value — the same shape
    /// [`ProtonKeyring::unwrap_content_key`] answers for a download.
    pub fn new_file(
        &self,
        parent: KeyHandle,
        signer: KeyHandle,
        name: &str,
    ) -> Result<NewFile, CryptoError> {
        let parent_key = self.key(parent)?;
        let signer_key = self.key(signer)?;
        super::node::new_file_with(&parent_key, &signer_key, name)
    }

    /// The name and passphrase of a node, re-encrypted to the folder it is moving into.
    ///
    /// Two values change when a node moves and this is both of them: a name is encrypted to the folder it sits in and so
    /// is the passphrase its key is locked with, so a move is the one operation that has to open the second — with the
    /// key of the folder the node is leaving — and seal it again. It happens inside this call, which is why a move needs
    /// no passphrase from a caller and no key material either.
    ///
    /// [old_parent] and [new_parent] are folder keys the ring holds, [signer] is the address key that signs the new name
    /// and is checked against the signature the link already carries over its passphrase. Nothing here re-signs the
    /// passphrase: the signature is over the plaintext, so the one the service already has is still the right one.
    pub fn move_node(
        &self,
        old_parent: KeyHandle,
        new_parent: KeyHandle,
        signer: KeyHandle,
        encrypted_passphrase: &[u8],
        passphrase_signature: &[u8],
        name: &str,
    ) -> Result<MoveTarget, CryptoError> {
        let old_parent_key = self.key(old_parent)?;
        let new_parent_key = self.key(new_parent)?;
        let signer_key = self.key(signer)?;
        super::node::move_node_with(
            &old_parent_key,
            &new_parent_key,
            &signer_key,
            encrypted_passphrase,
            passphrase_signature,
            name,
        )
    }

    /// Sign a revision's manifest with a key that is held: the detached signature an upload commits.
    ///
    /// The mirror of [`ProtonKeyring::verify_manifest`], over the same value — the digests a revision declares, decoded and
    /// concatenated in block order — so an upload and a download cannot drift apart in what they think is signed. Signing
    /// is the one thing a keyring does that produces a secret rather than answering a question, and what it produces is a
    /// signature: the key itself still does not leave the crate.
    pub fn sign_manifest(
        &self,
        signer: KeyHandle,
        digests_base64: &[&str],
    ) -> Result<String, CryptoError> {
        let signer_key = self.key(signer)?;
        proton::manifest::sign_manifest_with(digests_base64, &signer_key)
    }

    /// The armored public half of a key that is held, which is what a signature check takes.
    /// The armored signature a v2 block-place request carries beside a block.
    ///
    /// The block's plaintext, signed by the content signing key and sealed to the file key: what
    /// `RevisionCryptography.EncryptContentBlockAsync` in the reference C# client builds before armoring. Both keys are
    /// handles, so neither travels to the caller.
    pub fn block_signature(
        &self,
        signer: KeyHandle,
        file_key: KeyHandle,
        plaintext: &[u8],
    ) -> Result<String, CryptoError> {
        let signer = self.key(signer)?;
        let file_key = self.key(file_key)?;
        proton::block_signature(plaintext, &signer, &file_key)
    }

    /// The token a v2 block-place request carries beside a block.
    ///
    /// The revision's content key packet, as the link hands it over, decides the code; the block's ciphertext decides the
    /// rest. The packet is base64 in every answer this client has, and a packet that is not base64 is malformed input
    /// rather than a mismatch.
    pub fn verification_token(
        &self,
        content_key_packet_base64: &str,
        encrypted: &[u8],
    ) -> Result<Vec<u8>, CryptoError> {
        use base64::Engine as _;
        let packet = base64::engine::general_purpose::STANDARD
            .decode(content_key_packet_base64.trim())
            .map_err(|e| {
                CryptoError::InvalidInput(format!("a content key packet is not base64: {e}"))
            })?;
        let code = proton::verification_code(&packet)?;
        Ok(proton::verification_token(&code, encrypted).to_vec())
    }

    pub fn public_key_armor(&self, handle: KeyHandle) -> Result<Vec<u8>, CryptoError> {
        let key = self.key(handle)?;
        public_key_of(&key)
            .to_armored_string(Default::default())
            .map(|armor| armor.into_bytes())
            .map_err(|e| CryptoError::InvalidInput(format!("the public key does not armor: {e}")))
    }

    /// The fingerprint of a key that is held, for a caller that has to say which key it means.
    pub fn fingerprint(&self, handle: KeyHandle) -> Result<String, CryptoError> {
        Ok(fingerprint(&self.key(handle)?))
    }

    /// Retire a handle, wiping the key it names. Answers whether the handle was known.
    ///
    /// Closing twice is not an error: the second close has nothing left to wipe, and a caller unwinding a tree walk
    /// should not have to remember which keys it already dropped.
    pub fn close(&mut self, handle: KeyHandle) -> bool {
        self.entries.remove(&handle.0).is_some()
    }

    pub fn len(&self) -> usize {
        self.entries.len()
    }

    pub fn is_empty(&self) -> bool {
        self.entries.is_empty()
    }

    fn insert(&mut self, key: &SignedSecretKey) -> Result<KeyHandle, CryptoError> {
        let handle = KeyHandle(self.next);
        self.next += 1;
        self.entries
            .insert(handle.0, Zeroizing::new(armor_unlocked(key)?));
        Ok(handle)
    }

    fn key(&self, handle: KeyHandle) -> Result<SignedSecretKey, CryptoError> {
        let armor = self
            .entries
            .get(&handle.0)
            .ok_or(CryptoError::UnknownHandle(handle.0))?;
        parse_unlocked(armor)
    }

    fn public_key(&self, handle: KeyHandle) -> Result<SignedPublicKey, CryptoError> {
        Ok(public_key_of(&self.key(handle)?))
    }
}

/// The keyrings a process holds, addressed by id, for boundaries that cannot carry a Rust value.
///
/// The native surface is what this exists for: a Kotlin object cannot keep a [`ProtonKeyring`] itself, so an id
/// stands in for it and the keys stay here. Ids come from a counter and are never reused, so an id that was
/// dropped is unknown rather than naming the keyring created after it.
pub mod registry {
    use std::collections::HashMap;
    use std::sync::atomic::{AtomicU64, Ordering};
    use std::sync::{Mutex, OnceLock};

    use super::ProtonKeyring;
    use crate::error::CryptoError;

    static KEYRINGS: OnceLock<Mutex<HashMap<u64, ProtonKeyring>>> = OnceLock::new();
    static NEXT_ID: AtomicU64 = AtomicU64::new(1);

    /// Create an empty keyring and answer the id it is held under.
    pub fn create() -> Result<u64, CryptoError> {
        let id = NEXT_ID.fetch_add(1, Ordering::Relaxed);
        let mut rings = all()?;
        rings.insert(id, ProtonKeyring::new());
        Ok(id)
    }

    /// Run one operation against the keyring held under `id`.
    pub fn call<T>(
        id: u64,
        operation: impl FnOnce(&mut ProtonKeyring) -> Result<T, CryptoError>,
    ) -> Result<T, CryptoError> {
        let mut rings = all()?;
        let keyring = rings.get_mut(&id).ok_or(CryptoError::UnknownKeyring(id))?;
        operation(keyring)
    }

    /// Drop the keyring held under `id`, wiping every key it still holds. Answers whether it was there.
    pub fn drop_keyring(id: u64) -> Result<bool, CryptoError> {
        let mut rings = all()?;
        Ok(rings.remove(&id).is_some())
    }

    /// How many keyrings the process holds, which is what a leak shows up in.
    pub fn count() -> Result<usize, CryptoError> {
        Ok(all()?.len())
    }

    fn all() -> Result<std::sync::MutexGuard<'static, HashMap<u64, ProtonKeyring>>, CryptoError> {
        KEYRINGS
            .get_or_init(|| Mutex::new(HashMap::new()))
            .lock()
            .map_err(|_| {
                CryptoError::InvalidInput("the keyring registry lock was poisoned".to_string())
            })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use base64::Engine;
    use serde_json::Value;

    fn vector(name: &str) -> Value {
        let json = match name {
            "drive-tree" => include_str!("../../tests/vectors/proton/drive-tree.json"),
            "user-key" => include_str!("../../tests/vectors/proton/user-key.json"),
            "address-key" => include_str!("../../tests/vectors/proton/address-key.json"),
            "name" => include_str!("../../tests/vectors/proton/name.json"),
            "content-key" => include_str!("../../tests/vectors/proton/content-key.json"),
            "xattr" => include_str!("../../tests/vectors/proton/xattr.json"),
            "file" => include_str!("../../tests/vectors/proton/drive/file.json"),
            other => panic!("no vector named {other}"),
        };
        serde_json::from_str(json).unwrap()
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

    fn unlock_address(ring: &mut ProtonKeyring, tree: &Value) -> KeyHandle {
        ring.unlock(
            text(tree, &["address", "lockedKey"]).as_bytes(),
            text(tree, &["address", "passphrase"]).as_bytes(),
        )
        .expect("the address key must unlock")
    }

    fn key_salt(vector: &Value) -> Vec<u8> {
        base64::engine::general_purpose::STANDARD
            .decode(text(vector, &["keySalt"]))
            .expect("the recorded salt is base64")
    }

    #[test]
    fn a_manifest_signed_through_a_handle_is_one_the_same_key_verifies() {
        let tree = vector("drive-tree");
        let file = vector("file");
        let digests: Vec<String> = file["Revision"]["Blocks"]
            .as_array()
            .unwrap()
            .iter()
            .map(|block| block["Hash"].as_str().unwrap().to_string())
            .collect();
        let declared: Vec<&str> = digests.iter().map(String::as_str).collect();

        let mut ring = ProtonKeyring::new();
        let address = unlock_address(&mut ring, &tree);

        let signature = ring
            .sign_manifest(address, &declared)
            .expect("an address key that signs is a key that can sign a manifest");

        ring.verify_manifest(address, &declared, signature.as_bytes())
            .expect("what this tree signs is what this tree verifies");

        assert!(
            ring.verify_manifest(address, &declared[1..], signature.as_bytes())
                .is_err(),
            "a signature over one manifest does not cover another"
        );
        assert_eq!(
            1,
            ring.len(),
            "signing adds nothing to the ring: the key that signs is the key that is already held"
        );
    }

    /// One node of the recorded tree, by its position in it: the root first, the folder below it second.
    fn tree_node(tree: &Value, index: usize) -> &Value {
        &tree["nodes"].as_array().expect("the tree has nodes")[index]
    }

    #[test]
    fn a_node_moved_through_handles_is_readable_through_the_folder_it_moved_into() {
        let names = vector("name");
        let tree = vector("drive-tree");
        let mut ring = ProtonKeyring::new();
        let address = unlock_address(&mut ring, &names);
        let photos = ring
            .unlock(
                text(tree_node(&tree, 1), &["nodeKey"]).as_bytes(),
                text(tree_node(&tree, 1), &["passphrase"]).as_bytes(),
            )
            .expect("the folder the node starts in must unlock");
        let root = ring
            .unlock(
                text(tree_node(&tree, 0), &["nodeKey"]).as_bytes(),
                text(tree_node(&tree, 0), &["passphrase"]).as_bytes(),
            )
            .expect("the folder the node moves into must unlock");

        let created = ring
            .new_node(photos, address, "moving.txt")
            .expect("a node must be generated");
        let moved = ring
            .move_node(
                photos,
                root,
                address,
                created.node_passphrase.as_bytes(),
                created.node_passphrase_signature.as_bytes(),
                "renamed.txt",
            )
            .expect("a move re-encrypts the name and the passphrase");

        assert_eq!(
            3,
            ring.len(),
            "a move adds nothing to the ring: the passphrase it had to open never leaves the crate"
        );

        let signer = ring.public_key_armor(address).expect("the signer armors");
        assert_eq!(
            "renamed.txt",
            super::super::decrypt_name(
                moved.name.as_bytes(),
                text(tree_node(&tree, 0), &["nodeKey"]).as_bytes(),
                text(tree_node(&tree, 0), &["passphrase"]).as_bytes(),
                &signer,
            )
            .expect("the folder the node moved into reads the name it was given")
        );
        super::super::unlock_child_key(
            created.node_key.as_bytes(),
            moved.node_passphrase.as_bytes(),
            created.node_passphrase_signature.as_bytes(),
            text(tree_node(&tree, 0), &["nodeKey"]).as_bytes(),
            text(tree_node(&tree, 0), &["passphrase"]).as_bytes(),
            &signer,
        )
        .expect("the node opens through the folder it moved into, with the signature the link already carries");
    }

    #[test]
    fn a_node_created_through_handles_is_one_the_parent_unlocks() {
        let names = vector("name");
        let mut ring = ProtonKeyring::new();
        let address = unlock_address(&mut ring, &names);
        let parent = ring
            .unlock(
                text(&names, &["parent", "lockedKey"]).as_bytes(),
                text(&names, &["parent", "passphrase"]).as_bytes(),
            )
            .expect("the folder key must unlock");

        let node = ring
            .new_node(parent, address, "wattsync-report.txt")
            .expect("a node must be generated");

        assert_eq!(
            2,
            ring.len(),
            "creating a node adds nothing to the ring: its key is sent, not held"
        );

        let signer = ring.public_key_armor(address).expect("the signer armors");
        super::super::unlock_child_key(
            node.node_key.as_bytes(),
            node.node_passphrase.as_bytes(),
            node.node_passphrase_signature.as_bytes(),
            text(&names, &["parent", "lockedKey"]).as_bytes(),
            text(&names, &["parent", "passphrase"]).as_bytes(),
            &signer,
        )
        .expect("the node a ring created must unlock the way a download unlocks it");

        assert_eq!(
            "wattsync-report.txt",
            super::super::decrypt_name(
                node.name.as_bytes(),
                text(&names, &["parent", "lockedKey"]).as_bytes(),
                text(&names, &["parent", "passphrase"]).as_bytes(),
                &signer,
            )
            .expect("the name a ring created must decrypt and verify")
        );
    }

    #[test]
    fn a_file_created_through_handles_carries_a_content_key_the_ring_unwraps() {
        let names = vector("name");
        let mut ring = ProtonKeyring::new();
        let address = unlock_address(&mut ring, &names);
        let parent = ring
            .unlock(
                text(&names, &["parent", "lockedKey"]).as_bytes(),
                text(&names, &["parent", "passphrase"]).as_bytes(),
            )
            .expect("the folder key must unlock");

        let file = ring
            .new_file(parent, address, "wattsync-report.txt")
            .expect("a file must be generated");

        let node = ring
            .unlock_child(
                parent,
                file.identity.node_key.as_bytes(),
                file.identity.node_passphrase.as_bytes(),
                file.identity.node_passphrase_signature.as_bytes(),
                address,
            )
            .expect("the file a ring created must unlock the way a download unlocks it");

        let unwrapped = ring
            .unwrap_content_key(node, &file.content_key_packet)
            .expect("the packet must unwrap to the key the blocks were encrypted with");
        assert_eq!(file.content_key.data.as_slice(), unwrapped.data.as_slice());

        let folder = ring
            .new_folder(parent, address, "a-subfolder")
            .expect("a folder must be generated");
        assert!(
            folder.hash_key.starts_with("-----BEGIN PGP MESSAGE-----"),
            "a folder's hash key travels as a message its own key encrypts: {}",
            folder.hash_key
        );
    }

    #[test]
    fn a_manifest_is_verified_through_the_handle_of_the_key_that_signed_it() {
        let tree = vector("drive-tree");
        let file = vector("file");
        let revision = file.get("Revision").unwrap();
        let digests: Vec<String> = revision["Blocks"]
            .as_array()
            .unwrap()
            .iter()
            .map(|block| block["Hash"].as_str().unwrap().to_string())
            .collect();
        let declared: Vec<&str> = digests.iter().map(String::as_str).collect();
        let signature = text(revision, &["ManifestSignature"]);

        let mut ring = ProtonKeyring::new();
        let address = unlock_address(&mut ring, &tree);

        ring.verify_manifest(address, &declared, signature.as_bytes())
            .expect("the recorded revision's manifest must verify through its own address key");

        let failure = ring
            .verify_manifest(address, &["not base64 at all!"], signature.as_bytes())
            .expect_err("a digest that is not base64 cannot make up the signed value");
        assert!(
            failure.to_string().contains("base64"),
            "the refusal says what could not be read: {failure}"
        );

        let share = ring
            .unlock_child(
                address,
                text(&tree, &["share", "lockedKey"]).as_bytes(),
                text(&tree, &["share", "encryptedPassphrase"]).as_bytes(),
                text(&tree, &["share", "passphraseSignature"]).as_bytes(),
                address,
            )
            .expect("the share key must unlock through the address key");

        assert!(
            ring.verify_manifest(share, &declared, signature.as_bytes())
                .is_err(),
            "the share key did not sign the revision"
        );
    }

    #[test]
    fn the_account_key_unlocks_into_the_ring_and_names_its_fingerprint() {
        let vector = vector("user-key");
        let mut ring = ProtonKeyring::new();

        let account = ring
            .unlock_account(
                text(&vector, &["lockedPrivateKey"]).as_bytes(),
                text(&vector, &["password"]).as_bytes(),
                &key_salt(&vector),
            )
            .expect("the reference key must unlock");

        assert_eq!(
            text(&vector, &["fingerprintHex"]),
            ring.fingerprint(account).unwrap()
        );
        assert_eq!(1, ring.len());
    }

    #[test]
    fn a_wrong_password_keeps_nothing_and_says_which_step_failed() {
        let vector = vector("user-key");
        let mut ring = ProtonKeyring::new();

        let error = ring
            .unlock_account(
                text(&vector, &["lockedPrivateKey"]).as_bytes(),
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
        assert!(ring.is_empty(), "a refused unlock must not be kept");
    }

    #[test]
    fn a_salt_of_the_wrong_size_is_refused_before_anything_is_decrypted() {
        let vector = vector("user-key");
        let mut ring = ProtonKeyring::new();

        let error = ring
            .unlock_account(
                text(&vector, &["lockedPrivateKey"]).as_bytes(),
                text(&vector, &["password"]).as_bytes(),
                &[0u8; 8],
            )
            .expect_err("a short key salt is not the shape Proton sends");

        assert!(matches!(error, CryptoError::InvalidInput(_)), "{error}");
        assert!(ring.is_empty());
    }

    #[test]
    fn the_address_key_unlocks_through_the_token_the_account_key_holds() {
        let vector = vector("address-key");
        let mut ring = ProtonKeyring::new();

        let account = ring
            .unlock_account(
                text(&vector, &["accountKey"]).as_bytes(),
                text(&vector, &["password"]).as_bytes(),
                &key_salt(&vector),
            )
            .expect("the recorded account key must unlock");
        assert_eq!(
            text(&vector, &["accountFingerprint"]),
            ring.fingerprint(account).unwrap()
        );

        let address = ring
            .unlock_address(
                account,
                text(&vector, &["addressKey"]).as_bytes(),
                text(&vector, &["encryptedToken"]).as_bytes(),
                text(&vector, &["tokenSignature"]).as_bytes(),
            )
            .expect("the recorded address key must unlock");

        assert_eq!(
            text(&vector, &["addressFingerprint"]),
            ring.fingerprint(address).unwrap()
        );
        assert_eq!(2, ring.len(), "the account key and the address key");
    }

    /// The token decrypts and the address key would accept the passphrase it carries, so the only thing that can
    /// refuse this is the signature check — which is the property worth pinning: verification comes before the unlock,
    /// not after it.
    #[test]
    fn a_token_signed_over_something_else_never_becomes_a_key() {
        let vector = vector("address-key");
        let mut ring = ProtonKeyring::new();
        let account = ring
            .unlock_account(
                text(&vector, &["accountKey"]).as_bytes(),
                text(&vector, &["password"]).as_bytes(),
                &key_salt(&vector),
            )
            .expect("the recorded account key must unlock");

        let error = ring
            .unlock_address(
                account,
                text(&vector, &["addressKey"]).as_bytes(),
                text(&vector, &["encryptedToken"]).as_bytes(),
                text(&vector, &["wrongSignature"]).as_bytes(),
            )
            .expect_err("a signature over other data must not vouch for the token");

        assert!(
            error.to_string().contains("not signed by the account key"),
            "the failure must say the signature did not verify: {error}"
        );
        assert_eq!(1, ring.len(), "only the account key is held");
    }

    #[test]
    fn a_token_that_is_not_a_message_is_refused() {
        let vector = vector("address-key");
        let mut ring = ProtonKeyring::new();
        let account = ring
            .unlock_account(
                text(&vector, &["accountKey"]).as_bytes(),
                text(&vector, &["password"]).as_bytes(),
                &key_salt(&vector),
            )
            .expect("the recorded account key must unlock");

        let error = ring
            .unlock_address(
                account,
                text(&vector, &["addressKey"]).as_bytes(),
                b"-----BEGIN NOT A MESSAGE-----",
                text(&vector, &["tokenSignature"]).as_bytes(),
            )
            .expect_err("garbage is not a token");

        assert!(matches!(error, CryptoError::InvalidInput(_)), "{error}");
    }

    #[test]
    fn a_stale_account_handle_cannot_unlock_an_address() {
        let vector = vector("address-key");
        let mut ring = ProtonKeyring::new();
        let account = ring
            .unlock_account(
                text(&vector, &["accountKey"]).as_bytes(),
                text(&vector, &["password"]).as_bytes(),
                &key_salt(&vector),
            )
            .expect("the recorded account key must unlock");
        assert!(ring.close(account));

        let error = ring
            .unlock_address(
                account,
                text(&vector, &["addressKey"]).as_bytes(),
                text(&vector, &["encryptedToken"]).as_bytes(),
                text(&vector, &["tokenSignature"]).as_bytes(),
            )
            .expect_err("a closed handle names nothing");

        assert!(
            matches!(error, CryptoError::UnknownHandle(_)),
            "the failure must be the handle, not the token: {error}"
        );
    }

    #[test]
    fn something_that_is_not_an_armored_key_is_refused() {
        let mut ring = ProtonKeyring::new();
        let error = ring
            .unlock(b"-----BEGIN NOT A KEY-----", b"abc123")
            .expect_err("garbage is not a key");
        assert!(matches!(error, CryptoError::InvalidInput(_)), "{error}");
    }

    #[test]
    fn a_tree_walk_unlocks_every_level_through_the_one_above_it() {
        let tree = vector("drive-tree");
        let mut ring = ProtonKeyring::new();

        let address = unlock_address(&mut ring, &tree);
        let share = ring
            .unlock_child(
                address,
                text(&tree, &["share", "lockedKey"]).as_bytes(),
                text(&tree, &["share", "encryptedPassphrase"]).as_bytes(),
                text(&tree, &["share", "passphraseSignature"]).as_bytes(),
                address,
            )
            .expect("the share key must unlock through the address key");
        assert_eq!(
            text(&tree, &["share", "fingerprintHex"]),
            ring.fingerprint(share).unwrap()
        );

        let root = &tree["nodes"][0];
        let node = ring
            .unlock_child(
                share,
                text(root, &["nodeKey"]).as_bytes(),
                text(root, &["nodePassphrase"]).as_bytes(),
                text(root, &["nodePassphraseSignature"]).as_bytes(),
                address,
            )
            .expect("the node key must unlock through the share key");

        assert_eq!(
            text(root, &["fingerprintHex"]),
            ring.fingerprint(node).unwrap()
        );
        assert_eq!(3, ring.len(), "every level that was unlocked is still held");
    }

    #[test]
    fn a_name_decrypts_through_its_parents_handle() {
        let name = vector("name");
        let mut ring = ProtonKeyring::new();

        let signer = unlock_address(&mut ring, &name);
        let parent = ring
            .unlock(
                text(&name, &["parent", "lockedKey"]).as_bytes(),
                text(&name, &["parent", "passphrase"]).as_bytes(),
            )
            .unwrap();

        for case in name["cases"].as_array().unwrap() {
            assert_eq!(
                text(case, &["plaintext"]),
                ring.decrypt_name(parent, text(case, &["encryptedName"]).as_bytes(), signer)
                    .expect("the name must decrypt")
            );
        }
    }

    #[test]
    fn a_name_whose_signature_does_not_verify_is_refused() {
        let name = vector("name");
        let xattr = vector("xattr");
        let mut ring = ProtonKeyring::new();

        let parent = ring
            .unlock(
                text(&name, &["parent", "lockedKey"]).as_bytes(),
                text(&name, &["parent", "passphrase"]).as_bytes(),
            )
            .unwrap();
        let other = unlock_address(&mut ring, &xattr);

        let error = ring
            .decrypt_name(
                parent,
                text(&name["cases"][0], &["encryptedName"]).as_bytes(),
                other,
            )
            .expect_err("a name signed by another key must be refused");
        assert!(
            error.to_string().contains("not signed by the address key"),
            "the failure must name the signature: {error}"
        );
    }

    #[test]
    fn a_content_key_unwraps_through_the_node_handle() {
        let content_key = vector("content-key");
        let mut ring = ProtonKeyring::new();

        let node = ring
            .unlock(
                text(&content_key, &["node", "lockedKey"]).as_bytes(),
                text(&content_key, &["node", "passphrase"]).as_bytes(),
            )
            .unwrap();
        let unwrapped = ring
            .unwrap_content_key(node, text(&content_key, &["contentKeyPacket"]))
            .expect("the content key must unwrap");

        assert_eq!(
            text(&content_key, &["sessionKeyAlgorithm"]),
            unwrapped.algorithm
        );
        let hex: String = unwrapped
            .data
            .iter()
            .map(|byte| format!("{byte:02x}"))
            .collect();
        assert_eq!(text(&content_key, &["sessionKeyHex"]), hex);
    }

    #[test]
    fn extended_attributes_decrypt_through_the_node_and_signer_handles() {
        let xattr = vector("xattr");
        let mut ring = ProtonKeyring::new();

        let signer = unlock_address(&mut ring, &xattr);
        let node = ring
            .unlock(
                text(&xattr, &["node", "lockedKey"]).as_bytes(),
                text(&xattr, &["node", "passphrase"]).as_bytes(),
            )
            .unwrap();

        let attributes = ring
            .decrypt_xattr(
                node,
                text(&xattr, &["matching", "encryptedXattr"]).as_bytes(),
                signer,
            )
            .expect("the attributes must decrypt");
        assert_eq!(
            xattr["matching"]["sizeBytes"].as_i64().unwrap(),
            attributes.common.size_bytes
        );
        assert_eq!(
            text(&xattr, &["matching", "modificationTime"]),
            attributes.common.modification_time
        );
    }

    #[test]
    fn a_closed_handle_is_unknown_rather_than_reused() {
        let name = vector("name");
        let mut ring = ProtonKeyring::new();

        let signer = unlock_address(&mut ring, &name);
        let parent = ring
            .unlock(
                text(&name, &["parent", "lockedKey"]).as_bytes(),
                text(&name, &["parent", "passphrase"]).as_bytes(),
            )
            .unwrap();
        let issued = signer.value();

        assert!(ring.close(signer), "closing a known handle answers true");
        assert!(!ring.close(signer), "closing it again has nothing to wipe");
        assert_eq!(1, ring.len());

        let error = ring
            .decrypt_name(
                parent,
                text(&name["cases"][0], &["encryptedName"]).as_bytes(),
                signer,
            )
            .expect_err("a closed handle must not decrypt anything");
        assert!(
            matches!(error, CryptoError::UnknownHandle(handle) if handle == issued),
            "the refusal must name the handle: {error}"
        );

        let fresh = ring
            .unlock(
                text(&name, &["address", "lockedKey"]).as_bytes(),
                text(&name, &["address", "passphrase"]).as_bytes(),
            )
            .unwrap();
        assert_ne!(
            issued,
            fresh.value(),
            "a handle that was issued once must never name another key"
        );
    }

    #[test]
    fn a_name_is_hashed_with_the_folders_own_key_without_it_leaving() {
        let tree = vector("drive-tree");
        let mut ring = ProtonKeyring::new();

        let address = unlock_address(&mut ring, &tree);
        let root = &tree["nodes"][0];
        let folder = ring
            .unlock(
                text(root, &["nodeKey"]).as_bytes(),
                text(root, &["passphrase"]).as_bytes(),
            )
            .unwrap();

        let hash = ring
            .lookup_hash(
                folder,
                text(root, &["encryptedHashKey"]).as_bytes(),
                text(&tree["nodes"][1], &["name"]),
            )
            .expect("the hash key must decrypt through the folder's handle");

        assert_eq!(
            text(&tree["nodes"][1], &["hash"]),
            hash,
            "a name is indexed under its parent folder's hash key"
        );
        assert_eq!(2, ring.len());
        assert_ne!(address.value(), folder.value());
    }

    #[test]
    fn a_handle_that_was_never_issued_is_unknown() {
        let ring = ProtonKeyring::new();

        let error = ring
            .fingerprint(KeyHandle::from_value(7))
            .expect_err("an unknown handle must be a refusal");
        assert!(matches!(error, CryptoError::UnknownHandle(7)), "{error}");
    }

    #[test]
    fn a_node_key_belonging_to_another_link_is_refused() {
        let tree = vector("drive-tree");
        let mut ring = ProtonKeyring::new();
        let address = unlock_address(&mut ring, &tree);
        let share = ring
            .unlock_child(
                address,
                text(&tree, &["share", "lockedKey"]).as_bytes(),
                text(&tree, &["share", "encryptedPassphrase"]).as_bytes(),
                text(&tree, &["share", "passphraseSignature"]).as_bytes(),
                address,
            )
            .unwrap();
        let root = &tree["nodes"][0];
        let root_key = ring
            .unlock_child(
                share,
                text(root, &["nodeKey"]).as_bytes(),
                text(root, &["nodePassphrase"]).as_bytes(),
                text(root, &["nodePassphraseSignature"]).as_bytes(),
                address,
            )
            .unwrap();
        let file = &tree["nodes"][2];

        let failure = ring
            .unlock_child(
                root_key,
                text(file, &["nodeKey"]).as_bytes(),
                text(file, &["nodePassphrase"]).as_bytes(),
                text(file, &["nodePassphraseSignature"]).as_bytes(),
                address,
            )
            .expect_err("a passphrase encrypted to another link must not open this key");

        assert!(
            matches!(failure, CryptoError::Decryption(_)),
            "the wrong parent is a decryption failure, not a signature one: {failure}"
        );
        assert_eq!(3, ring.len(), "a refused unlock keeps nothing");
    }

    #[test]
    fn a_truncated_key_packet_is_refused_rather_than_panicking() {
        let tree = vector("drive-tree");
        let mut ring = ProtonKeyring::new();
        let armor = text(&tree, &["share", "lockedKey"]).as_bytes();
        let cut = &armor[..armor.len() / 2];

        let failure = ring
            .unlock(cut, text(&tree, &["share", "passphrase"]).as_bytes())
            .expect_err("half a key is not a key");

        assert!(
            matches!(
                failure,
                CryptoError::Decryption(_) | CryptoError::InvalidInput(_)
            ),
            "a truncated packet is reported, not guessed at: {failure}"
        );
        assert!(ring.is_empty(), "nothing is held after a refused unlock");
    }

    #[test]
    fn the_public_half_of_a_held_key_is_the_one_a_check_takes() {
        let name = vector("name");
        let mut ring = ProtonKeyring::new();

        let signer = unlock_address(&mut ring, &name);
        let armor = ring.public_key_armor(signer).unwrap();

        assert!(String::from_utf8(armor)
            .unwrap()
            .starts_with("-----BEGIN PGP PUBLIC KEY BLOCK-----"));
    }
}
