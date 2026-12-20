# wattsync — plan

Privacy-friendly folder and file synchronisation across cloud and local drives, Cryptomator compatible.

## Decisions (confirmed)

- **Repository**: `thewattlabs/wattsync` (this repo)
- **License**: AGPL-3.0; third-party notices in `NOTICE`
- **Architecture**: Kotlin Multiplatform + Compose Multiplatform for the app; **Rust `crypto-core`** for all Cryptomator vault cryptography (option 1: shared Rust core from day one)
  - Android + desktop (JVM): Rust compiled as native library, called via JNI
  - Web (later): Rust compiled to Wasm (`wasm-bindgen`), called from Kotlin/Wasm via JS interop
  - Rationale: vault format 8 needs AES-SIV, XChaCha20-Poly1305 and scrypt/Argon2id, none of which exist in browser WebCrypto; a single Rust implementation keeps all platforms interoperable
- **Backends**: all of local storage, WebDAV, filen.io and SFTP are in scope. Suggested implementation order: local → WebDAV (proves the backend SPI against a standard) → filen.io → SFTP
- **Sync pairs**: the user creates sync pairs and defines the behaviour **per pair**:
  - mode: two-way sync or one-way backup
  - conflict policy: newest-wins, source-wins, target-wins, keep-both, manual
  - deletion/backup semantics: propagate, keep-on-target (additive), versioned
  - encryption per side: plain or Cryptomator vault
  - vault passphrase handling: cached in the platform secret store or prompt before each run
  - schedule

## Module layout

```
crypto-core/   Rust crate: vault crypto primitives, JNI + Wasm bindings (feature-gated)
core/          KMP shared module: sync pair model, backend SPI, transfer log, sync engine (later)
androidApp/    Android app (Compose Multiplatform, androidTarget)
desktopApp/    planned: Compose for Desktop (jvm target of core)
webApp/        planned: Compose for Web/Wasm
```

## Backend SPI

`list / metadata / read (chunked) / write / delete / move / createDirectory` with etag, mtime and size metadata where the backend provides them. All transfers stream in chunks; whole files are never held in memory.

- **Local**: Android SAF + MediaStore; `java.nio.file` on desktop; OPFS on web
- **WebDAV**: PROPFIND/PUT/DELETE/MKCOL, `getetag` for change detection
- **filen.io**: REST API (JWT auth, 2FA/TOTP); spike whether S3/WebDAV endpoints can be reused
- **SFTP**: JSch/MINA SSHD with host-key pinning; no etags, so change detection uses size + mtime + hash; not possible in a browser without a relay (out of scope for web)

## Sync engine (planned)

State-based (Unison-style): the database stores the last-known hash/size/mtime per path per side; each run compares current state against the baseline and applies the pair's policies. First run creates the baseline. Deletes propagate in two-way mode only against a baseline, never on first run. Atomic writes (temp name → rename), SHA-256 verification after every transfer, retry with backoff.

## Cryptomator integration (planned)

Vault format 8, implemented in `crypto-core` exactly per the official cryptofs specification:

- New vault: generate `vault.cryptomator` + `masterkey.cryptomator` (JWE, KEK from passphrase via scrypt/Argon2id)
- Existing vault: passphrase unwraps the vault key; unknown newer format versions are refused
- Name encryption is deterministic (AES-SIV) — stable ciphertext names, good for incremental sync
- Content keys are random per file — incremental logic must compare plaintext hashes; the transfer log stores both plaintext and ciphertext hashes
- **Interop is an explicit acceptance criterion**: JVM tests cross-check against Cryptomator's `cryptofs` library, plus manual tests with the Cryptomator desktop app (vaults created by wattsync must open in Cryptomator and vice versa)

## Transfer log (planned)

Append-only log per sync pair: UTC timestamp, direction, path, size, SHA-256 (plaintext and ciphertext), action, result, error, duration. Reruns are incremental: a file whose current hash matches the logged hash is skipped. Exportable as CSV/JSON, with a filterable log viewer in the UI.

## Scheduling (planned)

Schedule as data in `core` with platform actuals: Android WorkManager (network/charging constraints) + foreground service with progress notification for manual runs; desktop scheduler later; web limited to while the tab is open.

## Secrets (planned)

Platform secret store behind expect/actual: Android Keystore, Windows DPAPI/Credential Manager, macOS Keychain; web memory-only per session. SFTP private keys and vault passphrases live here; strict log redaction so secrets never appear in logs.

## Phases

