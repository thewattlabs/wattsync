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

# Proton node-key vectors

`proton/share-key.json`, `proton/link-key.json`, `proton/node-key.json`,
`proton/name.json` and `proton/content-key.json` are the four levels of a Drive
key hierarchy and the two values derived from the lowest one, produced by
running Proton's own code: the TypeScript of
`ProtonMail/WebClients` (`packages/shared/lib/keys/driveKeys.ts` at
`8b55e8a67de44e2a1520a3f63fdcc61e97c08b2d`, GPL-3.0) with
`@protontech/crypto` 2.2.0 doing the key and message operations. The program
calls `generateNodeKeys` and `encryptName` as that file defines them — the
`salt@notations.openpgpjs.org` notation, `stripTrailingSpaces` on names,
detached signatures over the passphrase, and the address key as the signer —
so what is committed is what Proton's implementation produces, not a reading
of it.

Each level is locked with a throwaway passphrase, and each passphrase is
encrypted to the level above and signed by the address key, exactly as the
`crypto` API expects a link to carry it. The chain runs address key → share
key → link key → node key.

- `share-key.json` — the share level, plus `wrongSignature`: a valid signature
  by the same address key over *different* data. The passphrase still decrypts
  and the share key still accepts it, so only the signature check can refuse
  it.
- `link-key.json` — the link level, plus `otherShare`: a second share key, and
  the reason the file carries it is that decrypting the link's passphrase with
  the wrong share must fail. There is no signature that could catch this one:
  the passphrase is encrypted to the real share key.
- `node-key.json` — the whole chain and the node level, plus the two values
  derived from the node key: `contentKeyPacket` with its signature and the
  session key it wraps, and an encrypted name with its plaintext.
- `content-key.json` — the same content-key packet alone, with the expected
  `sessionKeyHex` it unwraps to and `sessionKeyAlgorithm`. Kept apart because
  unwrapping is measured on its own (`AES-256` key material carried in an
  OpenPGP PKESK packet), not through the node-key chain.
- `name.json` — three names (a bare name, one with an extension, one with
  non-ASCII characters) with the ciphertext encrypting each one, the fixed
  32-byte `hashKeyBase64` and the `lookupHashHex` Proton's `generateLookupHash`
  produces from it, which is HMAC-SHA256 over the UTF-8 name.
- `xattr.json` — a revision's extended attributes, with the node key they are
  encrypted to and the address key that signed them. `matching` holds the
  attributes a download is checked against (the true modification time, which
  is not the API's `ModifyTime`, the plaintext size, the size of each block and
  the digests); `mismatching` is well-formed and signed too but disagrees with
  the blocks, which is a well-formed answer rather than an error and is
  therefore what keeps the two apart.

Two properties of the format are recorded here because a reimplementation gets
them wrong by default, and the vectors are what make them fail loudly:

- A node passphrase is encrypted **without** an embedded signature
  (`detached: true`). Decrypting it yields the passphrase and no verification
  status at all; the signature is verified separately, over the recovered
  plaintext. So `passphraseSignature` is checked against `passphrase`, not
  against the ciphertext.
- A name **is** signed inside its message, by the address key. The vectors'
  names carry `verificationStatus = SIGNED_AND_VALID` when checked against the
  address key, and the wrong share key case carries no signature at all.

The inputs are dummy: `wattsync@example.com`, fresh test keys, and throwaway
passphrases. No account material is involved, and no key here can reach an
account. The generator was a throwaway program run once; the vectors are the record.
`crypto-core/src/proton.rs` reads them through `include_str!` — the unlock chain,
`decrypt_name`, `lookup_hash`, `unwrap_content_key` and `ExtendedAttributes::decrypt`
are each measured against them — and `ProtonNodeKeysJniTest` reads the same files
through `wattsync.projectRoot`, so the native surface and the Rust port cannot
drift apart.

# Proton content-block vector

`proton/content-block.json` holds one content block in each packet generation Proton's clients write, for the same
fixed session key and the same plaintext, produced by Proton's own `gopenpgp` v3.5.2 (MIT License, Copyright (c)
2019 Proton Technologies AG):

- `sessionKeyHex` — the AES-256 session key, `00..1f`, which is the shape a revision's content-key packet unwraps to;
- `plaintextBase64` — the 23 bytes of a block's plaintext;
- `encryptedBase64` — `SessionKey.Encrypt`'s answer from `gopenpgp` v2.11.1, a v1 SEIPD packet carrying a literal
  packet: the generation every client in the field writes;
- `aeadEncryptedBase64` — the same plaintext from `gopenpgp` v3's `Encryption().SessionKey(...)` with
  `NewSessionKeyFromTokenWithAead`, which is what the current Drive SDK asks for: a v2 SEIPD packet with AES-256-GCM
  and a 32-byte salt;
