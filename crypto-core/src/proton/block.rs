//! A content block: encrypted or decrypted with the revision's content key, and checked against the digest its
//! revision declares.
//!
//! Every fact here comes from clients that can be read, not from a guess. Proton splits a file into blocks of at
//! most 4 MiB of *plaintext* and encrypts each one as an OpenPGP message whose session key is the revision's content
//! key: `go-proton-api`'s `block_types.go` records `Block.Hash` as "Encrypted block's sha256 hash, in base64" and the
//! reference clients call, in so many words, `SessionKey.Encrypt(block)` on upload and `SessionKey.Decrypt(block)` on
//! download (`ProtonMail/gopenpgp`, and the third-party Go client that reads the same service). The newer Drive SDK
//! (`@protontech/drive-sdk`) does the same thing one generation later — `driveCrypto.encryptBlock`/`decryptBlock`
//! encrypt "the session key so we do not send encryption key" — and asks for SEIPD v2 with GCM when the session key
//! can carry AEAD, so a reader has to accept both packet versions. rPGP reads both, and `content-block.json` in the
//! vectors holds one of each, produced by `gopenpgp` v3 with a fixed session key.
//!
//! Two things this deliberately does not do. It does not verify the detached signature a block may carry: Proton's own
//! client stopped trusting those ("we do not verify signatures on blocks... we plan to drop signatures of individual
//! blocks completely"), because the integrity root is the revision's manifest signature and the per-block ciphertext
//! digest. And it does not compress: a block this tree writes is a literal packet inside a v1 SEIPD, which is what
//! every client in the field reads, including the ones that predate AEAD.

use std::io::Cursor;

use base64::Engine;
use pgp::composed::{Message, PlainSessionKey};
use pgp::crypto::sym::SymmetricKeyAlgorithm;
use pgp::packet::{
    LiteralData, Packet, PacketParser, SymEncryptedProtectedData, SymEncryptedProtectedDataConfig,
};
use pgp::ser::Serialize as _;
use sha2::{Digest, Sha256};
use subtle::ConstantTimeEq;

use crate::error::CryptoError;
use crate::proton::sealed::{detached_signature, seal};
use crate::proton::ContentKey;
use crate::proton::SignedSecretKey;
use crate::random::os_rng;

/// The base64 SHA-256 Proton stores beside a block, over the bytes it served.
///
/// The comparison is constant-time, and the declared value is decoded first: a digest that is not base64 is
/// malformed input rather than a mismatch, and the two are different answers to a caller deciding whether to try
/// the block again.
pub fn verify_block(declared_base64: &str, encrypted: &[u8]) -> Result<(), CryptoError> {
    let declared = base64::engine::general_purpose::STANDARD
        .decode(declared_base64.trim())
        .map_err(|e| CryptoError::InvalidInput(format!("a block digest is not base64: {e}")))?;
    let actual = Sha256::digest(encrypted);
    if bool::from(declared.ct_eq(actual.as_slice())) {
        Ok(())
    } else {
        Err(CryptoError::BlockDigestMismatch)
    }
}

/// The digest a revision declares beside a block: the base64 SHA-256 of its ciphertext.
///
/// [`verify_block`]'s other half, and the only place this tree produces the value rather than checking it. A block is
/// stored under the digest its upload declared, and that digest is the one the revision's manifest signature covers, so
/// an upload that computed it one way and a download that checked it another would commit a file this client cannot
/// read back.
pub fn block_digest(encrypted: &[u8]) -> String {
    base64::engine::general_purpose::STANDARD.encode(Sha256::digest(encrypted))
}

/// The 32 bytes a revision's blocks are checked against, taken from its content key packet.
///
/// `@protontech/drive-sdk`'s `BlockVerifier.getVerificationCode` is literally `contentKeyPacket.subarray(-32)`, and the
/// C# client's `VerificationCodeLength` is the same number: the tail of the *packet*, not of the derived key, is what
/// the place request's token is built from. The packet is a fixed-size ECDH session-key packet, so the tail is present
/// for every packet a share can hold; a packet that is shorter than the code is refused rather than padded.
pub fn verification_code(content_key_packet: &[u8]) -> Result<[u8; 32], CryptoError> {
    if content_key_packet.len() < VERIFICATION_CODE_LEN {
        return Err(CryptoError::InvalidInput(format!(
            "a content key packet is {} bytes and its verification code is its last {}",
            content_key_packet.len(),
            VERIFICATION_CODE_LEN
        )));
    }
    let mut code = [0u8; VERIFICATION_CODE_LEN];
    code.copy_from_slice(&content_key_packet[content_key_packet.len() - VERIFICATION_CODE_LEN..]);
    Ok(code)
}

