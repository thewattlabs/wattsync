# Licensing decisions and provenance audit

Status: decisions confirmed by the project owner; audit is a first-pass structural review, not a
legal opinion. Last updated with the AGPL-3.0 switch.

## Decisions (confirmed)

1. **The app switches from MIT to AGPL-3.0.** Rationale: the crypto code was written mostly by
   an AI agent and the depth of its consultation of AGPL-licensed reference sources
   (Cryptomator cryptolib/cryptofs, filen-ts) cannot be proven retroactively. AGPL-3.0 is
   compatible with every dependency in the tree (MIT, BSD-2-Clause, BSD-style, Apache-2.0) and
   converts an unprovable infringement question into known, controllable compliance obligations
   (published source, retained notices). It was chosen over GPL-3.0 because GPL-3.0 would not
   cover the realistic AGPL-provenance scenarios — AGPL derivatives must stay AGPL.
2. **The MEGA SDK licence is honoured as required.** BSD-2-Clause notice retention is satisfied
   by `NOTICE` at the repo root, ahead of `libmega.so` ever being packaged into an APK.
3. **Clean-room rule (from now on, binding for contributors):** allowed references are public
   format specifications, RFCs, and the MIT-licensed SDKs (filen-sdk-go, ProtonDriveApps/sdk,
   ProtonMail/go-srp, cryptomator/siv-mode). Not allowed: copying or porting code from
   AGPL/GPL-licensed projects — cryptomator/cryptolib, cryptomator/cryptofs,
   cryptomator/cryptomator (desktop), FilenCloudDienste/filen-ts, filen-rs, filen-desktop,
   filen-mobile, filen-web, filen-cli, ProtonMail/WebClients. Behavioural compatibility
   (matching outputs, formats, protocol behaviour) is allowed and encouraged; expression is not.

## Provenance audit (first pass)

Method: structural comparison of the wattsync sources against the reference repositories
(shallow clones of meganz/sdk @ 6b382d5, cryptomator/cryptolib, cryptomator/cryptofs,
FilenCloudDienste/filen-sdk-go, FilenCloudDienste/filen-ts, ProtonDriveApps/sdk,
ProtonMail/go-srp, mwiede/jsch), plus a tree-wide search for third-party references.
Limitations: similarity review can miss subtle derivation; agent session logs are the remaining
evidence source and should be preserved.

### Cryptomator vault crypto (`crypto-core/src/vault/`, `siv.rs`, `kdf.rs`, `keywrap.rs`)

- Finding: original expression. cryptolib v2 is Java/javax.crypto with its own class
  hierarchy (ObjectPool, DestroyableSecretKey, CipherSupplier); wattsync is idiomatic Rust on
  RustCrypto with its own error type and its own additions (scrypt parameter clamping against
  hostile masterkey files, constant-time comparisons).
- Shared values are specification constants required for interop — vault format 8, SIV_GCM,
  scrypt N=2^15 r=8 p=1, masterkey file version 999, 68-byte file header, 32 KiB chunks,
  12-byte nonces, 16-byte tags, shortening threshold 220, JWT kid
  `masterkeyfile:masterkey.cryptomator`. Format constants are facts, not copyrightable
  expression.
- `org.cryptomator:cryptofs` (AGPL-3.0) is used **jvmTest-scope only** (`core/build.gradle.kts`)
  for interop proof; it is not packaged. This must remain true: shipping cryptofs in the app
  would put the whole app under AGPL-3.0 obligations regardless of this decision.
- SIV test vectors: MIT, (c) 2015-2017 Cryptomator (siv-mode); attribution lives in
  `crypto-core/tests/vectors/README.md` and is reproduced in `NOTICE`.

### filen (`crypto-core/src/filen.rs`, `FilenBackend`, `FilenCrypto`)

- Finding: original expression. Algorithm parameters match the official Go SDK exactly
  (PBKDF2-HMAC-SHA512 200 000 iterations / 64 bytes for auth v2; Argon2id t=3, m=65536, p=4,
  64 bytes for auth v3; metadata v2 key = PBKDF2(key, key, 1, 32, SHA-512); `002`/`003`
  metadata prefixes) — these are interop facts. The Go SDK is **MIT**
  (Copyright (C) 2025 Filen Cloud Dienste UG), so even the reference material is permissive.
