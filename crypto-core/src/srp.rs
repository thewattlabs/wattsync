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

use bcrypt::Version;
use num_bigint::BigUint;
use num_traits::Zero;
use sha2::{Digest, Sha512};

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
    let mut input = rendered.into_bytes();
    input.extend_from_slice(modulus);
    expand_hash(&input)
}

/// What the client sends back after `A`, and what it expects the server's proof to be.
#[derive(Clone, Copy)]
pub struct Proofs<'a> {
    pub client_ephemeral: &'a [u8],
    pub client_proof: &'a [u8],
    pub expected_server_proof: &'a [u8],
}

/// The client's half of the exchange.
///
/// `client_secret` is an integer in big-endian bytes, unlike the Proton fields below it, because it
/// comes from the random number generator rather than from the wire. Keeping the two apart is what
/// lets a test pin it.
pub fn client_proofs(
    modulus: &[u8],
    server_ephemeral: &[u8],
    hashed_password: &[u8],
    client_secret: &[u8],
) -> Proofs<'static> {
    let width = modulus.len();
    let n = to_nat(modulus);
    let generator = BigUint::from(2u8);

    let multiplier = {
        let mut material = from_nat(width, &generator);
        material.extend_from_slice(modulus);
        to_nat(&expand_hash(&material)) % &n
    };

    let secret = BigUint::from_bytes_be(client_secret);
    let ephemeral = generator.modpow(&secret, &n);
    let client_ephemeral = from_nat(width, &ephemeral);

    let server = to_nat(server_ephemeral);
    let scramble = {
        let mut material = client_ephemeral.clone();
        material.extend_from_slice(server_ephemeral);
        to_nat(&expand_hash(&material))
    };

    let x = to_nat(hashed_password);
    let base = (&server + &n - (&multiplier * generator.modpow(&x, &n) % &n)) % &n;
    let exponent = (&scramble * &x + &secret) % (&n - BigUint::from(1u8));
    let shared = base.modpow(&exponent, &n);
    let shared = from_nat(width, &shared);

    let mut proof_material = client_ephemeral.clone();
    proof_material.extend_from_slice(server_ephemeral);
    proof_material.extend_from_slice(&shared);
    let client_proof = expand_hash(&proof_material);

    let mut server_material = client_ephemeral.clone();
    server_material.extend_from_slice(&client_proof);
    server_material.extend_from_slice(&shared);
    let expected_server_proof = expand_hash(&server_material);

    Proofs {
        client_ephemeral: Box::leak(client_ephemeral.into_boxed_slice()),
        client_proof: Box::leak(client_proof.into_boxed_slice()),
        expected_server_proof: Box::leak(expected_server_proof.into_boxed_slice()),
    }
}

/// Whether a server-supplied modulus is one this client is willing to use.
pub fn modulus_is_acceptable(modulus: &[u8]) -> bool {
    if modulus.len() != 256 {
        return false;
    }
    let value = to_nat(modulus);
    if value.is_zero() {
        return false;
    }
    // Proton requires odd legs and a top bit, and the reference refuses a modulus of another size.
    modulus[0] & 0x03 == 0x03
}

#[cfg(test)]
mod tests {
    use super::*;
    use base64::Engine;

    const MODULUS_B64: &str = "W2z5HBi8RvsfYzZTS7qBaUxxPhsfHJFZpu3Kd6s1JafNrCCH9rfvPLrfuqocxWPgWDH2R8neK7PkNvjxto9TStuY5z7jAzWRvFWN9cQhAKkdWgy0JY6ywVn22+HFpF4cYesHrqFIKUPDMSSIlWjBVmEJZ/MusD44ZT29xcPrOqeZvwtCffKtGAIjLYPZIEbZKnDM1Dm3q2K/xS5h+xdhjnndhsrkwm9U9oyA2wxzSXFL+pdfj2fOdRwuR5nW0J2NFrq3kJjkRmpO/Genq1UW+TEknIWAb6VzJJJA244K/H8cnSx2+nSNZO3bbo6Ys228ruV9A8m6DhxmS+bihN3ttQ==";
    const SERVER_EPHEMERAL_B64: &str = "l13IQSVFBEV0ZZREuRQ4ZgP6OpGiIfIjbSDYQG3Yp39FkT2B/k3n1ZhwqrAdy+qvPPFq/le0b7UDtayoX4aOTJihoRvifas8Hr3icd9nAHqd0TUBbkZkT6Iy6UpzmirCXQtEhvGQIdOLuwvy+vZWh24G2ahBM75dAqwkP961EJMh67/I5PA5hJdQZjdPT5luCyVa7BS1d9ZdmuR0/VCjUOdJbYjgtIH7BQoZs+KacjhUN8gybu+fsycvTK3eC+9mCN2Y6GdsuCMuR3pFB0RF9eKae7cA6RbJfF1bjm0nNfWLXzgKguKBOeF3GEAsnCgK68q82/pq9etiUDizUlUBcA==";
    const SALT_B64: &str = "yKlc5/CvObfoiw==";