/// The token an upload sends beside a block: the verification code XORed with the head of the ciphertext.
///
/// The reference client writes it as `verificationCode.map((value, index) => value ^ (encryptedData[index] || 0))`, and
/// the C# client's `VerificationToken.Create` is the same operation over the ciphertext's data packet. A block shorter
/// than the code is XORed with zeroes, which is why the tail of a short block is the code itself and not an error.
pub fn verification_token(code: &[u8; 32], encrypted: &[u8]) -> [u8; 32] {
    let mut token = [0u8; VERIFICATION_CODE_LEN];
    for (index, slot) in token.iter_mut().enumerate() {
        *slot = code[index] ^ encrypted.get(index).copied().unwrap_or(0);
    }
    token
}

/// The armored signature a v2 block-place request carries beside a block.
///
/// The reference implementation makes a detached signature over the block's *plaintext* with the content signing key,
/// encrypts those signature bytes to the file key, and armors the result (`RevisionCryptography.EncryptContentBlockAsync`
/// in the C# client: `PgpEncrypter.Encrypt(signature, secrets.FileKey)` then `PgpArmoredMessage.Encode`). That is what
/// this composes, out of the two primitives this tree already had: [`detached_signature`] and [`seal`].
///
/// Nothing on this side verifies it, and nothing has to: the integrity root of a revision is the manifest signature over
/// the block digests, which [`crate::proton::verify_manifest`] checks before a download fetches a byte. This is a field
/// the service wants on upload.
pub fn block_signature(
    plaintext: &[u8],
    signer: &SignedSecretKey,
    file_key: &SignedSecretKey,
) -> Result<String, CryptoError> {
    let signature = detached_signature(plaintext, signer)?;
    seal(signature.as_bytes(), file_key, "a block signature")
}

/// The length of a content key packet's verification code, as both reference clients define it.
pub const VERIFICATION_CODE_LEN: usize = 32;

/// Decrypt one content block with the revision's content key.
///
/// Both packet generations Proton's clients write are accepted, and which one a block is comes from the packet itself
/// rather than from a caller's guess: a v1 SEIPD carries the cipher in the content key (`PKESK` v3), a v2 SEIPD
/// carries it in its own header together with the AEAD mode and salt, which is why the same 32 bytes are handed to
/// rPGP in two different shapes.
///
/// A block that was tampered with fails here rather than decrypting to something plausible: SEIPD v1 carries a
/// modification-detection code over the plaintext and SEIPD v2 an authenticating tag per chunk, so the failure is the
/// packet's own, not one this function invents.
pub fn decrypt_block(content_key: &ContentKey, encrypted: &[u8]) -> Result<Vec<u8>, CryptoError> {
    let algorithm = symmetric_algorithm(&content_key.algorithm)?;
    let session_key = match seipd_version(encrypted)? {
        SeipdVersion::V1 => PlainSessionKey::V3_4 {
            sym_alg: algorithm,
            key: content_key.data.as_slice().into(),
        },
        SeipdVersion::V2 => PlainSessionKey::V6 {
            key: content_key.data.as_slice().into(),
        },
    };

    let mut plain = Message::from_bytes(Cursor::new(encrypted))
        .map_err(|e| {
            CryptoError::Decryption(format!("a content block is not an OpenPGP message: {e}"))
        })?
        .decrypt_with_session_key(session_key)
        .map_err(|e| {
            CryptoError::Decryption(format!(
                "the block was not encrypted with this content key: {e}"
            ))
        })?;

    plain
        .as_data_vec()
        .map_err(|e| CryptoError::InvalidInput(format!("the block holds no data: {e}")))
}