0. **Scaffold**: done — Rust crypto-core primitives with tests, JNI/Wasm binding skeletons, KMP module structure
1. **Android MVP**: done — local + WebDAV backends, one-way backup plain→plain, manual run, transfer log
2. **Two-way sync, conflicts, scheduling, secrets**: done — see status below
3. **Cryptomator vaults** (create/unlock, plain↔encrypted) with cryptofs interop proof: done, incl. app UI wiring
4. **filen.io and SFTP backends**
5. **Desktop shell** (Windows/macOS)
6. **Web shell** (Wasm), using the Rust crypto-core via wasm-bindgen

## Current status

- **Phase 0 (scaffold)**: done. `crypto-core` Rust primitives with tests, JNI/Wasm binding skeletons, KMP module structure, Gradle wrapper, CI.
- **Phase 1 (Android MVP)**: done.
  - `BackupEngine` (commonMain): one-way backup, hash-based incremental reruns via the transfer log, atomic temp-file + move writes, deletion policies keep-on-target / propagate / versioned (with `.wattsync-versions/`), per-file failure logging, first-run delete protection
  - Backends: `NioLocalBackend` (JVM), `SafLocalBackend` (Android, Storage Access Framework), `WebDavBackend` (commonMain, Ktor; PROPFIND/MKCOL/PUT/GET/DELETE/MOVE, basic auth, percent-encoded paths), XML parsing via expect/actual `DavParser` (StAX on JVM, XmlPullParser on Android)
  - Transfer log: `TransferLogStore` interface, `InMemoryTransferLogStore`, `FileTransferLogStore` (JSON lines, platform file), SHA-256 via `Hasher` (`MessageDigestHasher` on JVM/Android)
  - Android app: pair creation with SAF folder picker, per-pair deletion policy, manual run with in-memory-only WebDAV password, transfer log viewer
  - **Verification**: 46 JVM tests pass (`:core:jvmTest`), including an end-to-end local→WebDAV backup against a mock WebDAV server (first run uploads, rerun skips, changed/new files re-upload); `:androidApp:assembleDebug` builds the APK. Android code is compile-verified but not runtime-tested on a device/emulator.
- **Known phase-1 limitations** (by design, addressed in later phases): one file is held in memory per transfer (streaming comes later); WebDAV modification times are not parsed; target-side drift is detected by size only; SKIP entries are logged on every run (log rotation later); WebDAV passwords are held in memory only (secret store is phase 2); the UI wires local→WebDAV pairs only; SAF renames overwrite via delete+rename (not atomic); two-way sync, scheduling, filen.io/SFTP and vault encryption remain open.
- **Phase 2 (two-way sync, conflicts, scheduling, secrets)**: done.
  - `TwoWaySyncEngine` (commonMain): state-based two-way sync with a persistent per-path baseline (`SyncStateStore`: in-memory + JSON file store), change detection per side (created/modified/deleted/unchanged), delete propagation in both directions governed by the pair's deletion policy, and all five conflict policies: source-wins, target-wins, newest-wins (falls back to manual when mtimes are missing/equal; edit beats delete), keep-both (target version preserved as a `.conflict-<runId>` copy), manual (flagged in the log, re-detected on rerun)
  - `SecretStore` SPI with `InMemorySecretStore` (common) and `AndroidKeystoreSecretStore` (AES-256-GCM key in Android Keystore, encrypted SharedPreferences entries)
  - Scheduling: `Schedule` model (serializable), Android `SyncWorker` (CoroutineWorker) + `PairScheduler` (unique periodic WorkManager work, unmetered/charging constraints, 15-minute minimum interval); scheduled runs read the WebDAV password from the Keystore secret store
  - Android app: mode/conflict/schedule configuration in the pair dialog, "save password" option, `PairRunner` shared by manual runs and the worker
  - **Verification**: 75 JVM tests pass (`:core:jvmTest`), including the full two-way decision matrix (merge, propagation both ways, delete policies, all conflict policies, failure handling, baseline stability on reruns); `:androidApp:assembleDebug` builds the APK. Android Keystore/WorkManager code is compile-verified but not runtime-tested on a device/emulator.
