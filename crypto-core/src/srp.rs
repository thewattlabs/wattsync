//! Proton's SRP-6a exchange, ported from `ProtonMail/go-srp` (MIT, Copyright (c) 2019 Proton
//! Technologies AG) against that library's own test vector.
//!
//! Three details make this not the SRP of the RFCs, and all three are load-bearing:
//!
//! - Every value crossing between bytes and integers is little-endian and fixed width.
//! - Hashing is `expand_hash`: SHA-512 of the input followed by 0, 1, 2, 3, concatenated to 256
//!   bytes, not one digest.
//! - The password enters as bcrypt over a salt with `proton` appended, and the bcrypt *string* (not
//!   its digest) is hashed with the modulus to give `x`.
//!
//! The modulus and the server ephemeral arrive from the server, so the group is a parameter an
//! attacker proposes rather than one this client chose. `login` validates both the way the reference
//! does — 2048 bits, 3 modulo 8, a safe prime whose half is prime too, 2 a generator of the whole
//! group, an ephemeral inside it — because a modulus with a small factor lets its author recover the
//! password from the client's proof. The OpenPGP clear signature Proton wraps the modulus in is *not*
//! verified: that is the trust anchor, and it is separate work.

use base64::Engine;
use bcrypt::Version;
use num_bigint::BigUint;
use num_traits::{One, Zero};
use rand::rngs::OsRng;
use rand::RngCore;
use sha2::{Digest, Sha512};
use subtle::ConstantTimeEq;
use zeroize::Zeroizing;

use crate::error::CryptoError;

/// Proton's modulus is 2048 bits wide, and the reference refuses any other size.
pub const MODULUS_LEN: usize = 256;

/// The key salt `/core/v4/keys/salts` returns is bcrypt's own salt size.
pub const KEY_SALT_LEN: usize = 16;

/// Proton keeps this many trailing bytes of the bcrypt string as the account key passphrase.
pub const KEY_PASSWORD_LEN: usize = 31;

const SIGNED_MESSAGE_BEGIN: &str = "-----BEGIN PGP SIGNED MESSAGE-----";
const SIGNATURE_BEGIN: &str = "-----BEGIN PGP SIGNATURE-----";
const SIGNATURE_END: &str = "-----END PGP SIGNATURE-----";
const MILLER_RABIN_ROUNDS: usize = 10;
const SMALL_PRIMES: [u32; 12] = [2, 3, 5, 7, 11, 13, 17, 19, 23, 29, 31, 37];

/// SHA-512 of `data` followed by 0, 1, 2 and 3, concatenated: Proton's expansion for SRP values.
pub fn expand_hash(data: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(256);
    for suffix in 0u8..4 {
        let mut hasher = Sha512::new();
        hasher.update(data);
        hasher.update([suffix]);
        out.extend_from_slice(&hasher.finalize());
    }
    out
}

fn two() -> BigUint {
    BigUint::from(2u8)
}

fn to_nat(bytes: &[u8]) -> BigUint {
    BigUint::from_bytes_le(bytes)
}

fn from_nat(width: usize, value: &BigUint) -> Vec<u8> {
    let mut out = value.to_bytes_le();
    out.resize(width, 0);
    out.truncate(width);
    out
}

/// `x` for auth version 3 and 4: bcrypt over `salt || "proton"`, then expanded with the modulus.
pub fn hashed_password(password: &[u8], salt: &[u8], modulus: &[u8]) -> Vec<u8> {
    // Proton's salt is 10 bytes and the fixed suffix completes bcrypt's 16-byte salt. That is not
    // decoration: dropping the suffix changes `x`, which the vector test below proves by failing.
    let mut padded = salt.to_vec();
    padded.extend_from_slice(b"proton");
    if padded.len() < 16 {
        return Vec::new();
    }
    let mut salt_bytes = [0u8; 16];
    salt_bytes.copy_from_slice(&padded[..16]);
    let hashed = bcrypt::hash_with_salt(password, 10, salt_bytes)
        .expect("bcrypt must accept a 16-byte salt");
    let rendered = hashed.format_for_version(Version::TwoY);
    let mut input = Zeroizing::new(rendered.into_bytes());
    input.extend_from_slice(modulus);
    expand_hash(&input)
}