/// Encrypt one content block with the revision's content key.
///
/// The answer is a literal data packet inside a v1 SEIPD, which is what `gopenpgp` writes and what every client in
/// the field reads. A v2 packet would be readable by the current clients too, but not by the older ones, and nothing
/// about a session key says whether the reader is one or the other — so the conservative generation is the one to
/// write, and `decrypt_block` keeps reading both.
pub fn encrypt_block(content_key: &ContentKey, plaintext: &[u8]) -> Result<Vec<u8>, CryptoError> {
    let algorithm = symmetric_algorithm(&content_key.algorithm)?;
    let literal = LiteralData::from_bytes(Vec::new(), plaintext.to_vec().into())
        .map_err(|e| CryptoError::InvalidInput(format!("a block's literal packet: {e}")))?;
    let inner = Packet::from(literal)
        .to_bytes()
        .map_err(|e| CryptoError::InvalidInput(format!("a block's literal packet: {e}")))?;

    let packet = SymEncryptedProtectedData::encrypt_seipdv1(
        &mut os_rng(),
        algorithm,
        content_key.data.as_slice(),
        &inner,
    )
    .map_err(|e| CryptoError::Encryption(format!("the block could not be encrypted: {e}")))?;

    Packet::from(packet)
        .to_bytes()
        .map_err(|e| CryptoError::Encryption(format!("the block could not be written: {e}")))
}

/// Which SEIPD generation a block is, read from the packet Proton wrote.
enum SeipdVersion {
    V1,
    V2,
}

/// The version of the block's protected-data packet, which decides how the session key is handed to rPGP.
fn seipd_version(encrypted: &[u8]) -> Result<SeipdVersion, CryptoError> {
    for packet in PacketParser::new(encrypted) {
        let packet = packet.map_err(|e| {
            CryptoError::InvalidInput(format!("a content block does not parse: {e}"))
        })?;
        if let Packet::SymEncryptedProtectedData(data) = packet {
            return Ok(match data.config() {
                SymEncryptedProtectedDataConfig::V1 => SeipdVersion::V1,
                SymEncryptedProtectedDataConfig::V2 { .. } => SeipdVersion::V2,
            });
        }
    }
    Err(CryptoError::InvalidInput(
        "a content block is not a protected-data packet".to_string(),
    ))
}