- **Known phase-2 limitations**: two-way sync hashes file contents on each run unless size+mtime match the baseline (etag-based change detection later); newest-wins needs mtimes, which the WebDAV backend does not parse yet (falls back to manual); conflict copies are kept on the target side only; WorkManager periodic work has a 15-minute minimum; the Keystore secret store and worker are not device-tested.
- **Phase 3 (Cryptomator vaults)**: done at core level, with interop proof.
  - `crypto-core` (Rust) now implements **vault format 8 / SIV_GCM** exactly per the official spec (verified against docs.cryptomator.org and the cryptofs/cryptolib/siv-mode sources): masterkey file (scrypt N=2^15 r=8 p=1, AES-KW wrapped keys, versionMac), vault config JWT (HS256 over the 64-byte raw key), RFC 5297 AES-SIV name encryption (K1=mac key, K2=enc key, dirId as associated data), 68-byte file header + chunked AES-256-GCM content (32 KiB chunks, AAD = chunk number || header nonce), directory ID hashing (base32(sha1(siv))), flattened `d/XX/…` structure, `dir.c9r`/`name.c9s`/`contents.c9r` node types, and 220-char name shortening
  - SIV verified against 54 official RFC 5297 test vectors (subset of cryptomator/siv-mode vectors, MIT, in `crypto-core/tests/vectors/`)
  - Kotlin: `VaultCrypto` interface + `JniVaultCrypto` (JNI), `Vault`, `VaultBackend` (Backend decorator presenting a decrypted view: path mapping, dirId traversal, name decryption, plaintext size computation, shortening), `VaultManager` (create/unlock); engines are now encryption-agnostic (encryption is a backend concern)
  - Engine temp files renamed to same-directory siblings (`.wattsync-tmp-<name>`) so temp→final moves stay atomic through `VaultBackend`
  - **Interop proof (both directions, against org.cryptomator:cryptofs:2.6.0)**: cryptofs-created vaults unlock and read correctly in wattsync (names, nested dirs, empty files, 100 KB multi-chunk files); wattsync-created vaults open in cryptofs and read correctly, including shortened long names; wrong passphrases are rejected by both
  - **Android native packaging**: `cargo ndk` builds `libwattsync_crypto.so` for arm64-v8a/armeabi-v7a/x86/x86_64; the APK packages all four ABIs (Gradle task `cargoNdkBuildCryptoCore`, skipped when ANDROID_NDK_ROOT is unset)
  - **Verification**: 89 JVM tests pass (`:core:jvmTest`) incl. both interop directions, `VaultBackend` roundtrips (nesting, shortening, move, delete, metadata), and an engine-level plain→encrypted incremental backup test; 38 Rust tests pass; debug APK assembles with native libs
- **Phase 3 follow-up (vault UI)**: done.
  - Pairs can mark either side as a Cryptomator vault (`sourceVault`/`targetVault` + `VaultMode` existing/create-new); vault passphrases are stored in the Android Keystore secret store (per pair and side) at pair creation, so scheduled runs work unattended
  - `PairRunner` wraps either backend in `VaultBackend` via `VaultManager.resolve` (unlock existing, or create on first run in CREATE_NEW mode); `SyncWorker` needs no changes — vault passphrases come from the secret store
  - UI: vault checkboxes with passphrase fields per side in the pair dialog, existing/create-new mode selector, vault badge on pair cards, passphrase cleanup on pair removal
  - `VaultManager.resolve` covered by JVM tests (create-if-missing, unlock existing, wrong/missing passphrase errors)
- **Known phase-3 limitations**: only SIV_GCM vaults are supported (legacy SIV_CTRMAC vaults are refused with a clear error); symlinks are skipped; whole files are held in memory (streaming later); UI, Keystore store and worker are compile- and packaging-verified but not runtime-tested on a device/emulator
- **Phase 4 (filen.io and SFTP backends)**: done at core and Android configuration level.
  - `SftpBackend` (shared JVM/Android, JSch): password and PEM private-key auth, mandatory pinned SHA-256 host-key fingerprints, configured-root confinement, recursive list/delete, metadata with size+mtime, move/rename and idempotent directory creation. Symlinks are not followed. The fingerprint is 64 hex characters over the SSH wire-encoded host key. Overwrite moves use delete+rename because standard SFTP has no portable atomic replace.
  - `FilenBackend` (commonMain) + `FilenCrypto` (Rust/JNI, Wasm bindings): native filen v3 API with auth v2 (PBKDF2-HMAC-SHA512) and v3 (Argon2id), master-key history, v3 DEK and RSA-derived HMAC name hashes, metadata v2/v3 and file-data v2/v3, encrypted path traversal, 1 MiB chunks, empty-file uploads, recursive listing, trash-based (recoverable) deletion, move/rename with the previous version parked until the new one is in place, and root-path scoping. Legacy auth v1, metadata v1 and file encryption v1/v1.5 are refused explicitly. Writes include both TypeScript SDK SHA-512 and Go SDK BLAKE3 metadata hashes; reads rely on AES-GCM authentication, size checks and the engine's SHA-256 verification rather than guessing a legacy hash algorithm.
  - Filen crypto is verified byte-for-byte against fixed vectors generated with the official Go SDK. Backend tests use an encrypted in-memory HTTP server, not a live filen account. SFTP tests run against a real loopback MINA SSHD server and verify that a wrong host key is rejected before authentication.
  - Android pairs now support local, WebDAV, filen.io and SFTP on either side. Credentials are scoped per pair/side/kind in Android Keystore; SFTP private keys and passphrases are separate entries. Existing saved local→WebDAV pairs fall back to their legacy configuration. Scheduled runs require saved credentials; filen 2FA codes are accepted for manual runs and are never stored.
  - **Verification**: 125 Kotlin JVM tests pass (including 11 SFTP integration tests, 6 filen JNI vector tests and 14 filen backend tests), 42 Rust unit tests plus 3 Rust integration tests pass, and 3 Android unit tests cover legacy/new pair serialization. `:androidApp:assembleDebug` packages all four native ABIs.
