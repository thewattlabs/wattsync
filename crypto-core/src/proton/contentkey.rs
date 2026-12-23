//! The session key a file's blocks are encrypted with, and the packet a node key wraps it in.
//!
//! A revision's content key arrives as a v3 PKESK encrypted to the file's own node key — ECDH over curve25519 for
//! Proton's keys, with the session key wrapped by AES key wrap — so unwrapping it is one decryption with the node key and
//! no arithmetic of our own. The algorithm octet inside the unwrapped value is checked against the key's own size rather
//! than trusted, because that octet is chosen by whoever built the packet.
//!
//! [`ContentKey`] keeps the bytes and the cipher together: the same bytes under a different cipher decrypt to nonsense
//! rather than to an error, so a value that carried only the key would be half a fact. The bytes zeroize on drop and no
//! `Debug` prints them.

use pgp::composed::{PlainSessionKey, RawSessionKey, SignedSecretKey};
use pgp::crypto::sym::SymmetricKeyAlgorithm;
use pgp::packet::{Packet, PacketParser, PublicKeyEncryptedSessionKey};
use pgp::ser::Serialize;
use pgp::types::{DecryptionKey, EncryptionKey, EskType, KeyDetails, Password, PkeskBytes};
use zeroize::Zeroizing;

use crate::error::CryptoError;
use crate::proton::hierarchy::unlocked_key;
use base64::Engine;

use crate::proton::sealed::detached_signature;
use crate::random::{fill_os_random, os_rng};

/// A content key as `{"algorithm","data"}` JSON, the shape both bindings hand back.
///
/// Gated with the bindings because it exists for them: Rust callers take the `ContentKey` itself.
///
/// The bytes cannot cross a JSON string as bytes, so `data` is base64; the algorithm travels beside them because a
/// caller holding only the bytes cannot tell which cipher they are for.
#[cfg(any(feature = "jni-bindings", feature = "wasm-bindings"))]
pub(crate) fn content_key_json(content_key: &ContentKey) -> String {
    format!(
        "{{\"algorithm\":\"{}\",\"data\":\"{}\"}}",
        content_key.algorithm,
        base64::engine::general_purpose::STANDARD.encode(content_key.data.as_slice())
    )
}

/// The session key a file's blocks are encrypted with, and the algorithm it is for.
///
/// Kept as one value because a session key without its algorithm is not usable: the same bytes under a different
/// cipher decrypt to nonsense rather than to an error. The bytes are zeroized when this is dropped, and no
/// `Debug` prints them.
pub struct ContentKey {
    pub data: Zeroizing<Vec<u8>>,
    pub algorithm: String,
}

impl std::fmt::Debug for ContentKey {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("ContentKey")
            .field("algorithm", &self.algorithm)
            .field("length", &self.data.len())
            .finish()
    }
}

/// A content key generated for a file that does not exist yet.
///
/// Three values that belong to one choice: the key the blocks are encrypted with, the packet that carries it to the node
/// key, and the node key's signature over the key's own bytes. The first stays for the length of the upload, the other two
/// are what the create request carries.
pub(crate) struct GeneratedContentKey {
    pub(crate) key: ContentKey,
    pub(crate) packet_base64: String,
    pub(crate) signature: String,
}

/// Generate the content key a new file's blocks will be encrypted with.
///
/// Proton's `generateContentKey` with one difference that is deliberate: the session key is AES-256 in the v1 packet
/// generation, because that is what this tree's blocks are written in and what every client in the field reads, while the
/// current SDK would let the node key's preferences choose v2/AEAD. The signature is by the *node* key and covers the raw
/// session key — not the packet — which is what the field's `ContentKeyPacketSignature` means.
pub(crate) fn new_content_key_with(
    node: &SignedSecretKey,
) -> Result<GeneratedContentKey, CryptoError> {
    let mut raw = Zeroizing::new(vec![0u8; SymmetricKeyAlgorithm::AES256.key_size()]);
    fill_os_random(raw.as_mut_slice());
    let session = RawSessionKey::from(raw.as_slice());

    let packet_base64 = encrypted_packet(node, &session)?;
    let signature = detached_signature(raw.as_slice(), node)?;

    Ok(GeneratedContentKey {
        key: ContentKey {
            data: raw,
            algorithm: algorithm_name(SymmetricKeyAlgorithm::AES256).to_string(),
        },
        packet_base64,
        signature,
    })
}

