use aes::cipher::generic_array::GenericArray;
use aes::cipher::{BlockEncrypt, KeyInit};
use aes::{Aes128, Aes192, Aes256};

use crate::error::CryptoError;

const BLOCK: usize = 16;

enum AesKey {
    A128(Aes128),
    A192(Aes192),
    A256(Aes256),
}

impl AesKey {
    fn new(key: &[u8]) -> Result<Self, CryptoError> {
        match key.len() {
            16 => Ok(Self::A128(
                Aes128::new_from_slice(key)
                    .map_err(|e| CryptoError::Kdf(format!("aes key: {e}")))?,
            )),
            24 => Ok(Self::A192(
                Aes192::new_from_slice(key)
                    .map_err(|e| CryptoError::Kdf(format!("aes key: {e}")))?,
            )),
            32 => Ok(Self::A256(
                Aes256::new_from_slice(key)
                    .map_err(|e| CryptoError::Kdf(format!("aes key: {e}")))?,
            )),
            actual => Err(CryptoError::InvalidKeyLength {
                expected: 32,
                actual,
            }),
        }
    }

    fn encrypt_block(&self, block: &mut [u8; BLOCK]) {
        match self {
            Self::A128(c) => c.encrypt_block(GenericArray::from_mut_slice(&mut block[..])),
            Self::A192(c) => c.encrypt_block(GenericArray::from_mut_slice(&mut block[..])),
            Self::A256(c) => c.encrypt_block(GenericArray::from_mut_slice(&mut block[..])),
        }
    }
}

fn dbl(block: &mut [u8; BLOCK]) {
    let mut carry = 0u8;
    for i in (0..BLOCK).rev() {
        let b = block[i];
        block[i] = (b << 1) | carry;
        carry = b >> 7;
    }
    if carry == 1 {
        block[BLOCK - 1] ^= 0x87;
    }
}

fn cmac(key: &AesKey, data: &[u8]) -> [u8; BLOCK] {
    let mut l = [0u8; BLOCK];
    key.encrypt_block(&mut l);
    let mut k1 = l;
    dbl(&mut k1);
    let mut k2 = k1;
    dbl(&mut k2);

    let block_count = if data.is_empty() {
        1
    } else {
        data.len().div_ceil(BLOCK)
    };
    let last_complete = !data.is_empty() && data.len().is_multiple_of(BLOCK);

    let mut state = [0u8; BLOCK];
    for i in 0..block_count.saturating_sub(1) {
        let block = &data[i * BLOCK..(i + 1) * BLOCK];
        for j in 0..BLOCK {
            state[j] ^= block[j];
        }
        key.encrypt_block(&mut state);
    }

    let mut last = [0u8; BLOCK];
    let offset = (block_count - 1) * BLOCK;
    if last_complete {
        for j in 0..BLOCK {
            last[j] = data[offset + j] ^ k1[j];
        }
    } else {
        let remaining = &data[offset..];
        last[..remaining.len()].copy_from_slice(remaining);
        last[remaining.len()] = 0x80;
        for j in 0..BLOCK {
            last[j] ^= k2[j];
        }
    }
    for j in 0..BLOCK {
        state[j] ^= last[j];
    }
    key.encrypt_block(&mut state);
    state
}

fn increment_counter(counter: &mut [u8; BLOCK]) {
    for i in (0..BLOCK).rev() {
        let (new, carry) = counter[i].overflowing_add(1);
        counter[i] = new;
        if !carry {
            break;
        }
    }
}

fn apply_ctr(key: &AesKey, iv: &[u8; BLOCK], data: &mut [u8]) {
    let mut counter = *iv;
    for chunk in data.chunks_mut(BLOCK) {
        let mut keystream = counter;
        key.encrypt_block(&mut keystream);
        for (b, k) in chunk.iter_mut().zip(keystream.iter()) {
            *b ^= *k;
        }
        increment_counter(&mut counter);
    }
}

fn s2v(
    mac_key: &AesKey,
    plaintext: &[u8],
    associated_data: &[&[u8]],
) -> Result<[u8; BLOCK], CryptoError> {
    if associated_data.len() > 126 {
        return Err(CryptoError::InvalidInput(
            "too many associated data fields".into(),
        ));
    }
    let mut d = cmac(mac_key, &[0u8; BLOCK]);
    for ad in associated_data {
        let mut doubled = d;
        dbl(&mut doubled);
        let ad_mac = cmac(mac_key, ad);
        for j in 0..BLOCK {
            d[j] = doubled[j] ^ ad_mac[j];
        }
    }
    if plaintext.len() >= BLOCK {
        let (head, tail) = plaintext.split_at(plaintext.len() - BLOCK);
        let mut p_prime = Vec::with_capacity(plaintext.len());
        p_prime.extend_from_slice(head);
        let mut end = [0u8; BLOCK];
        for j in 0..BLOCK {
            end[j] = d[j] ^ tail[j];
        }
        p_prime.extend_from_slice(&end);
        Ok(cmac(mac_key, &p_prime))
    } else {
        let mut doubled = d;
        dbl(&mut doubled);
        let mut padded = [0u8; BLOCK];
        padded[..plaintext.len()].copy_from_slice(plaintext);
        padded[plaintext.len()] = 0x80;
        let mut t = [0u8; BLOCK];
        for j in 0..BLOCK {
            t[j] = doubled[j] ^ padded[j];
        }
        Ok(cmac(mac_key, &t))
    }
}