- **Known phase-4 limitations**: no live filen account or on-device/emulator runtime test was available; filen 2FA is manual-only, so scheduled runs require an account without interactive 2FA; legacy filen formats are refused; SFTP and filen overwrite moves are not atomic (they park the previous version instead of deleting it first, so a failure cannot lose data); failed filen uploads can leave uncompleted remote chunks; whole files are still held in memory; Android UI/Keystore/WorkManager integration is compile- and unit-tested but not device-tested.
- **Phase 5 — security and reliability hardening (review follow-up)**: done.
  - **Fail-closed scans**: `TwoWaySyncEngine` treats a listing failure as fatal for the run and an unreadable file as unknown (never as deleted). Previously an incomplete scan was interpreted as "everything was deleted" and the peer copy was destroyed; regression tests live in `DeletionSafetyTest`.
  - **Backends never fake an empty listing**: `SafLocalBackend` (lost SAF permission), `VaultBackend` (missing `d/` directory) and the rest throw instead of returning an empty list, and every backend reports a genuinely missing path through `NotFoundException`, so `Backend.exists()`/`metadataOrNull()` can distinguish "absent" from "unknown".
  - **The backend contract is enforced by tests**: `BackendConformance` (in `core/src/commonTest`) runs the whole `Backend` contract against an implementation, including a **denied** path — a directory that exists but cannot be listed must throw something other than `NotFoundException`, so "unknown" and "absent" are separated by a test and not only by a doc comment. `BackendCoverageRegistry` (in `commonMain`, because two modules check it) lists every implementation and what measures it; `BackendCoverageTest` reflects over the JVM classpath and `AndroidBackendCoverageTest` over the app's own classpath, so a new backend cannot be added without a conformance run or a written reason — including one that only Android can load. Current state: `FakeBackend`, `NioLocalBackend`, `WebDavBackend`, `VaultBackend`, `SftpBackend`, `FilenBackend` and `MegaBackend` all run conformance; `SafLocalBackend` is Android-only: no JVM test can load it, its entry is the registry's one `OTHER_PLATFORM` gap, and running the contract suite against it needs a fake `ContentResolver` and `DocumentFile` tree — which does not exist yet, so the gap is recorded rather than implied to be closed. What the Android-side check does guarantee is that it cannot be forgotten silently. Running WebDAV against the suite found two contract violations that no other test covered: `list` of a file returned an empty list instead of throwing (a browser would have shown an empty folder for a file), and `delete(path, recursive = false)` deleted a whole collection, because WebDAV's DELETE is recursive by protocol and the flag had never been enforced client-side. Both are fixed, and the guard now lists the collection before deleting it. `VaultBackend` then failed the same two rules in its own way: a missing vault folder was reported as a generic backend failure rather than `NotFoundException`, and its `delete` walked the ciphertext tree even when the caller asked for a non-recursive delete, so it too could remove a whole folder on request of one path. Both fixed.
  - **Deletion safety valve**: a run aborts instead of emptying one side, or deleting more than 25% of a large side (minimum 5 files), and a backup whose source scans empty never empties the target. All three are overridable per pair (`allowMassDeletion`, off by default and shown as an explicit checkbox in the UI). Emptying now needs the opt-in at any count: the old rule only fired from five files upward, so a folder of four could vanish as silently as a folder of four thousand. Two deliberate gaps remain, and they are the price of not refusing ordinary work: deleting the only file on a side propagates (nobody should have to tick "allow mass deletion" to remove their last file), and a partial deletion below the floor on a small side passes, so three of four renamed files still sync. What protects those cases instead is fail-closed scanning and the empty-source rule above.
  - **Vault creation can no longer destroy a vault**: `VaultManager.create` refuses to run when a masterkey, vault config or `d/` directory is already present, and writes the masterkey through a staging name plus a move.
  - **Recoverable log and state**: the transfer log tolerates truncated records, is compacted instead of growing forever, and appends are flushed and fsynced; the sync state file is replaced with an atomic move instead of delete-then-rename.
  - **One run per pair**: a file-lock based `PairRunLock` serialises the manual run and the scheduled worker, which previously could interleave on the same state, log and temp paths.
  - **Replace-without-loss moves**: SAF, SFTP and filen `move` park the previous target under `.wattsync-parked` and only delete it once the new file is in place; filen deletions now go to the trash instead of `/delete/permanent`. Parked and staged names are filtered from listings.
  - **HTTP hardened**: the JVM DAV parser disables DTDs and external entities (XXE was reproducible with JDK defaults), Android disables DOCDECL processing, response bodies are only parsed for successful PROPFIND statuses, and WebDAV refuses to send Basic credentials over `http://` unless `allowInsecureConnection` is set explicitly (the app UI only accepts `https://`). Ktor is configured with `followRedirects = false`.
  - **Secrets**: the Keystore key prefers StrongBox and falls back to the TEE, an undecryptable entry is dropped instead of being silently reused, backups (`android:allowBackup`, `dataExtractionRules`) and cleartext traffic are disabled, and the pair list uses stable Compose keys so credentials cannot be applied to the wrong pair.
  - **WorkManager**: permanent failures (missing credentials, validation, deletion-safety aborts) no longer retry forever; a run already in progress is skipped.
  - **MEGA rides the official SDK**: `MegaBackend` (commonMain) is written against `MegaGateway`, a small node-level interface, so the path rules — recursion, the pair's `rootPath` scope, the non-recursive delete refusal, absent versus unreadable — are measured by `BackendConformance` against an in-memory gateway. The official BSD-2 C++ SDK (`meganz/sdk`, pinned `6b382d5`) is built for Android by `scripts/build-mega-sdk.sh` through the `:androidApp:buildMegaSdk` task, on MEGA's own toolchain recipe (CMake 3.28, NDK r27b, vcpkg), in the same `core` workflow that builds the app: `libmega.so` is 27 MB stripped per ABI (measured: 27,187,160 bytes for `arm64-v8a`, 27,839,664 for `x86_64`) and pulls in nothing beyond `libc`/`libdl`/`libm`, because OpenSSL, curl, sqlite3 and cryptopp are linked statically. Media metadata, thumbnails and document previews stay off — libmediainfo does not cross-compile under the current runner, and a sync backend reads none of them — while the chat and libuv switches stay **on**: the SDK's own Java facade, `MegaApiJava`, references `isChatNotifiable`, the `httpServer*` group and the rich-preview calls, so with those switches off the generated bindings no longer declare what the facade calls and the app cannot compile against the SDK. The adapter calls none of that surface; it is the cost of driving the supported facade rather than the raw SWIG `MegaApi` and its directors, whose listener lifetime would then have to be managed by hand. Only `arm64-v8a` and `x86_64` get the library, because those are the ABIs the app is used on, and the workflow asserts both reached the APK. `:androidApp:verifyMegaSdk` fails when the library is missing, so a silent fallback to a MEGA-less app is not possible.
  - **The SWIG adapter is the only untested part**: `SwigMegaGateway` (in `androidApp`, because it needs the JNI library and the Android cache directory) translates `MegaGateway` onto `MegaApiJava`. It logs in and fetches the node tree once behind a mutex, resolves paths through the SDK's own `getNodeByPath`, and bridges MEGA's listener callbacks to suspending calls. Uploads and downloads stage through `cacheDir/mega-staging`, because the SDK's transfer API takes local file paths rather than streams: a file is written twice and held in memory once, which is the same trade every other non-local backend in this app already makes. Nothing in this class enforces a sync rule — those live in `MegaBackend` and are measured by the conformance suite — so it stays a translation layer. It has never run against a real account, and that is a decision rather than an open task: live verification was declined for this delivery, so MEGA logins, transfers and the second factor are unverified end to end and should be treated as such by anyone relying on this backend. What the pipeline does prove is everything that can be proved without an account — the SDK cross-compiles for both shipped ABIs, every SDK call the adapter makes exists in the generated bindings of the pinned commit (a missing one is a build failure, not a runtime surprise), `libmega.so` reaches the APK, and `MegaBackend` passes the whole contract suite against the fake gateway. The device checklist that would close the gap is written down in #47; it is closed unplanned, not forgotten. The application key comes from `MEGA_APP_KEY` through `buildConfigField`. A debug build may omit it, and a MEGA pair then says that this build has no key rather than sending a login that cannot succeed; a release build refuses to build without it (`verifyMegaAppKey`, wired into `preReleaseBuild`), because shipping a backend that can never authenticate would surface as a wrong password to a user who typed the right one. The key is not a secret — it lands in the APK, as in every MEGA client — so keeping it out of the repository is about provenance and rotation, and its user agent (`Wattsync-Android`) has to stay the client MEGA issued the key for.
  - **MEGA 2FA takes a code per run**: an account with two-factor authentication answers the plain login with `API_EMFAREQUIRED`, so the gateway logs in through `multiFactorAuthLogin` whenever a code was entered, and otherwise reports the missing second factor as `MissingCredentialException` — the failure the runner treats as permanent, so such an account reports it once instead of retrying forever. The code is a run credential like filen's: entered per run, never stored in the Keystore, and therefore never available to a scheduled run, which the field label says rather than leaving it to be discovered at 03:00.
  - **Proton Drive is being built on Proton's own Android SDK, and that has two costs to record**: the SDK is published on Maven Central (`me.proton.drive:sdk`, 0.36.0) and is deliberately auth-agnostic — the host supplies `ClientHost(userId, SdkHttpClient, UserAddressResolver, PublicAddressResolver)`, the SDK never refreshes a session (a 401 is handed back) and `UserAddressResolver` must return *decrypted* address private keys — so SRP-6a login, token refresh and key unwrapping stay ours, which is #44's work rather than a dependency. Licensing is not the obstacle it first looked like: every published POM declares GPL-3.0 while the source repository's `LICENSE.md` is MIT, and this project is **AGPL-3.0**, whose §13 explicitly permits combining a covered work with GPLv3 code — so the shipped combination is AGPL-3.0 and the SDK is used as published, unmodified, headers intact. Both declarations are recorded in `NOTICE`, which treats the stricter one as applying and also names the OpenSSL and SQLite that the AAR links. The real cost was the platform floor: the current AARs require `minSdk 29`, so the app's minimum moved from 26 to 29 — a dependency's supported OS range is not something to override into an OS its publisher excluded. `ProtonDriveBackend` over `ProtonDriveGateway` is in `core` and measured by `BackendConformance` against an in-memory gateway; the SDK is a dependency of the app module and `ProtonSdkHttpClient` is its host half: every request the SDK makes goes through the app's single Ktor client, bodies stream both ways without buffering, transport failures map to the exception kinds the SDK distinguishes, and an expired session is answered once — a 401 on a request without a body is replayed after `ProtonSessionSource.refresh()`, while a request with a body is not, because an upload's input stream cannot be rewound and replaying it would store a truncated file. The SDK's own retries (429, 5xx) are left to the SDK. What is missing before a pair can sign in is the session source itself: SRP-6a login, the address key hierarchy and token refresh, which is #44.
  - **Proton's SRP-6a is ported and measured against the reference implementation**: `crypto-core/src/srp.rs` carries the client half of Proton's login — the little-endian fixed-width encoding of every field, the four-part `expand_hash` (SHA-512 over the input with 0..3 appended), bcrypt for the password where the fixed `proton` suffix completes a 10-byte salt to bcrypt's 16 bytes, and the client and server proofs — ported from `ProtonMail/go-srp` (MIT), which `NOTICE` records. The test vector is go-srp's own exchange, but the expected values were **generated by running go-srp** against a pinned random stream (with a non-uniform secret, so the endianness has to be right) rather than copied from its constants: the Rust port is checked against Proton's implementation, not against itself, and the whole Rust suite (58 unit tests plus 3 integration tests) passes locally along with `cargo fmt --check`, `cargo clippy -D warnings` and `cargo deny check`. Both bindings hand the three proofs over as one buffer of three 256-byte fields, in that order, so the JNI and the Wasm surfaces cannot drift apart; `crypto-core/tests/vectors/proton-srp.json` is the single copy of the values, read by the Rust tests through `include_str!` and by the Kotlin `ProtonSrpJniTest` through the project root, so the native boundary is measured against the same oracle as the Rust port.
    The server picks the group, so the client does not take it on trust: `login` accepts a modulus only when it is 2048 bits, 3 modulo 8, a safe prime whose half is prime too, and generated by 2 — the reference's `checkParams` — and a server ephemeral only inside that group, because a modulus with a small factor lets its author recover the password from the client's proof. Miller-Rabin over ten random bases stands in for go-srp's `ProbablyPrime`-plus-Lucas pair, and the published modulus and its half both pass it, which is the test that stops a wrong verdict from being invisible. The server's proof is compared in constant time (`subtle`), because an impostor gets to choose that value. Proofs are owned buffers: the first version leaked them through `Box::leak`, and the login path now draws its own 256-bit secret and zeroizes the bcrypt string and the shared secret instead of leaving them on the heap.
    Three gaps are deliberate and written down here rather than discovered later: the modulus is not checked against the OpenPGP clear signature Proton ships it in, so a hostile server can still substitute a group it controls — the structural checks above make that substitution expensive rather than impossible; `num-bigint`'s modular exponentiation is not constant-time, so the ephemeral secret leaks through timing in a way go-srp's `saferith` avoids; and no Kotlin code performs a login yet, so the exchange is measured through the native layer but not yet used by a `ProtonSessionSource`.
  - **One backend factory, one HTTP client**: `BackendFactory` is the only place a backend is constructed (the run path and the browser used to build them separately, and drifted), and `AppServices.http` is the only `HttpClient` in the process. `PairRunner` no longer owns a client, so nothing closes the sockets a run is using when a screen or a worker finishes; the browser still closes what *it* opened (an SFTP session) in `onCleared` and never creates a vault while browsing. A unit test pins the type-to-construction table, so two endpoint types cannot silently share one branch.
  - **Vault KDF bounds**: `scryptCostParam`/`scryptBlockSize` from a (remote, untrusted) masterkey file are clamped (2^12..2^20, r <= 16, <= 512 MiB), which removes a memory-exhaustion path before authentication.
  - **Dependencies**: Kotlin 2.5.0, AGP 9.5.3, Gradle 9.9.4, Compose Multiplatform 1.13.0, ktor 3.6.3, coroutines 1.11.0, serialization 1.13.0, JSch 2.28.9, documentfile 1.1.0, activity-compose 1.13.1, lifecycle-viewmodel-compose 2.11.1, work 2.12.0; `kotlinx-datetime` was dropped in favour of `kotlin.time`; the `rsa` crate (RUSTSEC-2023-0071, no fix available) was removed and replaced by a 90-line bounds-checked DER reader (`crypto-core/src/der.rs`) that only extracts the private exponent. `cargo-deny` (advisories, bans, licences, sources) runs in CI, as do `cargo fmt --check` and `cargo clippy -D warnings`; Dependabot covers Gradle, Cargo and GitHub Actions.
  - **Build integrity**: the native library is no longer optional. Missing NDK/toolchain fails the build with an actionable message, and `verifyNativeCrypto` fails when any of the four ABIs is missing from `crypto-core/jniLibs`; `-PskipNativeCrypto=true` is the explicit opt-out.
  - **Verification**: 150 Kotlin JVM tests (including the new `DeletionSafetyTest`, `LogRobustnessTest`, `VaultSafetyTest` and `WebDavHardeningTest`), 48 Rust unit tests plus 3 integration tests, 3 Android unit tests, `cargo clippy -D warnings`, `cargo deny check`, `:androidApp:lintDebug` and a debug APK with all four native ABIs.