/// The base64 PKESK that carries `session` to whichever key of `node` can encrypt.
///
/// A bare session-key packet and nothing beside it: Proton's field holds one packet, and a reader unwraps it without ever
/// seeing a message. The algorithm octet travels inside the encrypted value, which is why [`unwrap_content_key_with`] can
/// tell a key of the wrong size from a key that is not this node's.
fn encrypted_packet(
    node: &SignedSecretKey,
    session: &RawSessionKey,
) -> Result<String, CryptoError> {
    let mut rng = os_rng();
    if node.primary_key.algorithm().can_encrypt() {
        return packet_to_base64(&mut rng, session, node.primary_key.public_key());
    }
    for subkey in &node.secret_subkeys {
        if subkey.key.algorithm().can_encrypt() {
            return packet_to_base64(&mut rng, session, subkey.key.public_key());
        }
    }
    Err(CryptoError::InvalidInput(
        "the node key has no key that can encrypt, so a content key cannot be wrapped for it"
            .to_string(),
    ))
}

fn packet_to_base64<R: rand::CryptoRng + ?Sized, E: EncryptionKey>(
    rng: &mut R,
    session: &RawSessionKey,
    recipient: &E,
) -> Result<String, CryptoError> {
    let packet = PublicKeyEncryptedSessionKey::from_session_key_v3(
        rng,
        session,
        SymmetricKeyAlgorithm::AES256,
        recipient,
        false,
    )
    .map_err(|e| {
        CryptoError::InvalidInput(format!("the content key packet cannot be built: {e}"))
    })?;
    let bytes = Packet::from(packet).to_bytes().map_err(|e| {
        CryptoError::InvalidInput(format!("the content key packet does not serialise: {e}"))
    })?;
    Ok(base64::engine::general_purpose::STANDARD.encode(bytes))
}

/// Unwrap the content-key packet a file link carries.
///
/// The packet is a v3 PKESK encrypted to the node key — ECDH over curve25519 for Proton's keys, with the session
/// key wrapped by AES key wrap — so this unlocks the node key first and lets the packet decryption do the
/// arithmetic. `EskType::V3_4` is what a v3 PKESK is, and the algorithm octet inside the unwrapped value is
/// checked against the key's own algorithm rather than trusted, because that octet is chosen by whoever built
/// the packet.
pub fn unwrap_content_key(
    content_key_packet_base64: &str,
    node_locked_key: &[u8],
    node_passphrase: &[u8],
) -> Result<ContentKey, CryptoError> {
    let node = unlocked_key(node_locked_key, node_passphrase)?;
    unwrap_content_key_with(&node, content_key_packet_base64)
}

/// [`unwrap_content_key`] with the node key already unlocked.
pub(crate) fn unwrap_content_key_with(
    node: &SignedSecretKey,
    content_key_packet_base64: &str,
) -> Result<ContentKey, CryptoError> {
    let packet_bytes = decode_base64(content_key_packet_base64)?;
    let values = first_pkesk(&packet_bytes)?;

    let mut failure: Option<CryptoError> = None;
    let primary: &dyn DecryptionKey = &node.primary_key;
    if let Ok(session) = session_key_from(primary, &values) {
        return content_key_from(session);
    }
    for subkey in &node.secret_subkeys {
        let key: &dyn DecryptionKey = &subkey.key;
        match session_key_from(key, &values) {
            Ok(session) => return content_key_from(session),
            Err(e) => failure = Some(e),
        }
    }
    Err(failure.unwrap_or_else(|| {
        CryptoError::InvalidInput("the node key has no key that can hold a content key".to_string())
    }))
}

fn session_key_from(
    key: &dyn DecryptionKey,
    values: &PkeskBytes,
) -> Result<PlainSessionKey, CryptoError> {
    match key.decrypt(&Password::empty(), values, EskType::V3_4) {
        Ok(Ok(session)) => Ok(session),
        Ok(Err(e)) => Err(CryptoError::Decryption(format!(
            "the content key packet was not encrypted to this node key: {e}"
        ))),
        Err(e) => Err(CryptoError::Decryption(format!(
            "the content key packet could not be decrypted: {e}"
        ))),
    }
}

fn content_key_from(session: PlainSessionKey) -> Result<ContentKey, CryptoError> {
    let (sym_alg, raw) = match &session {
        PlainSessionKey::V3_4 { sym_alg, key } => (*sym_alg, key.as_ref().to_vec()),
        _ => {
            return Err(CryptoError::InvalidInput(
                "the content key packet is not a v3 PKESK".to_string(),
            ))
        }
    };
    let raw = raw.as_slice();
    let expected = sym_alg.key_size();
    let data = if raw.len() == expected {
        raw.to_vec()
    } else if raw.len() == expected + 1 && raw[0] == u8::from(sym_alg) {
        raw[1..].to_vec()
    } else {
        return Err(CryptoError::InvalidInput(format!(
            "the unwrapped content key is {} bytes, which is not the {} bytes {} needs",
            raw.len(),
            expected,
            algorithm_name(sym_alg)
        )));
    };
    Ok(ContentKey {
        data: Zeroizing::new(data),
        algorithm: algorithm_name(sym_alg).to_string(),
    })
}

