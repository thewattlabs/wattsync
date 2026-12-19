# wattsync — plan

Privacy-friendly folder and file synchronisation across cloud and local drives, Cryptomator compatible.

## Decisions (confirmed)

- **Repository**: `thewattlabs/wattsync` (this repo)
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
  - **Deletion safety valve**: a run aborts instead of deleting an entire folder, or more than 25% of a side (minimum 5 files), and a backup whose source scans empty never empties the target. Both are overridable per pair (`allowMassDeletion`, off by default and shown as an explicit checkbox in the UI).
  - **Vault creation can no longer destroy a vault**: `VaultManager.create` refuses to run when a masterkey, vault config or `d/` directory is already present, and writes the masterkey through a staging name plus a move.
  - **Recoverable log and state**: the transfer log tolerates truncated records, is compacted instead of growing forever, and appends are flushed and fsynced; the sync state file is replaced with an atomic move instead of delete-then-rename.
  - **One run per pair**: a file-lock based `PairRunLock` serialises the manual run and the scheduled worker, which previously could interleave on the same state, log and temp paths.
  - **Replace-without-loss moves**: SAF, SFTP and filen `move` park the previous target under `.wattsync-parked` and only delete it once the new file is in place; filen deletions now go to the trash instead of `/delete/permanent`. Parked and staged names are filtered from listings.
  - **HTTP hardened**: the JVM DAV parser disables DTDs and external entities (XXE was reproducible with JDK defaults), Android disables DOCDECL processing, response bodies are only parsed for successful PROPFIND statuses, and WebDAV refuses to send Basic credentials over `http://` unless `allowInsecureConnection` is set explicitly (the app UI only accepts `https://`). Ktor is configured with `followRedirects = false`.
  - **Secrets**: the Keystore key prefers StrongBox and falls back to the TEE, an undecryptable entry is dropped instead of being silently reused, backups (`android:allowBackup`, `dataExtractionRules`) and cleartext traffic are disabled, and the pair list uses stable Compose keys so credentials cannot be applied to the wrong pair.
  - **WorkManager**: permanent failures (missing credentials, validation, deletion-safety aborts) no longer retry forever; a run already in progress is skipped.
  - **Vault KDF bounds**: `scryptCostParam`/`scryptBlockSize` from a (remote, untrusted) masterkey file are clamped (2^12..2^20, r <= 16, <= 512 MiB), which removes a memory-exhaustion path before authentication.
  - **Dependencies**: Kotlin 2.5.0, AGP 8.13.2, Gradle 8.14.9, Compose Multiplatform 1.10.0, ktor 3.5.2, coroutines 1.11.0, serialization 1.13.0, JSch 2.28.9, documentfile 1.1.0, activity-compose 1.13.1, work 2.12.0; `kotlinx-datetime` was dropped in favour of `kotlin.time`; the `rsa` crate (RUSTSEC-2023-0071, no fix available) was removed and replaced by a 90-line bounds-checked DER reader (`crypto-core/src/der.rs`) that only extracts the private exponent. `cargo-deny` (advisories, bans, licences, sources) runs in CI, as do `cargo fmt --check` and `cargo clippy -D warnings`; Dependabot covers Gradle, Cargo and GitHub Actions.
  - **Pinned ceilings (deliberate)**: Compose Multiplatform >= 1.11, lifecycle >= 2.11, ktor >= 3.6 and okhttp >= 5.5 require AGP 9.1+ and `compileSdk 37`. Moving to AGP 9 also requires the Kotlin Multiplatform Android plugin migration, so these are pinned and ignored by Dependabot until that upgrade is done deliberately.
  - **Build integrity**: the native library is no longer optional. Missing NDK/toolchain fails the build with an actionable message, and `verifyNativeCrypto` fails when any of the four ABIs is missing from `crypto-core/jniLibs`; `-PskipNativeCrypto=true` is the explicit opt-out.
  - **Verification**: 223 Kotlin JVM tests (including the new `DeletionSafetyTest`, `LogRobustnessTest`, `VaultSafetyTest`, `WebDavHardeningTest`, the streamed cryptofs interop tests and the filen streaming tests), 55 Rust unit tests plus 3 integration tests, 3 Android unit tests, `cargo clippy -D warnings`, `cargo deny check`, `:androidApp:lintDebug` and a debug APK with all four native ABIs.