fn symmetric_algorithm(name: &str) -> Result<SymmetricKeyAlgorithm, CryptoError> {
    match name {
        "aes128" => Ok(SymmetricKeyAlgorithm::AES128),
        "aes192" => Ok(SymmetricKeyAlgorithm::AES192),
        "aes256" => Ok(SymmetricKeyAlgorithm::AES256),
        other => Err(CryptoError::InvalidInput(format!(
            "a content key names a cipher this tree does not read: {other}"
        ))),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    use pgp::composed::{Deserializable, Message};
    use serde_json::Value;

    use crate::proton::fixtures;
    use crate::proton::hierarchy::unlocked_key;

    fn file() -> Value {
        serde_json::from_str(include_str!("../../tests/vectors/proton/drive/file.json")).unwrap()
    }

    #[test]
    fn a_verification_code_is_the_tail_of_the_content_key_packet() {
        let packet: Vec<u8> = (0..40u8).collect();

        let code = verification_code(&packet).expect("a packet longer than the code");

        assert_eq!(code.to_vec(), (8u8..40).collect::<Vec<u8>>());
        assert!(
            verification_code(&[1u8; 8]).is_err(),
            "a packet shorter than the code is malformed input, not a padded code"
        );
    }

    #[test]
    fn a_verification_token_is_the_code_xored_with_the_head_of_the_ciphertext() {
        let code: [u8; 32] = core::array::from_fn(|index| index as u8);
        let encrypted: Vec<u8> = (0..40u8).map(|value| value.wrapping_mul(2)).collect();

        let token = verification_token(&code, &encrypted);
        let expected: Vec<u8> = (0..32u8)
            .map(|index| code[index as usize] ^ encrypted[index as usize])
            .collect();
        assert_eq!(token.to_vec(), expected);

        let short = verification_token(&code, &[0xFFu8; 4]);
        assert_eq!(
            short[..4],
            [
                code[0] ^ 0xFF,
                code[1] ^ 0xFF,
                code[2] ^ 0xFF,
                code[3] ^ 0xFF
            ]
        );
        assert_eq!(short[4..], code[4..], "a short block is XORed with zeroes");
    }

    #[test]
    fn a_block_signature_is_an_armored_message_for_the_file_key_that_holds_the_signer_signature() {
        let vector = fixtures::load("xattr");
        let signer = unlocked_key(
            fixtures::text(&vector, &["address", "lockedKey"]).as_bytes(),
            fixtures::text(&vector, &["address", "passphrase"]).as_bytes(),
        )
        .expect("the address key must unlock");
        let file_key = unlocked_key(
            fixtures::text(&vector, &["node", "lockedKey"]).as_bytes(),
            fixtures::text(&vector, &["node", "passphrase"]).as_bytes(),
        )
        .expect("the node key must unlock");
        let plaintext = b"one block of a file";

        let armored = block_signature(plaintext, &signer, &file_key).expect("a block must sign");

        assert!(
            armored.starts_with("-----BEGIN PGP MESSAGE-----"),
            "the value a place request carries is an armored message: {armored}"
        );
        Message::from_string(armored.as_str())
            .expect("a sealed signature is a well-formed OpenPGP message");

        let other =
            block_signature(b"another block", &signer, &file_key).expect("a block must sign");
        assert_ne!(
            armored, other,
            "the signature is over the plaintext, not a constant"
        );
    }

    fn content_block() -> Value {
        serde_json::from_str(include_str!(
            "../../tests/vectors/proton/content-block.json"
        ))
        .unwrap()
    }

    fn content_key() -> ContentKey {
        let vector = content_block();
        ContentKey {
            data: zeroize::Zeroizing::new(
                hex::decode(vector["sessionKeyHex"].as_str().unwrap()).unwrap(),
            ),
            algorithm: vector["sessionKeyAlgorithm"].as_str().unwrap().to_string(),
        }
    }

    fn field(vector: &Value, name: &str) -> Vec<u8> {
        base64::engine::general_purpose::STANDARD
            .decode(vector[name].as_str().unwrap())
            .unwrap()
    }

    fn plaintext(vector: &Value) -> Vec<u8> {
        field(vector, "plaintextBase64")
    }

    fn declared(value: &Value) -> &str {
        value["Revision"]["Blocks"][0]["Hash"].as_str().unwrap()
    }

    fn encrypted(value: &Value) -> Vec<u8> {
        base64::engine::general_purpose::STANDARD
            .decode(value["BlockContent"]["0"].as_str().unwrap())
            .unwrap()
    }

    #[test]
    fn the_recorded_ciphertexts_hash_to_the_digests_the_vector_records() {
        let vector = content_block();

        verify_block(
            vector["encryptedSha256Base64"].as_str().unwrap(),
            &field(&vector, "encryptedBase64"),
        )
        .expect("the recorded v1 digest must match its own ciphertext");
        verify_block(
            vector["aeadEncryptedSha256Base64"].as_str().unwrap(),
            &field(&vector, "aeadEncryptedBase64"),
        )
        .expect("the recorded v2 digest must match its own ciphertext");
    }

    #[test]
    fn a_block_protons_own_library_encrypted_decrypts() {
        let vector = content_block();

        let decrypted = decrypt_block(&content_key(), &field(&vector, "encryptedBase64"))
            .expect("the recorded block must decrypt");

        assert_eq!(plaintext(&vector), decrypted);
    }

    #[test]
    fn a_block_in_the_aead_packet_generation_decrypts_too() {
        let vector = content_block();
        let block = field(&vector, "aeadEncryptedBase64");

        assert!(
            matches!(seipd_version(&block), Ok(SeipdVersion::V2)),
            "the newer generation is the AEAD packet Proton's current SDK asks for"
        );
        assert_eq!(
            plaintext(&vector),
            decrypt_block(&content_key(), &block).expect("the AEAD block must decrypt")
        );
    }

    #[test]
    fn the_two_generations_are_different_packets_of_the_same_plaintext() {
        let vector = content_block();
        let v1 = field(&vector, "encryptedBase64");
        let v2 = field(&vector, "aeadEncryptedBase64");

        assert!(matches!(seipd_version(&v1), Ok(SeipdVersion::V1)));
        assert_ne!(v1, v2);
        assert_eq!(
            decrypt_block(&content_key(), &v1).unwrap(),
            decrypt_block(&content_key(), &v2).unwrap()
        );
    }

    #[test]
    fn a_block_that_was_tampered_with_is_refused_rather_than_decrypting_to_nonsense() {
        let vector = content_block();
        for name in ["encryptedBase64", "aeadEncryptedBase64"] {
            let mut block = field(&vector, name);
            let at = block.len() - 6;
            block[at] ^= 0x01;

            let failure =
                decrypt_block(&content_key(), &block).expect_err("a flipped byte must not decrypt");
            assert!(
                matches!(failure, CryptoError::Decryption(_)),
                "{name}: the failure must be a decryption failure: {failure}"
            );
        }
    }

    #[test]
    fn another_content_key_does_not_decrypt_the_block() {
        let vector = content_block();
        let mut key = content_key();
        key.data = zeroize::Zeroizing::new(vec![0xAA; 32]);

        let failure = decrypt_block(&key, &field(&vector, "encryptedBase64"))
            .expect_err("a different content key must not decrypt");
        assert!(matches!(failure, CryptoError::Decryption(_)), "{failure}");
    }

    #[test]
    fn a_block_we_write_reads_back_and_carries_the_digest_its_revision_would_declare() {
        let vector = content_block();
        let key = content_key();
        let text = plaintext(&vector);

        let block = encrypt_block(&key, &text).expect("a block must encrypt");

        assert!(
            matches!(seipd_version(&block), Ok(SeipdVersion::V1)),
            "this tree writes the generation every client reads"
        );
        assert_eq!(text, decrypt_block(&key, &block).unwrap());
        assert!(
            verify_block(
                &base64::engine::general_purpose::STANDARD.encode(Sha256::digest(&block)),
                &block
            )
            .is_ok(),
            "the digest Proton records is the one over these bytes"
        );
    }

    #[test]
    fn an_empty_block_round_trips_rather_than_being_refused() {
        let key = content_key();

        let block = encrypt_block(&key, b"").expect("an empty block must encrypt");
        assert_eq!(Vec::<u8>::new(), decrypt_block(&key, &block).unwrap());
    }

    #[test]
    fn a_value_that_is_not_a_block_is_malformed_rather_than_a_decryption_failure() {
        let failure = decrypt_block(&content_key(), b"not a packet").unwrap_err();

        assert!(
            matches!(failure, CryptoError::InvalidInput(_)),
            "a value that is not a packet is not an encrypted block: {failure}"
        );
    }

    #[test]
    fn a_content_key_naming_a_cipher_this_tree_does_not_read_is_refused() {
        let mut key = content_key();
        key.algorithm = "idea".to_string();

        let failure = decrypt_block(&key, &field(&content_block(), "encryptedBase64")).unwrap_err();
        assert!(matches!(failure, CryptoError::InvalidInput(_)), "{failure}");
    }

    #[test]
    fn the_recorded_block_hashes_to_the_digest_its_revision_declares() {
        let file = file();

        verify_block(declared(&file), &encrypted(&file))
            .expect("the fixture's block must match its own digest");
    }

    #[test]
    fn the_digest_the_writer_produces_is_the_one_the_recorded_revision_declares() {
        let file = file();

        assert_eq!(
            declared(&file),
            block_digest(&encrypted(&file)),
            "the ciphertext in the fixture is the one `gopenpgp` made, and Proton's own revision records its digest"
        );
    }

    #[test]
    fn a_block_that_was_cut_short_is_refused() {
        let file = file();
        let mut bytes = encrypted(&file);
        bytes.truncate(bytes.len() - 1);

        assert!(
            matches!(
                verify_block(declared(&file), &bytes),
                Err(CryptoError::BlockDigestMismatch)
            ),
            "a truncated block must be refused"
        );
    }

    #[test]
    fn a_block_from_another_revision_is_refused() {
        let file = file();
        let bytes = encrypted(&file);
        let elsewhere =
            base64::engine::general_purpose::STANDARD.encode(Sha256::digest(b"another block"));

        assert!(
            matches!(
                verify_block(&elsewhere, &bytes),
                Err(CryptoError::BlockDigestMismatch)
            ),
            "a digest from somewhere else must be refused"
        );
    }

    #[test]
    fn a_digest_that_is_not_base64_is_malformed_rather_than_a_mismatch() {
        let failure = verify_block("not base64 at all!", b"whatever").unwrap_err();

        assert!(
            matches!(failure, CryptoError::InvalidInput(_)),
            "a malformed declaration is not a mismatch: {failure}"
        );
    }

    #[test]
    fn a_declared_digest_of_the_wrong_length_is_refused_rather_than_truncating_the_hash() {
        let file = file();
        let bytes = encrypted(&file);
        let short = base64::engine::general_purpose::STANDARD.encode(&Sha256::digest(&bytes)[..16]);

        assert!(
            matches!(
                verify_block(&short, &bytes),
                Err(CryptoError::BlockDigestMismatch)
            ),
            "a short digest must not be read as a prefix match"
        );
    }
}