    fn decoded(value: &str) -> Vec<u8> {
        base64::engine::general_purpose::STANDARD
            .decode(value)
            .unwrap()
    }

    #[test]
    fn hashed_password_matches_the_reference_vector() {
        let expected = "507c325cbef5f184d85a24d887cfcb3cb4816bb0e07b32f94095d9120cc479ea260f431feb666eeaa364423d33fec0f17f77c81939f453c824e2358204b327998e633f0bd35fadd2caf996a45e8b88c856bf3e9b51987ee73fe1190888fd87511380d6fb63d70269c64096753204e8b839cb2dabc6baf4ab0b4ab3cc8dfb40d503c80b455b0ad7c1b36a8695946b53d00c9fa01e94239c25daedd565a63e5341b0ef3c467d26b03b737ed3a2920d7abac1994fe385c3d4169f041f0b1272e471c430572246013f5808553b494933cb5d628996b76a3731ee257c4eae978e8838ee20316158adaffe05dbc9fc29e77a61f3454f7777913d05a90a43b78aa29652";
        let x = hashed_password(b"abc123", &decoded(SALT_B64), &decoded(MODULUS_B64));
        assert_eq!(
            expected,
            hex::encode(&x),
            "x must match the reference library"
        );
    }
    /// From the reference library, driven with a non-uniform secret so little-endian handling of
    /// every Proton field is exercised rather than hidden by a palindromic byte pattern.
    #[test]
    fn client_proofs_match_the_reference_exchange() {
        let modulus = decoded(MODULUS_B64);
        let server_ephemeral = decoded(SERVER_EPHEMERAL_B64);
        let x = hashed_password(b"abc123", &decoded(SALT_B64), &modulus);

        let mut secret = (1u8..=255).collect::<Vec<u8>>();
        secret.push(0);

        let proofs = client_proofs(&modulus, &server_ephemeral, &x, &secret);

        assert_eq!(
            "niilHPIPkMgG497wc6srpsIZZGl+ufHUW5N+0gqSVP1i1MwgeTq4OO42QNe0pk1Scxt/zgle5UtBbR2vTyUIWaMBRC1US8IYtc6BpRTVAKL74K7ZNjAfFLioxZkwIOrNrTeOw/aENtUQY0fDO5d7AuSkeTwNYJTDg4cBT+YxaeHqVgvJodtEno9i60QuPP0I1oDNGhMMjjzLMgZVh75BFpMwtQmS32com9x1LiauPPM03Li5hQN5zyyQFwV8XenHhgsDALy9/JdO2wvuigKj5VXlvQ2jPeYW8RAjy65SbIjuBBo6UnC4JUwkILT31GWyj6xBhr9dwiyWEsViAhiXQw==",
            base64::engine::general_purpose::STANDARD.encode(proofs.client_ephemeral),
            "the client ephemeral must match",
        );
        assert_eq!(
            "gx/VhH43XnP2GF1vnk4ppRwkGQNqIUTwBhyisXq/rqiFYs93KpUTHIGUryOq+yrswzmxHLQxamIls7VAIrSHjwL0XKPdN4dgqKKJvUgcIj4dDQf4AvasH2feEyicraqqZIYnLA6xXjjl02Y0uFBPnaxIqRpdgrpCu1L6cUL2m8hvihjqlFNZpDL88r4Xs3ad8PiEs2VFTh/WVx8E/XJhuAsUTfxFzombAI09JZogYX0lL9Lk6vgr0d/czxYA1Pr7uYHtyZA5YdOSpILjQfzzxaZj87BCJ1LrQtDHKOeuMDYd6yHb/5oFplXCCvbXRBQc2rTxsGkNEq+YQTatcN7y6A==",
            base64::engine::general_purpose::STANDARD.encode(proofs.client_proof),
            "the client proof must match",
        );
        assert_eq!(
            "ZkN87Hu7Xd7crfabxHQIvsMlVoFdCcfVj7AU1QYutAatvKJOH3YCXNxTL0rqEtiUOB5Wu1xls+2eJ0aWt1zJpVrS0S0KSuxG646xTaDt4ipVrLD/tz9td92CE0SPYb1uDVVqED/VT1XeQJckZlL9Q00Tg68eX0FRDXHY8R5v0xvffWuVSE5/d99tffMsh85UYb1j7M2tPgsCm2Bf8IKnk14UrX80RmsdQW+goLtU5i+hoTSZfntszCytvEAOyYHHhbXVVFqK4wxULuJSov9axbppspogmPMs2/IvkduMS0hUqGr5QxSUC/VR8Qe1zesRrWzIEwsreKjBZ1hZ5eV0Cw==",
            base64::engine::general_purpose::STANDARD.encode(proofs.expected_server_proof),
            "the expected server proof must match",
        );
    }

    #[test]
    fn a_modulus_of_the_wrong_size_is_refused() {
        assert!(modulus_is_acceptable(&decoded(MODULUS_B64)));
        assert!(!modulus_is_acceptable(&[0x01, 0x02, 0x03]));
    }
}