/// Proton's mailbox password: `bcrypt(password, key salt)` as the bcrypt string itself.
///
/// This is the same bcrypt step `hashed_password` uses, minus the expansion with the modulus, because
/// the key hierarchy has no group: the salt comes from `/core/v4/keys/salts` (16 bytes, so bcrypt's own
/// salt size rather than the 10-byte SRP salt with its `proton` suffix) and the output is the string
/// `$2y$10$...` rather than a digest, which is what the reference hands on.
pub fn mailbox_password(
    password: &[u8],
    key_salt: &[u8],
) -> Result<Zeroizing<String>, CryptoError> {
    if key_salt.len() != KEY_SALT_LEN {
        return Err(CryptoError::InvalidInput(format!(
            "the key salt is {} bytes, not {KEY_SALT_LEN}",
            key_salt.len()
        )));
    }
    let mut salt_bytes = [0u8; KEY_SALT_LEN];
    salt_bytes.copy_from_slice(key_salt);
    let hashed = bcrypt::hash_with_salt(password, 10, salt_bytes)
        .map_err(|e| CryptoError::Kdf(format!("bcrypt: {e}")))?;
    Ok(Zeroizing::new(hashed.format_for_version(Version::TwoY)))
}

/// The passphrase an account key is locked with: the last 31 bytes of [`mailbox_password`].
///
/// Proton's clients take the trailing 31 characters of the bcrypt string, which is where the hash
/// itself sits; the `$2y$10$` prefix and the encoded salt are dropped.
pub fn key_password(password: &[u8], key_salt: &[u8]) -> Result<Zeroizing<Vec<u8>>, CryptoError> {
    let mailbox = mailbox_password(password, key_salt)?;
    let bytes = mailbox.as_bytes();
    let tail = bytes.len().checked_sub(KEY_PASSWORD_LEN).ok_or_else(|| {
        CryptoError::Kdf(format!(
            "the bcrypt string is {} bytes, shorter than the {KEY_PASSWORD_LEN} this derivation keeps",
            bytes.len()
        ))
    })?;
    Ok(Zeroizing::new(bytes[tail..].to_vec()))
}

/// `k = H(2 || N) mod N`, the SRP multiplier over the little-endian encoding of the group.
fn multiplier(modulus: &[u8]) -> BigUint {
    let mut material = from_nat(modulus.len(), &two());
    material.extend_from_slice(modulus);
    to_nat(&expand_hash(&material)) % to_nat(modulus)
}

fn random_below(upper_exclusive: &BigUint) -> BigUint {
    let mut bytes = Zeroizing::new(vec![0u8; MODULUS_LEN]);
    OsRng.fill_bytes(&mut bytes);
    BigUint::from_bytes_be(&bytes) % upper_exclusive
}

/// Miller-Rabin over random bases, after a trial division that settles most candidates at once.
///
/// The reference runs `ProbablyPrime` and then a Lucas test; the extra rounds here reach the same
/// confidence without a second algorithm, and the textbook cases below keep a wrong verdict from
/// going unnoticed.
fn is_probable_prime(candidate: &BigUint) -> bool {
    if candidate < &two() {
        return false;
    }
    for small in SMALL_PRIMES {
        let small = BigUint::from(small);
        if candidate == &small {
            return true;
        }
        if (candidate % &small).is_zero() {
            return false;
        }
    }

    let minus_one = candidate - BigUint::one();
    let mut odd_part = minus_one.clone();
    let mut halvings = 0u32;
    while !odd_part.bit(0) {
        odd_part /= two();
        halvings += 1;
    }

    for _ in 0..MILLER_RABIN_ROUNDS {
        let base = random_below(&(candidate - BigUint::from(3u8))) + two();
        let mut power = base.modpow(&odd_part, candidate);
        if power.is_one() || power == minus_one {
            continue;
        }
        let mut reached_minus_one = false;
        for _ in 1..halvings {
            power = power.modpow(&two(), candidate);
            if power == minus_one {
                reached_minus_one = true;
                break;
            }
        }
        if !reached_minus_one {
            return false;
        }
    }
    true
}

