//! The recorded vectors, loaded the one way every test in this module loads them.
//!
//! They live here rather than beside one of the modules because four of them read the same files: a key chain, a name, a
//! content key and a revision's attributes are different views of one tree, and a loader per module would be four copies
//! of the same `include_str!` table.

use serde_json::Value;

use crate::proton::unlocked_key;

/// One vector file, by its name without the extension.
pub(crate) fn load(name: &str) -> Value {
    let json = match name {
        "user-key" => include_str!("../../tests/vectors/proton/user-key.json"),
        "address-key" => include_str!("../../tests/vectors/proton/address-key.json"),
        "share-key" => include_str!("../../tests/vectors/proton/share-key.json"),
        "link-key" => include_str!("../../tests/vectors/proton/link-key.json"),
        "node-key" => include_str!("../../tests/vectors/proton/node-key.json"),
        "name" => include_str!("../../tests/vectors/proton/name.json"),
        "content-key" => include_str!("../../tests/vectors/proton/content-key.json"),
        "xattr" => include_str!("../../tests/vectors/proton/xattr.json"),
        "drive-tree" => include_str!("../../tests/vectors/proton/drive-tree.json"),
        other => panic!("no such vector: {other}"),
    };
    serde_json::from_str(json).unwrap()
}

pub(crate) fn nested<'a>(vector: &'a Value, path: &[&str]) -> &'a Value {
    let mut node = vector;
    for key in path {
        node = &node[*key];
    }
    node
}

pub(crate) fn text<'a>(vector: &'a Value, path: &[&str]) -> &'a str {
    nested(vector, path).as_str().unwrap()
}

pub(crate) fn address_of(vector: &Value) -> &str {
    text(vector, &["address", "lockedKey"])
}

/// The address key of a vector as the armor a signature check takes.
///
/// Kept as the two steps it is — unlock, then take the public half — rather than as a call to `public_key_armor`, so that
/// the test comparing the two is comparing two paths and not one path with itself.
pub(crate) fn signer_of(vector: &Value) -> String {
    let key = unlocked_key(
        text(vector, &["address", "lockedKey"]).as_bytes(),
        text(vector, &["address", "passphrase"]).as_bytes(),
    )
    .expect("the address key must unlock");
    key.to_public_key()
        .to_armored_string(Default::default())
        .expect("the public key must armor")
}