- `encryptedSha256Base64` and `aeadEncryptedSha256Base64` — the SHA-256 of each ciphertext, base64, which is the value
  a revision records as a block's `Hash`.

The session key is a throwaway and the plaintext is a literal string: what is committed is what Proton's library
produces from those inputs, nothing account-specific. `crypto-core/src/proton/block.rs` reads this file through
`include_str!`, so both generations are measured against Proton's output rather than against each other. The other
direction was checked once, by hand, because a test cannot run Go here: the block `encrypt_block` writes is a 74-byte
v1 SEIPD that `gopenpgp`'s `SessionKey.Decrypt` answers with exactly `plaintextBase64`. A block that decrypts under
one library and not the other is the failure this file exists to catch.

# Proton Drive API fixtures

`proton/drive-tree.json` is the key material for a complete little tree — address key, share key, root
folder, one subfolder and one file — produced the same way as the vectors above, by running Proton's own
`driveKeys.ts` and `@protontech/crypto`. Every level is real: a name is encrypted to its *parent's* key and
hashed under the *parent folder's* hash key, a folder's own `NodeHashKey` is encrypted to that folder's key,
and the file carries a content-key packet wrapped to its own node key. It was written only after the program
had checked that each name decrypts back to its plaintext and verifies against the address key.

`proton/drive/*.json` are the API's own bodies, built from that material so a fixture can be decrypted rather
than merely parsed:

- `shares.json` — the `Shares` list (`ShareMetaShort`), one `Share` (`ShareMeta`, which carries the share's
  locked key and passphrase) and the `Volume` the share belongs to.
- `tree.json` — one `{"Links": [...]}` body: the flat set of links the folder-children endpoint pages over,
  each a Proton `Link` with its encrypted name, name hash, node key, encrypted passphrase and signature, plus
  `FolderProperties.NodeHashKey` for folders and `FileProperties` for files.
- `file.json` — a file's `Revisions` list, one `Revision` with its `Blocks`, and the bytes a block download
  serves, keyed by block index. `BlockContent` is the one place a fixture holds content instead of a wire
  object: the wire carries a URL and a digest, and something has to be served at that URL.

  That `Hash` is not decoration. `go-proton-api`'s `block_types.go` records it as "Encrypted block's sha256 hash,
  in base64" — over the ciphertext, before any content key is involved — and the fixture was built so that it is:
  `crypto_core::proton::verify_block` recomputes it over the bytes `BlockContent` serves. The four cases it is
  measured on are the recorded block, a block cut short by one byte, a digest taken from another revision, and a
  digest of the wrong length, which must not be read as a prefix match. A digest that is not base64 is malformed
  input rather than a mismatch, because those are different answers to a caller deciding whether to fetch the block
  again.

  The block is real ciphertext, and the file really downloads: `BlockContent` is an OpenPGP message under
  `report-link`'s own session key (`drive-tree.json`'s `sessionKeyHex` for that link), written by `gopenpgp` 2.11.1
  over the eleven bytes of `hello world`, and `Revision.XAttr` is the `matching` XAttr from `xattr.json`, which was
  generated for the same node key and declares exactly that size and block layout. So the recorded server can be
  downloaded from end to end — path, file key, content-key packet, XAttr, block, decryption — which is what
  `DriveProtonDriveGatewayTest` does, and the digest it checks is the SHA-256 of those recorded bytes.

  `Revision.ManifestSignature` (and the same field on the `Revisions` entry) is a real detached signature by
  `drive-tree.json`'s address key over that digest, produced the way the rest of this directory was: by
  `@protontech/crypto` 2.2.0's `signMessage({binaryData, signingKeys, detached: true, format: 'armored'})`, over the
  *decoded* digest rather than over its base64 text. The distinction is the point of recording it — `verify_manifest`
  rebuilds the signed value from the digests a revision declares, so a manifest computed over the base64 text would
  verify against nothing — and the length of the value is what makes it testable: one digest is one 32-byte signature
  input, so a reader that appends the wrong bytes fails rather than verifying anyway. A separate implementation agrees:
  `gpg --verify` over the same digest answers a good signature from `wattsync@example.com`.

  The write direction of the same value is measured the other way round, because a signature is not reproducible (its
  creation time is inside the hashed area, so no two runs agree byte for byte): what `sign_manifest` produces over that
  same digest is *accepted* by two implementations this tree does not share. `gopenpgp` v2.11.1 — Proton's own library,
  MIT, the one `proton/address-key.json` was generated with — verifies it with
  `KeyRing.VerifyDetached(NewPlainMessage(digest), NewPGPSignatureFromArmored(sig), now)` and refuses it when a single
  byte of the digest is flipped; `gpg --verify` answers a good signature from `wattsync@example.com` over the same bytes.
  So neither direction of the manifest is measured against itself alone, and the test that cannot run either of them
  asserts what it can: that the value is armor of a binary detached signature which this tree's verifier accepts.

  A revision's `XAttr` has the same pair of directions, and the write one is measured the same way. `ExtendedAttributes`
  reads the recorded `matching` XAttr, and `encrypt` writes one; what it writes is read back by two implementations that do
  not share this crate: `gopenpgp` v2.11.1 with `KeyRing.Decrypt(message, verificationKeyring, now)`, which answers the
  plaintext JSON and a valid signature by the address key, and `gpg --decrypt`, which prints the same JSON and *Good
  signature from "wattsync@example.com"*. The plaintext is the envelope `@protontech/drive-sdk`'s
  `generateFileExtendedAttributes` produces, so what a Proton client parses is what this tree writes, and the recorded
  fixture is what it reads.
  A node's *identity* is the third write-side value and the only one that has no vector, because there is nothing to
  record: every key, passphrase and name in it is drawn at run time. So the acceptance is the other direction again, and it
  is `gopenpgp` v2.11.1 — Proton's own library — reading what `new_node` produced under the recorded `name.json` parent:
  `KeyRing.Decrypt` with the parent key recovers the passphrase, `KeyRing.VerifyDetached` accepts the address key's
  signature over it, `Key.Unlock` opens the generated node key with that passphrase and `Key.Check` agrees it is
  self-consistent, and `KeyRing.Decrypt(name, addressKeyRing, now)` answers `wattsync-report.txt` with the signature
  verified. What the test in the crate can measure it does: the same four values are unlocked and read back through
  `unlock_child_key` and `decrypt_name`, which is the path a download takes, and two generated nodes share neither a
  passphrase nor a message.
  The two values a node's *contents* are addressed by are generated the same way and accepted the same way. A file's
  content key is a bare v3 PKESK signed by the node key, and `go-crypto`'s `packet.EncryptedKey.Decrypt` against the node
  key unwraps it to the same 32 bytes the blocks were encrypted with — which is the check that matters, because this tree
  also reads that field on the way back in; `gopenpgp`'s `VerifyDetached` accepts the signature over the key's own bytes
  against the node key. A folder's hash key is 32 random bytes in base64, sealed to the folder's own key, and `gopenpgp`
  decrypts it with that key while verifying the embedded signature, answering 44 characters that decode to 32 bytes. Both
  were measured with a throwaway Go program against the recorded `name.json` parent and are not re-run by CI, for the same
  reason the manifest and XAttr checks are not: the acceptance is that an implementation this tree does not share reads
  what this tree writes.