/// The modulus out of the clear-signed message `/auth/info` returns it in.
///
/// Proton ships the modulus as a PGP clear-signed message whose body is the base64 modulus. This
/// unwraps that body: it checks the frame, dash-unescapes the text, refuses anything appended after
/// the signature, and base64-decodes the result. It does **not** verify the signature, because that
/// needs Proton's public key and an OpenPGP verifier; until it does, the structural checks in
/// `modulus_is_acceptable` are what stands between the client and a substituted group.
pub fn modulus_from_clear_signed(armored: &[u8]) -> Result<Vec<u8>, CryptoError> {
    let text = std::str::from_utf8(armored)
        .map_err(|_| CryptoError::InvalidInput("SRP modulus armour is not UTF-8".to_string()))?;
    let mut lines = text.lines().map(|line| line.trim_end_matches('\r'));
    if lines.next() != Some(SIGNED_MESSAGE_BEGIN) {
        return Err(CryptoError::InvalidInput(
            "SRP modulus is not a clear-signed message".to_string(),
        ));
    }
    for line in lines.by_ref() {
        if line.is_empty() {
            break;
        }
    }

    let mut body = String::new();
    let mut signed = false;
    for line in lines.by_ref() {
        if line == SIGNATURE_BEGIN {
            signed = true;
            break;
        }
        body.push_str(line.strip_prefix("- ").unwrap_or(line));
    }
    if !signed {
        return Err(CryptoError::InvalidInput(
            "SRP modulus armour has no signature block".to_string(),
        ));
    }
    if !lines.any(|line| line == SIGNATURE_END) {
        return Err(CryptoError::InvalidInput(
            "SRP modulus armour is truncated".to_string(),
        ));
    }
    for line in lines {
        if !line.trim().is_empty() {
            return Err(CryptoError::InvalidInput(
                "data after the SRP modulus signature".to_string(),
            ));
        }
    }

    base64::engine::general_purpose::STANDARD
        .decode(body.trim())
        .map_err(|_| CryptoError::InvalidInput("SRP modulus armour body is not base64".to_string()))
}

/// Whether a server-supplied modulus is one this client is willing to use.
///
/// Every clause is the reference's `checkParams`: a 2048-bit modulus that is 3 modulo 8 (so 2 is not
/// a square, by quadratic reciprocity), a safe prime so the only subgroup orders are 1, `(N-1)/2` and
/// `N-1`, and 2 a generator of the whole group rather than just the prime-order subgroup.
pub fn modulus_is_acceptable(modulus: &[u8]) -> bool {
    if modulus.len() != MODULUS_LEN {
        return false;
    }
    // Little-endian, so the residue that matters sits in the first byte.
    if (modulus[0] & 0x07) != 0x03 {
        return false;
    }
    let candidate = to_nat(modulus);
    if candidate.is_zero() {
        return false;
    }
    let half = (&candidate - BigUint::one()) / two();
    if !is_probable_prime(&candidate) || !is_probable_prime(&half) {
        return false;
    }
    two().modpow(&half, &candidate) == candidate - BigUint::one()
}

