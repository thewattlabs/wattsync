//! Minimal DER reader used to pull the RSA private exponent out of a PKCS#8 (or PKCS#1) key.
//!
//! The filen.io name-hash key is derived from the account's RSA private key. Only the private
//! exponent `d` is needed, so the `rsa` crate (and its big-integer stack, plus the unresolved
//! RUSTSEC-2023-0071 Marvin timing advisory) is deliberately not linked into the shipped library.
//! Everything here is bounds checked; malformed input yields an error, never a panic.

use crate::error::CryptoError;

const TAG_INTEGER: u8 = 0x02;
const TAG_OCTET_STRING: u8 = 0x04;
const TAG_SEQUENCE: u8 = 0x30;
const PKCS1_VERSION: u8 = 0;

struct Reader<'a> {
    input: &'a [u8],
    offset: usize,
}

impl<'a> Reader<'a> {
    fn new(input: &'a [u8]) -> Self {
        Self { input, offset: 0 }
    }

    fn read_element(&mut self) -> Result<(u8, &'a [u8]), CryptoError> {
        let tag = *self
            .input
            .get(self.offset)
            .ok_or_else(|| CryptoError::InvalidInput("der: truncated tag".into()))?;
        self.offset += 1;
        let first_length_byte = *self
            .input
            .get(self.offset)
            .ok_or_else(|| CryptoError::InvalidInput("der: truncated length".into()))?;
        self.offset += 1;
        let length = if first_length_byte & 0x80 == 0 {
            first_length_byte as usize
        } else {
            let length_bytes = (first_length_byte & 0x7f) as usize;
            if length_bytes == 0 || length_bytes > 4 {
                return Err(CryptoError::InvalidInput(
                    "der: unsupported length encoding".into(),
                ));
            }
            let mut value: usize = 0;
            for _ in 0..length_bytes {
                let byte = *self
                    .input
                    .get(self.offset)
                    .ok_or_else(|| CryptoError::InvalidInput("der: truncated length".into()))?;
                self.offset += 1;
                value = (value << 8) | byte as usize;
            }
            value
        };
        let end = self
            .offset
            .checked_add(length)
            .ok_or_else(|| CryptoError::InvalidInput("der: length overflow".into()))?;
        let value = self
            .input
            .get(self.offset..end)
            .ok_or_else(|| CryptoError::InvalidInput("der: truncated value".into()))?;
        self.offset = end;
        Ok((tag, value))
    }

    fn expect(&mut self, expected: u8) -> Result<&'a [u8], CryptoError> {
        let (tag, value) = self.read_element()?;
        if tag != expected {
            return Err(CryptoError::InvalidInput(format!(
                "der: expected tag {expected:#04x}, found {tag:#04x}"
            )));
        }
        Ok(value)
    }
}

/// Extracts the RSA private exponent from a PKCS#8 `PrivateKeyInfo` or a bare PKCS#1
/// `RSAPrivateKey`, both of which are the shapes filen hands out.
pub fn rsa_private_exponent(der: &[u8]) -> Result<Vec<u8>, CryptoError> {
    let mut outer = Reader::new(der);
    let body = outer.expect(TAG_SEQUENCE)?;
    parse_private_key(body)
}

fn parse_private_key(body: &[u8]) -> Result<Vec<u8>, CryptoError> {
    let mut reader = Reader::new(body);
    let version = reader.expect(TAG_INTEGER)?;
    if version.len() != 1 || version[0] != PKCS1_VERSION {
        return Err(CryptoError::InvalidInput(
            "der: unsupported private key version".into(),
        ));
    }
    let mut probe = Reader::new(body);
    let _version = probe.expect(TAG_INTEGER)?;
    let (second_tag, _algorithm) = probe.read_element()?;
    match second_tag {
        TAG_SEQUENCE => {
            let private_key = probe.expect(TAG_OCTET_STRING)?;
            let mut inner = Reader::new(private_key);
            let pkcs1 = inner.expect(TAG_SEQUENCE)?;
            parse_pkcs1(pkcs1)
        }
        TAG_INTEGER => parse_pkcs1(body),
        other => Err(CryptoError::InvalidInput(format!(
            "der: unexpected private key element {other:#04x}"
        ))),
    }
}