- **Phase 5.1 — AGP 9 / Gradle 9 migration**: done.
  - Gradle 8.14.9 → 9.9.4, AGP 8.13.2 → 9.5.3.
- **Phase 5.2 — compileSdk 37 migration**: done.
  - `compileSdk`/`targetSdk` 36 → 37.1 (using `platforms;android-37.1` on CI, expanded `compileSdk` syntax).
  - Unlocked pinned ceilings: Compose Multiplatform 1.10.0 → 1.13.0, ktor 3.5.3 → 3.6.3, lifecycle-viewmodel-compose 2.10.0 → 2.11.1.
  - Dependabot ignores for Compose/ktor/lifecycle removed.
- **Phase 5.3 — KMP Android plugin migration**: done.
  - `core/`: migrated to `com.android.kotlin.multiplatform.library` with the `android {}` target block.
  - `androidApp/`: extracted as pure Android module (no KMP plugin); `androidMain/` → `main/`, `androidUnitTest/` → `test/`.
  - Removed bypass flags (`android.builtInKotlin=false`, `android.newDsl=false`) from `gradle.properties`.
  - Removed `com.android.library` from root plugins; AGP 9 built-in Kotlin support used for `androidApp/`.
  - Design doc: `docs/kmp-plugin-migration-design.md`.
