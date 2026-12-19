use wattsync_crypto::content::ContentCipher;
use wattsync_crypto::kdf::{derive_argon2id, derive_scrypt, derive_subkey, Argon2Config, ScryptConfig};
use wattsync_crypto::keys::{ContentKey, Kek, VaultKey};
use wattsync_crypto::keywrap::{unwrap_key, wrap_key};
use wattsync_crypto::names::NameCipher;

#[test]
fn passphrase_to_content_key_pipeline() {
    let scrypt_config = ScryptConfig {
        log_n: 10,
        r: 8,
        p: 1,
    };
    let kek = derive_scrypt(b"correct horse battery staple", b"vault-salt", &scrypt_config).unwrap();

    let vault_key = VaultKey::generate();
    let wrapped_vault_key = wrap_key(&kek, &vault_key.0).unwrap();
    let unwrapped_vault_key = unwrap_key(&kek, &wrapped_vault_key).unwrap();
    assert_eq!(unwrapped_vault_key, vault_key.0);

    let name_key = derive_subkey(&unwrapped_vault_key, b"dir-id", b"name-encryption", 64).unwrap();
    let name_cipher = NameCipher::new(&name_key).unwrap();
    let encrypted_name = name_cipher.encrypt_name(b"taxes-2025.pdf").unwrap();
    assert_eq!(
        name_cipher.decrypt_name(&encrypted_name).unwrap(),
        b"taxes-2025.pdf"
    );

    let content_key = ContentKey::generate();
    let wrapped_content_key = wrap_key(&kek, &content_key.0).unwrap();
    let content_cipher = ContentCipher::new(&unwrap_key(&kek, &wrapped_content_key).unwrap()).unwrap();
    let encrypted_content = content_cipher.encrypt(b"my secret file contents").unwrap();
    assert_eq!(
        content_cipher.decrypt(&encrypted_content).unwrap(),
        b"my secret file contents"
    );
}

#[test]
fn argon2id_kek_unwraps_vault_key() {
    let config = Argon2Config {
        m_cost_kib: 4096,
        t_cost: 3,
        p_cost: 2,
    };
    let kek = derive_argon2id(b"passphrase", b"salt-value", &config).unwrap();
    let vault_key = VaultKey::generate();
    let wrapped = wrap_key(&kek, &vault_key.0).unwrap();
    assert_eq!(unwrap_key(&kek, &wrapped).unwrap(), vault_key.0);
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
    let vault_key = VaultKey::generate();
    let wrapped = wrap_key(&right, &vault_key.0).unwrap();
    assert!(unwrap_key(&Kek(wrong.0), &wrapped).is_err());
}