- **Phase 5 follow-up — streaming, exclusions, subfolders, Android permissions** (PR2): done, plus the audit follow-up (parked-copy recovery, SFTP `duplicate`, WebDAV upload streaming, incremental-backup cost, exclusion semantics, fail-closed subfolder listing, folder browser, foreground promotion).
  - **Streaming transfers**: `Backend` SPI gained `openInputStream`/`openOutputStream(path, sizeBytes)` with default buffering implementations; `NioLocalBackend`, `SafLocalBackend`, `SftpBackend` and `WebDavBackend` (both directions, via a `WriteChannelContent` body) override them for true chunked I/O. `streamCopy`/`hashFile`/`copyStaged` helpers in `core/spi/StreamCopy.kt` copy in 64 KiB chunks while computing SHA-256 incrementally (`Hasher.newIncrementalSha256`), and close the source when the target cannot be opened. `VaultBackend` and `FilenBackend` override both as well: the vault encrypts and decrypts one 32 KiB content chunk per call through new chunk-wise JNI/Wasm primitives (`newFileContentHeader`, `encryptFileContentChunk`, `decryptFileContentChunk`), and filen encrypts and uploads one 1 MiB chunk at a time while a handle-based native hasher (`FilenCryptoNative.newDataHasher`) produces the SHA-512 and BLAKE3 of the plaintext for the encrypted metadata.
  - **Copies inside one backend**: `Backend.duplicate(source, target, hasher, size)` is the SPI for a copy that must not hold two transfers on one backend. SFTP overrides it with a second connection and refuses a second concurrent transfer with an actionable error, which fixes `KEEP_BOTH` conflict resolution on SFTP targets.
  - **Staged writes and recovery**: all engine write paths go through temp-file + `moveParkingExisting`, so the previous target version is parked until the new one is fully in place. `recoverStagedWrites` restores a parked copy whose real name is missing at the start of every scan, so an interrupted overwrite can no longer be read as a deletion and propagated; restored paths are counted and logged.
  - **Two-factor logins**: a filen login only sends `twoFactorCode` when the user entered one, and a rejected login without a code raises `FilenLoginRejectedException`, whose message names the password and the two-factor code instead of the client sending a placeholder code.
  - **Incremental backup cost**: an unchanged file is detected from the recorded size plus one streaming read of the source and is no longer uploaded first; `VERSIONED` only saves a version when the file actually changes, and copies it with `duplicate` instead of buffering it.
  - **Exclusion patterns**: `SyncPair.exclusions` with `.gitignore` semantics — a bare name matches a file or folder at any depth, a pattern containing a slash is anchored to the pair root, a leading slash anchors a single-segment pattern, `**` crosses folders, and segment matching is memoised so a hostile pattern cannot stall a run. Excluded files are neither synced nor deleted on either side.
  - **Subfolder selection**: `SubfolderBackend` scopes any backend to a subfolder and fails the scan when the backend lists a path outside it; `core/browse/FolderBrowser` turns a backend's listing into one level of folders and the pair dialog browses the tree for local, WebDAV, filen and SFTP. `Content-Length` is passed to streaming uploads.
  - **Android background runs**: scheduled runs call `setForeground` on the worker with `FOREGROUND_SERVICE_TYPE_DATA_SYNC` (the manifest merges the type into `SystemForegroundService`), manual runs hold a `dataSync` foreground service with a two-hour wake lock and a channel-shared notification, and the service overrides `onTimeout` for the API 35 daily limit.
  - **Subfolder scoping**: `SubfolderBackend` decorator scopes any backend to a subfolder; `rootPath` on `StoredEndpoint` is now honoured for LOCAL (within the SAF tree) and WebDAV (on the server) in addition to SFTP/filen.
  - **Android permissions**: manifest adds `POST_NOTIFICATIONS`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, `WAKE_LOCK`; `SyncForegroundService` runs manual syncs in the foreground with a wake lock; runtime notification permission requested on Android 13+. SAF persistable URI permissions (already in place) cover local and third-party document providers; WorkManager covers scheduled background runs.
- **Next**: AGP 9 / compileSdk 37 migration, vault streaming, then phase 6 (desktop shell) and phase 7 (web/Wasm shell)