- **Phase 5.4 — build and supply-chain hardening (audit follow-up of phases 5.1–5.3)**: done.
  - **Integrity**: the Gradle distribution is pinned by `distributionSha256Sum` (9.9.4), and all GitHub Actions moved
    from moving tags to commit SHAs.
  - **Review gates**: Dependabot still takes patch and minor updates of the transport and UI stack automatically, but
    `io.ktor` 4+, `org.jetbrains.compose` 2+ and `androidx.lifecycle` 3+ are held back as reviewed changes. The AGP
    ignore now covers `com.android.kotlin.multiplatform.library`, and the dead `com.android.library` entry is gone.
  - **One Kotlin version**: AGP's built-in Kotlin compiles `androidApp` with the Kotlin Gradle plugin on the build
    classpath, so the root pin decides the app's compiler; that dependency is documented in `AGENTS.md`.
  - **Deprecated build API cleared**: `kotlin { androidLibrary {} }` (deprecated in AGP 9.5) became `kotlin { android {} }`,
    the `by getting`/`by creating` source-set delegates became `getByName`/`create`, and the deprecated
    `compose.*` dependency accessors became explicit `org.jetbrains.compose.*` coordinates.
  - **Testability**: `core` enables `withHostTest {}`, so its `commonTest` suite and `androidMain` code have an Android
    host-test path again, and `androidApp` lint now analyses the modules it depends on (`checkDependencies`).
  - **Packaging proven, not assumed**: CI asserts the APK dex contains `com/jcraft/jsch` and `core`'s Android classes
    as well as the four native ABIs, which closes the "JSch only on the compile classpath" risk the phase 5.3 design
    doc rated High.
  - **`compileSdk` aligned**: `core` and `androidApp` both build against API 37.1, matching `platforms;android-37.1`.
  - **Edge-to-edge**: `MainActivity` calls `enableEdgeToEdge()` and pads by `WindowInsets.safeDrawing`, so content is
    no longer drawn under the system bars with `targetSdk` 37.
