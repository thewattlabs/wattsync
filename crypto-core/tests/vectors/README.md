# SIV test vectors

`siv_testcases.txt` contains a subset of the AES-SIV (RFC 5297) test vectors
from the Cryptomator `siv-mode` project
(https://github.com/cryptomator/siv-mode, `src/test/resources/testcases.txt`),
which are derived from the official RFC 5297 test vectors.

Source license: MIT License, Copyright (c) 2015-2017 Cryptomator.

Format per line: `ctrKey;macKey;plaintext;adCount;ad1;...;adN;ciphertext`,
all hex-encoded (empty string = empty byte array).

# filen v3 vectors

`filen-official.json` holds the expected outputs of the filen v3 derivations
exercised by `crypto-core/src/filen.rs`: the auth v2/v3 derived password and
encryption key, the name HMAC and the blake3 hash. They are public algorithm
outputs computed from dummy salts and passphrases; no account credentials,
keys or personal data are involved.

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
reference server performs for an address key (`go-proton-api`, `server/backend/backend.go` and
`server/backend/crypto.go`): generate a key, lock it with a random token, encrypt that token to the
account key and sign it. It carries `encryptedToken` and `tokenSignature` (the key's `Token` and
`Signature` fields) and the address key's expected fingerprint after unlocking.

`wrongSignature` is a second signature by the same account key over *different* data. It is what makes
the refusal testable: the token still decrypts and the address key would still accept its passphrase,
so only the signature check can refuse it.

