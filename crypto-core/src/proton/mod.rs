//! Proton's key hierarchy, as far as unlocking runs.
//!
//! An account key (`/core/v4/keys`) and every address key under it arrive as an OpenPGP secret key
//! locked with a passphrase. What the passphrase *is* differs by level, and that is the whole of this
//! module's job so far:
//!
//! - The account key is locked with [`crate::srp::key_password`], derived from the login password and
//!   the per-key salt `/core/v4/keys/salts` returns.
//! - An address key is locked with a passphrase stored in the `Token` field of the key: an OpenPGP
//!   message encrypted to the account key, with a detached signature over the same passphrase. The
//!   signature is verified before the address key is unlocked, because without it a server could
//!   substitute a passphrase of its own choosing and hold the address.
//!
//! What sits above an address key is the rest of the hierarchy, and it is unlocked through the same two
//! steps as an address key rather than through a new mechanism: every share, link and node key carries a
//! passphrase encrypted to the level above it, plus a detached signature over that passphrase by the address
//! key. [`unlock_child_key`] is the composed entry point — it decrypts, verifies and unlocks in that order —
//! so a caller cannot perform the unlock while skipping the check that makes it authentic.
//!
//! Names are the other direction: [`decrypt_name`] opens a folder or file name that was encrypted to its
//! parent's key *with the signature inside the message*, and [`lookup_hash`] derives the HMAC-SHA256 the
//! service indexes a name by. A node passphrase is detached and a name is not, which is the detail that
//! decides where the verification goes in each case.
//!
//! A file's own key is the last level, and it carries two things a reader needs: the content key that encrypts
//! the file's blocks ([`unwrap_content_key`], an ECDH + AES-KW unwrap of the PKESK the link carries) and the
//! extended attributes that describe the revision ([`ExtendedAttributes::decrypt`], a JSON envelope of size, block
//! sizes and digests that the address key signs). Both take an armored *public* key, which [`public_key_armor`]
//! derives from the locked key a caller holds, because key material has no business crossing a boundary for a
//! signature check.
//!
//! A revision's manifest is the last of those values and the only one that says who wrote the rest: [`verify_manifest`]
//! checks the detached signature a revision carries over the digests its blocks declare, so a download pins every block
//! before it fetches one. It is in [`manifest`] with the concatenation rule it depends on, because the signed bytes are the
//! digests rather than their text.
//!
//! Every function here that a caller outside Rust needs crosses both bindings (`jni_bindings` and
//! `wasm_bindings`, a feature each). The two halves of [`unlock_child_key`] deliberately do not: a binding for each would
//! let a caller recover a passphrase without ever verifying it, which is the check that makes the unlock authentic.
//!
//! These functions take key material per call, which is right for one unlock and wrong for a tree walk. [`ProtonKeyring`] is
//! the other shape: it keeps each unlocked key and names it by a [`KeyHandle`], so a parent is unlocked once and its
//! children are reached through it without the key travelling anywhere.
//!
//! Unlocking is done by rPGP (`pgp`), not by a parser of our own: a secret-key packet is a format with
//! twenty years of variants (checksum types, S2K flavours, AEAD for v6) and a hand-rolled reader would
//! be a liability. What this module adds is Proton's passphrase derivation and the two rules that make
//! an unlock a *verified* unlock rather than a hopeful one: the private material has to match the
//! public key, and the key's own bindings have to verify.
//!
//! Where each piece lives, since the split this module used to be one file for:
//!
//! - `hierarchy` — unlocking: an address key through its token, a share/link/node key through the level above, and the
//!   one detached-signature check they share.
//! - `names` — a node's name, the hash key that indexes it, and the HMAC the service stores.
//! - `contentkey` — the session key a revision's blocks are encrypted with and the packet a node key wraps it in.
//! - `xattr` — what a revision says about its ciphertext, signed by the address key, and the plaintext digest it declares.
//! - [`block`] — one content block: encrypted or decrypted, its digest computed or checked.
//! - [`manifest`] — the signature over the block digests that says who uploaded a revision.
//! - `keyring` — the unlocked keys of a run, addressed by handle so no key travels to a caller.

pub mod block;
mod contentkey;
mod hierarchy;
mod keyring;
pub mod manifest;
mod names;
pub mod sha1_stream;
mod node;
mod sealed;
mod xattr;

pub use block::{
    block_digest, block_signature, decrypt_block, encrypt_block, verification_code, verification_token,
    verify_block,
};
pub use contentkey::{unwrap_content_key, ContentKey};
pub use hierarchy::{
    decrypt_node_passphrase, public_key_armor, unlock_child_key, verify_passphrase_signature,
};
pub use keyring::{registry, KeyHandle, ProtonKeyring};
pub use manifest::{manifest_bytes, sign_manifest, verify_manifest};
pub use names::{decrypt_name, decrypt_node_secret, lookup_hash};
pub use node::{new_file, new_folder, new_node, MoveTarget, NewFile, NewFolder, NewNode};
pub use xattr::{content_digest, ExtendedAttributes, ExtendedAttributesCommon};

#[cfg(any(feature = "jni-bindings", feature = "wasm-bindings"))]
pub(crate) use contentkey::content_key_json;
pub(crate) use contentkey::unwrap_content_key_with;
pub(crate) use hierarchy::{
    armor_unlocked, detached_signature_verifies, fingerprint, parse_unlocked, public_key,
    public_key_of, unlock_address_with, unlock_child_with, unlocked_key,
};
pub(crate) use names::{decrypt_name_with, decrypt_node_secret_with};
#[cfg(any(feature = "jni-bindings", feature = "wasm-bindings"))]
pub(crate) use node::{move_node_json, new_file_json, new_folder_json, new_node_json};

pub(crate) use pgp::composed::{SignedPublicKey, SignedSecretKey};

#[cfg(test)]
pub(crate) mod fixtures;