fn algorithm_name(algorithm: SymmetricKeyAlgorithm) -> &'static str {
    match algorithm {
        SymmetricKeyAlgorithm::AES128 => "aes128",
        SymmetricKeyAlgorithm::AES192 => "aes192",
        SymmetricKeyAlgorithm::AES256 => "aes256",
        _ => "unsupported",
    }
}

fn first_pkesk(bytes: &[u8]) -> Result<PkeskBytes, CryptoError> {
    for packet in PacketParser::new(bytes) {
        let packet = packet.map_err(|e| {
            CryptoError::InvalidInput(format!("the content key packet does not parse: {e}"))
        })?;
        if let Packet::PublicKeyEncryptedSessionKey(pkesk) = packet {
            let values = pkesk.values().map_err(|e| {
                CryptoError::InvalidInput(format!("the content key packet holds no values: {e}"))
            })?;
            return Ok(values.clone());
        }
    }
    Err(CryptoError::InvalidInput(
        "the content key packet is not a PKESK".to_string(),
    ))
}

fn decode_base64(value: &str) -> Result<Vec<u8>, CryptoError> {
    use base64::Engine;
    base64::engine::general_purpose::STANDARD
        .decode(value.trim())
        .map_err(|e| CryptoError::InvalidInput(format!("the value is not base64: {e}")))
}

#[cfg(test)]
mod tests {
    use super::*;

    use crate::proton::fixtures;

    #[test]
    fn a_content_key_packet_unwraps_to_the_session_key_it_wraps() {
        let vector = fixtures::load("content-key");
        let content_key = unwrap_content_key(
            fixtures::text(&vector, &["contentKeyPacket"]),
            fixtures::text(&vector, &["node", "lockedKey"]).as_bytes(),
            fixtures::text(&vector, &["node", "passphrase"]).as_bytes(),
        )
        .expect("the reference content key packet must unwrap");

        assert_eq!(
            fixtures::text(&vector, &["sessionKeyHex"]),
            hex::encode(content_key.data.as_slice()),
            "the unwrapped session key is the one Proton wrapped",
        );
        assert_eq!(
            fixtures::text(&vector, &["sessionKeyAlgorithm"]),
            content_key.algorithm
        );
    }

    #[test]
    fn a_content_key_debug_line_does_not_print_the_key() {
        let vector = fixtures::load("content-key");
        let content_key = unwrap_content_key(
            fixtures::text(&vector, &["contentKeyPacket"]),
            fixtures::text(&vector, &["node", "lockedKey"]).as_bytes(),
            fixtures::text(&vector, &["node", "passphrase"]).as_bytes(),
        )
        .unwrap();

        let printed = format!("{content_key:?}");
        let key_hex = hex::encode(content_key.data.as_slice());

        assert!(printed.contains("aes256"), "{printed}");
        assert!(
            !printed.contains(&key_hex[..8]),
            "the debug line printed the key: {printed}"
        );
    }

    #[test]
    fn a_content_key_packet_needs_the_key_it_was_encrypted_to() {
        let other = fixtures::load("share-key");
        let error = unwrap_content_key(
            fixtures::text(&fixtures::load("content-key"), &["contentKeyPacket"]),
            fixtures::text(&other, &["share", "lockedKey"]).as_bytes(),
            fixtures::text(&other, &["share", "passphrase"]).as_bytes(),
        )
        .expect_err("a different node key must not unwrap the packet");

        assert!(
            error.to_string().contains("not encrypted to this node key")
                || error.to_string().contains("could not be decrypted"),
            "the failure must say the packet was not for this key: {error}"
        );
    }

    #[test]
    fn something_that_is_not_a_key_packet_is_refused() {
        let vector = fixtures::load("content-key");
        let error = unwrap_content_key(
            "bm90IGEgcGFja2V0",
            fixtures::text(&vector, &["node", "lockedKey"]).as_bytes(),
            fixtures::text(&vector, &["node", "passphrase"]).as_bytes(),
        )
        .expect_err("plain text is not a PKESK");

        assert!(matches!(error, CryptoError::InvalidInput(_)), "{error}");
    }
}