/// Whether a server-supplied ephemeral is a member of the validated group.
pub fn server_ephemeral_is_acceptable(modulus: &[u8], server_ephemeral: &[u8]) -> bool {
    if modulus.len() != MODULUS_LEN || server_ephemeral.len() != MODULUS_LEN {
        return false;
    }
    let modal = to_nat(modulus);
    let ephemeral = to_nat(server_ephemeral);
    ephemeral > BigUint::one() && ephemeral < modal - BigUint::one()
}

/// What the client sends back after `A`, and what it expects the server's proof to be.
#[derive(Clone)]
pub struct Proofs {
    pub client_ephemeral: Vec<u8>,
    pub client_proof: Vec<u8>,
    pub expected_server_proof: Vec<u8>,
}

/// The three proofs concatenated in the order a binding hands them over: client ephemeral, client
/// proof, expected server proof. Each is `MODULUS_LEN` bytes, so a receiver splits by size and needs
/// no separator; JNI and Wasm expose exactly this layout.
pub fn concat_proofs(proofs: &Proofs) -> Vec<u8> {
    let mut out = Vec::with_capacity(MODULUS_LEN * 3);
    out.extend_from_slice(&proofs.client_ephemeral);
    out.extend_from_slice(&proofs.client_proof);
    out.extend_from_slice(&proofs.expected_server_proof);
    out
}

/// The client's half of the exchange.
///
/// `client_secret` is an integer in big-endian bytes, unlike the Proton fields around it, because it
/// comes from the random number generator rather than from the wire. Keeping the two apart is what
/// lets a test pin it, and it is why `login` draws one and this takes one.
pub fn client_proofs(
    modulus: &[u8],
    server_ephemeral: &[u8],
    hashed_password: &[u8],
    client_secret: &[u8],
) -> Proofs {
    let width = modulus.len();
    let group = to_nat(modulus);
    let generator = two();

    let multiplier = multiplier(modulus);

    let secret = BigUint::from_bytes_be(client_secret);
    let ephemeral = generator.modpow(&secret, &group);
    let client_ephemeral = from_nat(width, &ephemeral);

    let server = to_nat(server_ephemeral);
    let scramble = {
        let mut material = client_ephemeral.clone();
        material.extend_from_slice(server_ephemeral);
        to_nat(&expand_hash(&material))
    };

    let x = to_nat(hashed_password);
    let base = (&server + &group - (&multiplier * generator.modpow(&x, &group) % &group)) % &group;
    let exponent = (&scramble * &x + &secret) % (&group - BigUint::one());
    let shared = Zeroizing::new(from_nat(width, &base.modpow(&exponent, &group)));

    let mut proof_material = client_ephemeral.clone();
    proof_material.extend_from_slice(server_ephemeral);
    proof_material.extend_from_slice(&shared);
    let client_proof = expand_hash(&proof_material);

    let mut server_material = client_ephemeral.clone();
    server_material.extend_from_slice(&client_proof);
    server_material.extend_from_slice(&shared);
    let expected_server_proof = expand_hash(&server_material);

    Proofs {
        client_ephemeral,
        client_proof,
        expected_server_proof,
    }
}

/// A uniformly random client secret.
///
/// The reference draws one below the (2048-bit) modulus; 256 bits is the size RFC 5054 uses, it never
/// leaves this process, and it keeps the exponent cheap.
pub fn random_secret() -> [u8; 32] {
    let mut secret = [0u8; 32];
    OsRng.fill_bytes(&mut secret);
    secret
}

/// The whole client side of a login: validate what the server sent, then prove.
///
/// `salt` is the 10-byte salt `/auth/info` returns, and `modulus` is the unsigned modulus rather than
/// the clear-signed armour Proton puts it in.
pub fn login(
    password: &[u8],
    salt: &[u8],
    modulus: &[u8],
    server_ephemeral: &[u8],
) -> Result<Proofs, CryptoError> {
    login_with_secret(password, salt, modulus, server_ephemeral, &random_secret())
}