pub fn siv_encrypt(
    mac_key: &[u8],
    enc_key: &[u8],
    plaintext: &[u8],
    associated_data: &[&[u8]],
) -> Result<Vec<u8>, CryptoError> {
    let mac_key = AesKey::new(mac_key)?;
    let enc_key = AesKey::new(enc_key)?;
    let iv = s2v(&mac_key, plaintext, associated_data)?;
    let mut out = Vec::with_capacity(BLOCK + plaintext.len());
    out.extend_from_slice(&iv);
    let mut body = plaintext.to_vec();
    let mut adjusted = iv;
    adjusted[8] &= 0x7f;
    adjusted[12] &= 0x7f;
    apply_ctr(&enc_key, &adjusted, &mut body);
    out.extend_from_slice(&body);
    Ok(out)
}

pub fn siv_decrypt(
    mac_key: &[u8],
    enc_key: &[u8],
    ciphertext: &[u8],
    associated_data: &[&[u8]],
) -> Result<Vec<u8>, CryptoError> {
    if ciphertext.len() < BLOCK {
        return Err(CryptoError::InvalidCiphertext(
            "siv ciphertext too short".into(),
        ));
    }
    let mac_key = AesKey::new(mac_key)?;
    let enc_key = AesKey::new(enc_key)?;
    let (iv, body) = ciphertext.split_at(BLOCK);
    let mut iv_array = [0u8; BLOCK];
    iv_array.copy_from_slice(iv);
    let mut adjusted = iv_array;
    adjusted[8] &= 0x7f;
    adjusted[12] &= 0x7f;
    let mut plaintext = body.to_vec();
    apply_ctr(&enc_key, &adjusted, &mut plaintext);
    let control = s2v(&mac_key, &plaintext, associated_data)?;
    let mut diff = 0u8;
    for i in 0..BLOCK {
        diff |= iv_array[i] ^ control[i];
    }
    if diff != 0 {
        return Err(CryptoError::Decryption("siv authentication failed".into()));
    }
    Ok(plaintext)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn hex(s: &str) -> Vec<u8> {
        if s.is_empty() {
            return Vec::new();
        }
        (0..s.len())
            .step_by(2)
            .map(|i| u8::from_str_radix(&s[i..i + 2], 16).unwrap())
            .collect()
    }

    #[test]
    fn rfc5297_vectors() {
        let data = include_str!("../tests/vectors/siv_testcases.txt");
        let mut count = 0;
        for (line_no, line) in data.lines().enumerate() {
            if line.is_empty() {
                continue;
            }
            let fields: Vec<&str> = line.split(';').collect();
            let ctr_key = hex(fields[0]);
            let mac_key = hex(fields[1]);
            let plaintext = hex(fields[2]);
            let ad_count: usize = fields[3].parse().unwrap();
            let ad: Vec<Vec<u8>> = fields[4..4 + ad_count].iter().map(|f| hex(f)).collect();
            let ad_refs: Vec<&[u8]> = ad.iter().map(|a| a.as_slice()).collect();
            let expected = hex(fields[4 + ad_count]);

            let encrypted = siv_encrypt(&mac_key, &ctr_key, &plaintext, &ad_refs).unwrap();
            assert_eq!(
                encrypted,
                expected,
                "line {} encryption mismatch",
                line_no + 1
            );

            let decrypted = siv_decrypt(&mac_key, &ctr_key, &expected, &ad_refs).unwrap();
            assert_eq!(
                decrypted,
                plaintext,
                "line {} decryption mismatch",
                line_no + 1
            );
            count += 1;
        }
        assert!(count > 50, "expected many vectors, ran {count}");
    }

    #[test]
    fn tampered_ciphertext_fails() {
        let mut ct = siv_encrypt(&[1u8; 32], &[2u8; 32], b"hello", &[b"ad"]).unwrap();
        let last = ct.len() - 1;
        ct[last] ^= 0xff;
        assert!(siv_decrypt(&[1u8; 32], &[2u8; 32], &ct, &[b"ad"]).is_err());
    }

    #[test]
    fn wrong_associated_data_fails() {
        let ct = siv_encrypt(&[1u8; 32], &[2u8; 32], b"hello", &[b"ad-a"]).unwrap();
        assert!(siv_decrypt(&[1u8; 32], &[2u8; 32], &ct, &[b"ad-b"]).is_err());
    }

    #[test]
    fn deterministic() {
        let a = siv_encrypt(&[1u8; 32], &[2u8; 32], b"name", &[b"dir"]).unwrap();
        let b = siv_encrypt(&[1u8; 32], &[2u8; 32], b"name", &[b"dir"]).unwrap();
        assert_eq!(a, b);
    }
}