- `events.json` — `latestEventID` (what `/events/latest` answers) and `responses`, keyed by the cursor a client
  sends, each value one `DriveEvent` body. `Refresh` is how Proton says "your cursor is too old, walk the tree
  again", so the `"0"` entry is that answer rather than an error status.

  A server that remembers the writes it was told to make reports them the same way, which is where the pages a sync run
  is measured on come from: `MockProtonDriveServer`'s `remembersWrites` mode derives one `LinkEvent` per remembered write
  — `EventType` from `go-proton-api`'s `LinkEventType` (0 delete, 1 create, 2 update, 3 metadata-update) — carrying the
  link body the client itself sent, and for a rename the `Data.Name` its own move sealed. No event in either shape holds
  a value this tree invented; what a live account can add is only that Proton reports the same four the same way.

  Its two pages are a create and a rename: the create carries the link with its name encrypted to the *folder's* key,
  and the rename carries `Data.Name`, encrypted the same way, to the folder the file is in — which is the rule Proton
  follows for a name and the one a client gets wrong by default. The rename's payload was regenerated with the oracle
  (`@protontech/crypto` 2.2.0, the same `encryptMessage` the rest of these files use) because the first one encrypted the
  wrong folder's name, and a fixture that disagrees with the rule it is meant to demonstrate is worse than none.

The shapes are not ours: they are the field names of `drive/v2/volumes/{volumeID}/links` (the bodies a listing asks
for by id), `drive/v2/volumes/{volumeID}/files/{linkID}/revisions/{revisionID}`,
`drive/volumes/{volumeID}/events/{eventID}` and `drive/blocks` as Proton's own Go client
(`go-proton-api`) declares them, cross-checked against an independent MIT client of the same API,
`clayliddell/proton-drive-go-sdk` at `b66c3f4`, for the endpoints that client uses (`/drive/blocks`,
`/drive/v2/volumes/{id}/files`, the revision commit body and the `XAttr` envelope). A link body lives in the fixture the
flat way the older generation wrote it and the mock splits it on the way out, which is why one fixture still serves a
listing, a change event and a single-link read. Where the two describe the
same thing they agree, which is the reason both are named here. `MockProtonDriveServer` in
`core/src/jvmTest/kotlin/wattsync/core/proton/` is what serves these files, and `MockProtonDriveServerTest` is
what proves it serves them.