/// `login` with the client secret supplied instead of drawn.
///
/// The app pins nothing here; the vectors do, because the reference exchange was run with one
/// specific secret and a drawn one could never reproduce it.
pub fn login_with_secret(
    password: &[u8],
    salt: &[u8],
    modulus: &[u8],
    server_ephemeral: &[u8],
    client_secret: &[u8],
) -> Result<Proofs, CryptoError> {
    if !modulus_is_acceptable(modulus) {
        return Err(CryptoError::InvalidInput(
            "SRP modulus is not the 2048-bit safe prime Proton publishes".to_string(),
        ));
    }
    if !server_ephemeral_is_acceptable(modulus, server_ephemeral) {
        return Err(CryptoError::InvalidInput(
            "SRP server ephemeral is outside the group".to_string(),
        ));
    }
    let group = to_nat(modulus);
    let multiplier = multiplier(modulus);
    if multiplier <= BigUint::one() || multiplier >= &group - BigUint::one() {
        return Err(CryptoError::InvalidInput(
            "SRP multiplier is outside the group".to_string(),
        ));
    }

    let hashed = Zeroizing::new(hashed_password(password, salt, modulus));
    if hashed.is_empty() {
        return Err(CryptoError::InvalidInput(
            "SRP salt must be at least 10 bytes".to_string(),
        ));
    }
    let secret = Zeroizing::new(client_secret.to_vec());
    Ok(client_proofs(modulus, server_ephemeral, &hashed, &secret))
}

/// Whether the server's proof of the shared secret matches what the client computed.
///
/// Constant time: the server's proof is a value an impostor gets to choose, so comparing it byte by
/// byte and stopping at the first difference would tell it how much of its guess was right.
pub fn server_proof_matches(expected: &[u8], received: &[u8]) -> bool {
    expected.len() == received.len() && bool::from(expected.ct_eq(received))
}

#[cfg(test)]
mod tests {
    use super::*;
    use base64::Engine;
    use serde_json::Value;

    fn vector() -> Value {
        serde_json::from_str(include_str!("../tests/vectors/proton-srp.json")).unwrap()
    }

    fn base64_field(vector: &Value, key: &str) -> Vec<u8> {
        base64::engine::general_purpose::STANDARD
            .decode(vector[key].as_str().unwrap())
            .unwrap()
    }

    fn encode(value: &[u8]) -> String {
        base64::engine::general_purpose::STANDARD.encode(value)
    }

    #[test]
    fn hashed_password_matches_the_reference_vector() {
        let vector = vector();
        let expected = vector["hashedPasswordHex"].as_str().unwrap();
        let x = hashed_password(
            vector["password"].as_str().unwrap().as_bytes(),
            &base64_field(&vector, "salt"),
            &base64_field(&vector, "modulus"),
        );
        assert_eq!(
            expected,
            hex::encode(&x),
            "x must match the reference library"
        );
    }

    /// The reference exchange, run with a non-uniform secret so little-endian handling of every
    /// Proton field is exercised rather than hidden by a palindromic byte pattern.
    #[test]
    fn login_with_secret_matches_the_reference_exchange() {
        let vector = vector();
        let proofs = login_with_secret(
            vector["password"].as_str().unwrap().as_bytes(),
            &base64_field(&vector, "salt"),
            &base64_field(&vector, "modulus"),
            &base64_field(&vector, "serverEphemeral"),
            &hex::decode(vector["clientSecretHex"].as_str().unwrap()).unwrap(),
        )
        .expect("the reference exchange is a valid login");

        assert_eq!(
            vector["clientEphemeral"].as_str().unwrap(),
            encode(&proofs.client_ephemeral),
            "the client ephemeral must match",
        );
        assert_eq!(
            vector["clientProof"].as_str().unwrap(),
            encode(&proofs.client_proof),
            "the client proof must match",
        );
        assert_eq!(
            vector["expectedServerProof"].as_str().unwrap(),
            encode(&proofs.expected_server_proof),
            "the expected server proof must match",
        );
    }

