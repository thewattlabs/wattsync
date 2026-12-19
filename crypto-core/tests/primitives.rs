use wattsync_crypto::kdf::{derive_argon2id, derive_scrypt, Argon2Config, ScryptConfig};
use wattsync_crypto::keywrap::{unwrap_key, wrap_key};
use wattsync_crypto::vault;

#[test]
fn passphrase_to_raw_key_pipeline() {
    let scrypt_config = ScryptConfig {
        log_n: 10,
        r: 8,
        p: 1,
    };
    let kek = derive_scrypt(
        b"correct horse battery staple",
        b"vault-salt",
        &scrypt_config,
    )
    .unwrap();

    let raw_key = vault::random_raw_key();
    let (enc_key, mac_key) = vault::split_raw_key(&raw_key);
    let wrapped_enc = wrap_key(&kek, enc_key).unwrap();
    let wrapped_mac = wrap_key(&kek, mac_key).unwrap();
    assert_eq!(unwrap_key(&kek, &wrapped_enc).unwrap(), enc_key);
    assert_eq!(unwrap_key(&kek, &wrapped_mac).unwrap(), mac_key);
}

#[test]
fn argon2id_kek_unwraps_key() {
    let config = Argon2Config {
        m_cost_kib: 4096,
        t_cost: 3,
        p_cost: 2,
    };
    let kek = derive_argon2id(b"passphrase", b"salt-value", &config).unwrap();
    let raw_key = vault::random_raw_key();
    let (enc_key, _) = vault::split_raw_key(&raw_key);
    let wrapped = wrap_key(&kek, enc_key).unwrap();
    assert_eq!(unwrap_key(&kek, &wrapped).unwrap(), enc_key);
}

#[test]
fn wrong_passphrase_yields_wrong_kek() {
    let config = ScryptConfig {
        log_n: 10,
        r: 8,
        p: 1,
    };
    let right = derive_scrypt(b"right", b"salt", &config).unwrap();
    let wrong = derive_scrypt(b"wrong", b"salt", &config).unwrap();
    let raw_key = vault::random_raw_key();
    let (enc_key, _) = vault::split_raw_key(&raw_key);
    let wrapped = wrap_key(&right, enc_key).unwrap();
    assert!(unwrap_key(&wrong, &wrapped).is_err());
}
