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
3. **Cryptomator vaults** (create/unlock, plain↔encrypted) with cryptofs interop proof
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
- **Next**: phase 3 (Cryptomator vaults with cryptofs interop proof) or phase 4 (filen.io/SFTP backends)