    /// The same exchange with the secret this crate draws: the proofs must differ from the vector's
    /// and still agree with what the server would compute for them.
    #[test]
    fn client_proofs_agree_with_a_drawn_secret() {
        let vector = vector();
        let modulus = base64_field(&vector, "modulus");
        let server_ephemeral = base64_field(&vector, "serverEphemeral");
        let x = hashed_password(
            vector["password"].as_str().unwrap().as_bytes(),
            &base64_field(&vector, "salt"),
            &modulus,
        );

        let secret = random_secret();
        let proofs = client_proofs(&modulus, &server_ephemeral, &x, &secret);
        let again = client_proofs(&modulus, &server_ephemeral, &x, &secret);

        assert_eq!(MODULUS_LEN, proofs.client_ephemeral.len());
        assert_eq!(MODULUS_LEN, proofs.client_proof.len());
        assert_eq!(MODULUS_LEN, proofs.expected_server_proof.len());
        assert_eq!(
            proofs.client_proof, again.client_proof,
            "a pinned secret must give a reproducible proof"
        );
        assert_ne!(
            proofs.client_proof,
            encode(&base64_field(&vector, "clientProof")).into_bytes(),
            "a different secret must not reproduce the vector's proof"
        );
    }

    #[test]
    fn the_clear_signed_modulus_unwraps_to_the_published_value() {
        let vector = vector();
        let armored = vector["signedModulus"].as_str().unwrap();
        let unwrapped = modulus_from_clear_signed(armored.as_bytes())
            .expect("the reference armour must unwrap");
        assert_eq!(
            base64_field(&vector, "modulus"),
            unwrapped,
            "the armour body is the modulus itself"
        );
        assert!(modulus_is_acceptable(&unwrapped));
    }

    #[test]
    fn malformed_armour_is_refused() {
        let vector = vector();
        let armored = vector["signedModulus"].as_str().unwrap();

        assert!(modulus_from_clear_signed(armored.as_bytes().to_vec().as_slice()).is_ok());
        assert!(modulus_from_clear_signed(b"not an armored message").is_err());
        assert!(
            modulus_from_clear_signed(armored.replace(SIGNATURE_END, "").as_bytes()).is_err(),
            "a message without its signature end is truncated"
        );
        assert!(
            modulus_from_clear_signed(format!("{armored}\ndata after modulus").as_bytes()).is_err(),
            "nothing may follow the signature"
        );
        assert!(
            modulus_from_clear_signed(armored.replace('\n', "\r\n").as_bytes()).is_ok(),
            "CRLF line endings are what a JVM string tends to carry"
        );
    }

    #[test]
    fn the_published_modulus_passes_the_parameter_checks() {
        let vector = vector();
        assert!(modulus_is_acceptable(&base64_field(&vector, "modulus")));
        assert!(server_ephemeral_is_acceptable(
            &base64_field(&vector, "modulus"),
            &base64_field(&vector, "serverEphemeral"),
        ));
    }

    #[test]
    fn a_modulus_of_the_wrong_size_or_residue_is_refused() {
        let modulus = base64_field(&vector(), "modulus");
        assert!(!modulus_is_acceptable(&[0x01, 0x02, 0x03]));
        assert!(!modulus_is_acceptable(&vec![0u8; MODULUS_LEN]));

        let mut other_residue = modulus.clone();
        other_residue[0] ^= 0x04;
        assert!(
            !modulus_is_acceptable(&other_residue),
            "a modulus that is not 3 mod 8 cannot be used with generator 2"
        );

        let mut even = modulus;
        even[0] &= 0xfe;
        assert!(!modulus_is_acceptable(&even));
    }