fn parse_pkcs1(sequence: &[u8]) -> Result<Vec<u8>, CryptoError> {
    let mut reader = Reader::new(sequence);
    let version = reader.expect(TAG_INTEGER)?;
    if version.len() != 1 || version[0] != PKCS1_VERSION {
        return Err(CryptoError::InvalidInput(
            "der: unsupported RSA key version".into(),
        ));
    }
    let _modulus = reader.expect(TAG_INTEGER)?;
    let _public_exponent = reader.expect(TAG_INTEGER)?;
    let private_exponent = reader.expect(TAG_INTEGER)?;
    let exponent = match private_exponent.split_first() {
        Some((0x00, rest)) if !rest.is_empty() => rest,
        _ => private_exponent,
    };
    if exponent.is_empty() {
        return Err(CryptoError::InvalidInput(
            "der: empty private exponent".into(),
        ));
    }
    Ok(exponent.to_vec())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn encode_integer(value: &[u8]) -> Vec<u8> {
        let mut out = vec![TAG_INTEGER];
        out.push(value.len() as u8);
        out.extend_from_slice(value);
        out
    }

    fn encode_sequence(body: &[u8]) -> Vec<u8> {
        let mut out = vec![TAG_SEQUENCE, body.len() as u8];
        out.extend_from_slice(body);
        out
    }

    fn synthetic_pkcs8(private_exponent: &[u8]) -> Vec<u8> {
        let mut pkcs1 = encode_integer(&[0x00]);
        pkcs1.extend(encode_integer(&[0x00, 0xc0, 0xff, 0xee]));
        pkcs1.extend(encode_integer(&[0x01, 0x00, 0x01]));
        pkcs1.extend(encode_integer(private_exponent));
        let inner = encode_sequence(&pkcs1);
        let mut pkcs8 = encode_integer(&[0x00]);
        pkcs8.extend(encode_sequence(&[
            0x06, 0x09, 0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x01, 0x01, 0x01,
        ]));
        pkcs8.push(TAG_OCTET_STRING);
        pkcs8.push(inner.len() as u8);
        pkcs8.extend(inner);
        encode_sequence(&pkcs8)
    }

    #[test]
    fn reads_the_private_exponent_from_pkcs8() {
        let der = synthetic_pkcs8(&[0x00, 0x8f, 0x21, 0x4c]);
        assert_eq!(rsa_private_exponent(&der).unwrap(), vec![0x8f, 0x21, 0x4c]);
    }

    #[test]
    fn reads_the_private_exponent_from_pkcs1() {
        let der = synthetic_pkcs8(&[0x00, 0x8f, 0x21, 0x4c]);
        let mut outer = Reader::new(&der);
        let body = outer.expect(TAG_SEQUENCE).unwrap();
        let mut reader = Reader::new(body);
        let _version = reader.expect(TAG_INTEGER).unwrap();
        let _algorithm = reader.expect(TAG_SEQUENCE).unwrap();
        let pkcs1 = reader.expect(TAG_OCTET_STRING).unwrap();
        assert_eq!(rsa_private_exponent(pkcs1).unwrap(), vec![0x8f, 0x21, 0x4c]);
    }

    #[test]
    fn truncated_input_is_rejected_without_panicking() {
        let der = synthetic_pkcs8(&[0x00, 0x8f, 0x21, 0x4c]);
        for cut in 0..der.len() {
            assert!(
                rsa_private_exponent(&der[..cut]).is_err(),
                "cut at {cut} should fail"
            );
        }
        assert!(rsa_private_exponent(&[]).is_err());
        assert!(rsa_private_exponent(&[0x30, 0xff]).is_err());
    }
}
