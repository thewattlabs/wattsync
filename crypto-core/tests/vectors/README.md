# SIV test vectors

`siv_testcases.txt` contains a subset of the AES-SIV (RFC 5297) test vectors
from the Cryptomator `siv-mode` project
(https://github.com/cryptomator/siv-mode, `src/test/resources/testcases.txt`),
which are derived from the official RFC 5297 test vectors.

Source license: MIT License, Copyright (c) 2015-2017 Cryptomator.

Format per line: `ctrKey;macKey;plaintext;adCount;ad1;...;adN;ciphertext`,
all hex-encoded (empty string = empty byte array).

# filen v3 vectors

`filen-official.json` holds the expected outputs of everything
`crypto-core/src/filen.rs` derives or encrypts:

- `auth2` / `auth3` — the login password and encryption key derived from the
  dummy password, for auth v2 (PBKDF2-HMAC-SHA512) and auth v3 (Argon2id), from
  the salt each records;
- `names` — the v2 and v3 name hashes of `names.input`, with the HMAC key in
  `names.v3KeyHex`;
- `data` — the SHA-512 and BLAKE3 digests of `data.plaintextBase64`, and the
  encrypted chunk for file version 2 (32-character key, ASCII nonce) and 3
  (hex key, hex nonce), at the nonce each records;
- `metadata` — the metadata envelope for versions 2 and 3 of `metadata.plaintext`
  at the nonce each records, with the key that decrypts it.

The auth, name and digest values reproduce exactly under the official Filen Go
SDK (`FilenCloudDienste/filen-sdk-go`, MIT, Copyright (C) 2025 Filen Cloud
Dienste UG (haftungsbeschränkt)). The fixed-nonce metadata and data values cannot
be emitted by that SDK's public API, which always draws a fresh nonce, so they
are verified the other way round: the official code decrypts each one to the
plaintext recorded beside it. They are public algorithm outputs computed from
dummy salts and passphrases; no account credentials, keys or personal data are
involved. See `NOTICE` for the attribution.

# Proton SRP-6a vector

`proton-srp.json` holds one complete client side of Proton's SRP-6a login as `ProtonMail/go-srp`
(MIT License, Copyright (c) 2019 Proton Technologies AG) computed it with a pinned random stream:
the published modulus, a salt, the server ephemeral, the client secret that stream produced, and the
three values the client ends up with (`clientEphemeral`, `clientProof`, `expectedServerProof`) plus
the bcrypt `hashedPasswordHex` that feeds them. `signedModulus` is the same modulus in the PGP
clear-signed frame `/auth/info` returns it in, so the armour unwrapping is measured against the
value it is supposed to contain rather than against itself.

`clientSecretHex` is `01..ff00` rather than a uniform value, so the little-endian handling of every
field is exercised instead of hidden by a palindromic byte pattern. No account credentials are
involved: the password is a throwaway, and the modulus and the server ephemeral are public values
from the reference exchange.

`crypto-core/src/srp.rs` reads this file through `include_str!` and the Kotlin `ProtonSrpJniTest`
reads it through `wattsync.projectRoot`, so the Rust port and the native boundary are measured
against the same oracle.

# Proton key-hierarchy vector

`proton/user-key.json` holds the three values that start Proton's key hierarchy, produced by running
Proton's own code: `ProtonMail/go-srp`'s `MailboxPassword` for `bcryptStringHex` and
`keyPasswordHex`, and `ProtonMail/gopenpgp` v3 `LockKey`/`Unlock` for `lockedPrivateKey`,
`fingerprintHex` and `checkOk`.

The password is a throwaway, the key salt is `00..0f`, and the key is a fresh test key with a dummy
address (`wattsync@example.com`) — no account key material is involved. No real key is committed, and
none could be: the point is that these five values are what Proton's own code produces from those
inputs, so `crypto-core/src/proton.rs` and `ProtonKeysJniTest` can be measured against it rather than
against themselves.

# Proton address-key vector

`proton/address-key.json` continues the vector above one level down, using the same sequence Proton's
reference server performs for an address key (`go-proton-api` — MIT, Copyright (c) 2020 James Houlahan
and Copyright (c) 2022 Proton AG — `server/backend/backend.go` and `server/backend/crypto.go`), with
`gopenpgp` 2.11.1 doing the key operations: generate a key, lock it with a random token, encrypt that
token to the account key and sign it. It carries `encryptedToken` and `tokenSignature` (the key's
`Token` and `Signature` fields) and the address key's expected fingerprint after unlocking.

`wrongSignature` is a second signature by the same account key over *different* data. It is what makes
the refusal testable: the token still decrypts and the address key would still accept its passphrase,
so only the signature check can refuse it.

