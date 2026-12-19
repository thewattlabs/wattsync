# wattsync

Privacy-friendly folder and file synchronisation, cloud and local drives, Cryptomator compatible.

Multiplatform app (Android now, desktop and web later) for two-way sync and one-way backup between local storage, WebDAV, filen.io and SFTP, with optional Cryptomator vault encryption.

See [docs/plan.md](docs/plan.md) for the architecture, decisions and delivery phases.

## Repository layout

- `crypto-core/` — Rust crate with the Cryptomator vault crypto primitives (JNI bindings for Android/JVM, Wasm bindings for Web)
- `core/` — Kotlin Multiplatform shared module (sync pair model, backend SPI, transfer log)
- `androidApp/` — Android app

## Safety model

- **Incomplete scans never delete.** A failed listing aborts the run, and a file that cannot be read is treated as
  unknown rather than deleted. Nothing is removed on the strength of a scan that did not complete.
- **Deletions are limited.** A run stops instead of deleting an entire folder or more than 25% of one side
  (minimum 5 files), and a backup whose source scans empty never empties the target. The per-pair
  "allow mass deletion" option overrides this and is off by default.
- **Overwrites are staged.** Files are written to a temporary name and moved into place; on SAF, SFTP and filen the
  previous target is parked and only removed once the new version is in place. filen deletions use the account
  trash, not permanent delete.
- **One run per pair.** A file lock serialises manual and scheduled runs.
- **Secrets** live in the Android Keystore (StrongBox preferred) and are never written to the transfer log; app
  backups and cleartext traffic are disabled, and WebDAV requires `https://` before Basic credentials are sent.

## Building

Requirements:

- JDK 21 (Gradle toolchain, also used by the Kotlin/JVM tests)
- Rust stable with the Android targets, `cargo-ndk`, and the Android NDK — the build **fails** without them, because an
  APK without `libwattsync_crypto.so` would crash as soon as a vault or filen account is used.
  Pass `-PskipNativeCrypto=true` only when you deliberately want a crypto-less build.
- Android SDK with `platforms;android-36`

```bash
cargo test --manifest-path crypto-core/Cargo.toml --all-features
./gradlew :core:jvmTest :androidApp:testDebugUnitTest :androidApp:lintDebug :androidApp:assembleDebug
```

Dependency hygiene is enforced in CI: `cargo fmt --check`, `cargo clippy -D warnings`, `cargo deny check`
(advisories, bans, licences, sources) and Android lint.
