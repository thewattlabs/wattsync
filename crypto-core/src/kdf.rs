use argon2::{Algorithm, Argon2, Params as Argon2Params, Version};
use scrypt::{scrypt, Params as ScryptParams};

use crate::error::CryptoError;
use crate::keys::Kek;

pub struct ScryptConfig {
    pub log_n: u8,
    pub r: u32,
    pub p: u32,
}

pub struct Argon2Config {
    pub m_cost_kib: u32,
    pub t_cost: u32,
    pub p_cost: u32,
}

pub fn derive_scrypt(
    passphrase: &[u8],
    salt: &[u8],
    config: &ScryptConfig,
) -> Result<Kek, CryptoError> {
    let params = ScryptParams::new(config.log_n, config.r, config.p, 32)
        .map_err(|e| CryptoError::Kdf(format!("invalid scrypt params: {e:?}")))?;
    let mut key = [0u8; 32];
    scrypt(passphrase, salt, &params, &mut key)
        .map_err(|e| CryptoError::Kdf(format!("scrypt failed: {e:?}")))?;
    Ok(Kek(key))
}

pub fn derive_argon2id(
    passphrase: &[u8],
    salt: &[u8],
    config: &Argon2Config,
) -> Result<Kek, CryptoError> {
    let params = Argon2Params::new(config.m_cost_kib, config.t_cost, config.p_cost, Some(32))
        .map_err(|e| CryptoError::Kdf(format!("invalid argon2 params: {e:?}")))?;
    let argon2 = Argon2::new(Algorithm::Argon2id, Version::V0x13, params);
    let mut key = [0u8; 32];
    argon2
        .hash_password_into(passphrase, salt, &mut key)
        .map_err(|e| CryptoError::Kdf(format!("argon2id failed: {e:?}")))?;
    Ok(Kek(key))
}

pub fn derive_subkey(
    ikm: &[u8],
    salt: &[u8],
    info: &[u8],
    length: usize,
) -> Result<Vec<u8>, CryptoError> {
    let hkdf = hkdf::Hkdf::<sha2::Sha256>::new(Some(salt), ikm);
    let mut okm = vec![0u8; length];
    hkdf
        .expand(info, &mut okm)
        .map_err(|e| CryptoError::Kdf(format!("hkdf expand failed: {e:?}")))?;
    Ok(okm)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn scrypt_is_deterministic() {
        let config = ScryptConfig {
            log_n: 10,
            r: 8,
            p: 1,
        };
        let a = derive_scrypt(b"passphrase", b"salt-value", &config).unwrap();
        let b = derive_scrypt(b"passphrase", b"salt-value", &config).unwrap();
        assert_eq!(a.0, b.0);
    }

    #[test]
    fn scrypt_differs_for_different_passphrases() {
        let config = ScryptConfig {
            log_n: 10,
            r: 8,
            p: 1,
        };
        let a = derive_scrypt(b"passphrase-a", b"salt-value", &config).unwrap();
        let b = derive_scrypt(b"passphrase-b", b"salt-value", &config).unwrap();
        assert_ne!(a.0, b.0);
    }

    #[test]
    fn argon2id_is_deterministic() {
        let config = Argon2Config {
            m_cost_kib: 4096,
            t_cost: 3,
            p_cost: 2,
        };
        let a = derive_argon2id(b"passphrase", b"salt-value", &config).unwrap();
        let b = derive_argon2id(b"passphrase", b"salt-value", &config).unwrap();
        assert_eq!(a.0, b.0);
    }

    #[test]
    fn hkdf_subkey_depends_on_info() {
        let a = derive_subkey(b"ikm", b"salt", b"info-a", 64).unwrap();
        let b = derive_subkey(b"ikm", b"salt", b"info-b", 64).unwrap();
        let a2 = derive_subkey(b"ikm", b"salt", b"info-a", 64).unwrap();
        assert_eq!(a, a2);
        assert_ne!(a, b);
        assert_eq!(a.len(), 64);
    }
}