- **Phase 5.5 — audit follow-up of the open feature work (in progress)**: an audit of the eight open pull requests for #28–#35 found that the three new backends could not work against real accounts and that one of them could corrupt data, so the work is split into reviewable slices that land in this order. The first three are in review; nothing below is on `main` yet.
  1. **One crash-safe replace**: a single `writeAtomically` behind the sync-state and transfer-log stores instead of a copy per store (#50, in review).
  2. **A written SPI contract**: `Backend` states that `list` is recursive, that an absent path is `NotFoundException` and never an empty listing, that a failed listing throws, and that deleting an absent path is a no-op; `BackendConformance` asserts all of it and runs against every backend (#51, in review).
  3. **One provider for the durable stores**: `AppServices`, so the ViewModel, the runner and the worker stop holding separate caches of the same state, log and Keystore (#52, in review).
  4. **A navigation scaffold** replacing the per-feature toggle buttons (in progress).
  5. **This documentation baseline.**
- **Backend status**: see [Backend status](#backend-status) below. Proton Drive, Mega.io and BitLocker are **not selectable**; the code for the first two lives on open branches, is exercised there by its mock-server tests, and none of it is on `main`.

- **Next**: finish the audit follow-up slices above (navigation scaffold, then the feature work of #28–#35 on top of them), then phase 6 (desktop shell) and phase 7 (web/Wasm shell)

## Backend status

| Side | Status |
| --- | --- |
| Local (SAF, `java.nio.file`), WebDAV, filen.io, SFTP | shipped |
| Cryptomator vault, `SIV_GCM` (either side) | shipped |
| Proton Drive | experimental, not selectable: SRP-6a login is ported, validated and measured against go-srp in `crypto-core`, but nothing in the app reaches it yet, and the key hierarchy, name encryption/hash and hashing are not implemented (#28, #44, #45) |
| Mega.io | experimental, not selectable: the v3 derivations have no vectors, shared nodes need RSA key exchange, and `list` still returns one level instead of the tree the engines expect (#29, #46, #47) |
| BitLocker-protected volumes | not supported: the MS-FVE metadata chain and the Elephant diffuser were never implemented against a real volume, so no pair can select one (#30, #48, #49) |

A backend moves out of "experimental" when it passes `BackendConformance`, has vectors for every format it reinterprets, and has been run against a real account (or, for BitLocker, a real encrypted image).