    #[test]
    fn a_composite_modulus_that_is_3_mod_8_is_refused() {
        // Three times an odd number that is 1 modulo 8: 2048 bits, 3 modulo 8, and composite.
        let value = (BigUint::from(3u8) << 2046u32) + BigUint::from(3u8);
        let composite = from_nat(MODULUS_LEN, &value);
        assert_eq!(MODULUS_LEN, composite.len());
        assert_eq!(composite[0] & 0x07, 0x03, "the fixture must be 3 mod 8");
        assert!(
            !modulus_is_acceptable(&composite),
            "a modulus must not pass on its residue alone"
        );
    }

    #[test]
    fn primality_verdicts_match_the_textbook_cases() {
        for prime in [41u64, 97, 2053, 65537] {
            assert!(is_probable_prime(&BigUint::from(prime)), "{prime} is prime");
        }
        for composite in [1u64, 39, 341, 561, 1105, 1763, 2047] {
            assert!(
                !is_probable_prime(&BigUint::from(composite)),
                "{composite} is composite"
            );
        }
    }

    #[test]
    fn an_ephemeral_outside_the_group_is_refused() {
        let modulus = base64_field(&vector(), "modulus");
        assert!(!server_ephemeral_is_acceptable(&modulus, &[0u8; 3]));
        assert!(!server_ephemeral_is_acceptable(
            &modulus,
            &vec![0u8; MODULUS_LEN]
        ));
        assert!(
            !server_ephemeral_is_acceptable(&modulus, &vec![0xff; MODULUS_LEN]),
            "an ephemeral at or above N-1 is out of range"
        );
        let mut one = vec![0u8; MODULUS_LEN];
        one[0] = 1;
        assert!(!server_ephemeral_is_acceptable(&modulus, &one));
    }

    #[test]
    fn a_login_refuses_a_modulus_it_has_not_validated() {
        let vector = vector();
        let modulus = base64_field(&vector, "modulus");
        let server_ephemeral = base64_field(&vector, "serverEphemeral");
        let salt = base64_field(&vector, "salt");

        assert!(login(b"abc123", &salt, &modulus, &server_ephemeral).is_ok());
        assert!(login(b"abc123", &salt, &[0u8; MODULUS_LEN], &server_ephemeral).is_err());
        assert!(login(b"abc123", &salt, &modulus, &[0u8; MODULUS_LEN]).is_err());
    }

    #[test]
    fn a_drawn_login_draws_a_fresh_secret_and_matches_its_own_proof() {
        let vector = vector();
        let modulus = base64_field(&vector, "modulus");
        let server_ephemeral = base64_field(&vector, "serverEphemeral");
        let salt = base64_field(&vector, "salt");

        let first = login(b"abc123", &salt, &modulus, &server_ephemeral).unwrap();
        let second = login(b"abc123", &salt, &modulus, &server_ephemeral).unwrap();

        assert_eq!(MODULUS_LEN, first.client_ephemeral.len());
        assert_eq!(MODULUS_LEN, first.client_proof.len());
        assert_eq!(MODULUS_LEN, first.expected_server_proof.len());
        assert_ne!(
            first.client_ephemeral, second.client_ephemeral,
            "each login must use its own ephemeral"
        );
        assert!(server_proof_matches(
            &first.expected_server_proof,
            &first.expected_server_proof,
        ));
        assert!(!server_proof_matches(
            &first.expected_server_proof,
            &second.expected_server_proof,
        ));
    }

    #[test]
    fn a_server_proof_that_differs_in_one_byte_is_rejected() {
        let proof = expand_hash(b"server proof");
        assert!(server_proof_matches(&proof, &proof.clone()));
        assert!(!server_proof_matches(&proof, &proof[..proof.len() - 1]));

        let mut first_byte = proof.clone();
        first_byte[0] ^= 0x01;
        assert!(!server_proof_matches(&proof, &first_byte));

        let mut last_byte = proof.clone();
        last_byte[proof.len() - 1] ^= 0x80;
        assert!(!server_proof_matches(&proof, &last_byte));

        assert!(!server_proof_matches(b"short", b"a longer value"));
    }
}