- `crypto-core/tests/vectors/filen-official.json` holds outputs computed with that MIT Go SDK
  from dummy inputs; credited in `NOTICE`.
- No filen-ts / filen-rs (AGPL-3.0) code, files or references exist in the tree. The
  TypeScript-SDK-compatible SHA-512 metadata hash is behavioural compatibility, verified via
  vectors, not copied code.
- Honour going forward: attribution (done, `NOTICE`) + the clean-room rule above. No
  refactoring required.

### Proton Drive (branch `vibe/proton-drive-28`, not on `main`)

- Finding: original expression. `proton.rs` is textbook SRP-6a plus AES-256-GCM/HMAC/SHA-256
  helpers with its own comments; it explicitly documents what is *not* implemented (Proton's
  SRP variant, the OpenPGP key hierarchy, name encryption) rather than approximating them.
  `ProtonBackend.kt` is written against wattsync's own `Backend` SPI. No code from
  ProtonDriveApps/sdk (MIT, C#/TypeScript) or from Proton's GPL-3.0 clients was found.
- The branch already sends an honest `x-pm-appversion: external-drive-wattsync@0.1.0` header,
  matching Proton's published usage guidelines for third-party clients.
- Honour going forward: no copyright obligation (no Proton code taken). If the backend ever
  ships, Proton's usage guidelines apply as service policy — event-based sync instead of
  polling, official endpoints only, honest app identification — and Proton can rate-limit or
  block non-compliant clients. Separately, Proton has announced a breaking cryptographic model
  change targeted for end of 2026 / early 2027; the reinterpreted format will need rework then.
  Option, not obligation: adopt the MIT-licensed ProtonDriveApps/sdk after its GA instead of
  maintaining a clean-room format.

### MEGA (`MegaBackend`, `MegaGateway`, `mega-sdk-spike.yml`)

- The official SDK (meganz/sdk @ 6b382d5) is **BSD-2-Clause**, Copyright (c) 2013 Mega Limited,
  built as `libmega.so` with OpenSSL/curl/sqlite3/Crypto++ linked statically. Full notice and
  the static dependencies' notices are reproduced in `NOTICE` (decision 2).
- `libmega.so` is **not yet packaged** into the APK (only `crypto-core/jniLibs` is). Before
  packaging, an in-app credits screen must reproduce the `NOTICE` content — BSD-2-Clause
  requires the notice in the documentation or other materials distributed with the binary.

### Everything else (tree-wide sweep)

- JSch (SFTP, shipped via `jvmSharedMain`): BSD-style, (c) 2002-2015 Atsuhiko Yamanaka,
  JCraft — notice in `NOTICE`.
- Apache-2.0 stack (Kotlin, coroutines, serialization, Ktor, Compose Multiplatform, androidx):
  notices in `NOTICE`; in-app credits screen before first release.
- MINA SSHD (`sshd-sftp`): Apache-2.0, jvmTest-scope only (loopback test server).
- Rust dependencies: permissive licences only, enforced by `cargo deny check licenses`
  (`crypto-core/deny.toml`; the allow-list now includes AGPL-3.0 for the crate itself).
- Build tools (Gradle, AGP, JDK, Android SDK, NDK, cargo-ndk): not distributed, no obligations.
- Trademarks: Cryptomator, filen, MEGA, Proton names remain trademarks of their owners; the
  README disclaimer stays.

## Open follow-ups

- [ ] In-app open-source credits screen reproducing `NOTICE` before the first tagged release
      (blocking for any APK that packages `libmega.so`; recommended for all releases).
- [ ] Preserve AI-agent session logs as provenance evidence for the audit above.
- [ ] Keep `org.cryptomator:cryptofs` test-scope; review any dependency addition against the
      clean-room rule in PR review.
- [ ] Revisit the Proton backend strategy after the Proton Drive SDK GA and the announced
      cryptographic model change (end of 2026 / early 2027).
- [ ] Optional, if commercial dual-licensing is ever wanted: introduce a CLA while the project
      still has a sole human copyright holder.
