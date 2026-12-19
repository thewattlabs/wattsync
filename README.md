# wattsync

Privacy-friendly folder and file synchronisation, cloud and local drives, Cryptomator compatible.

Multiplatform app (Android now, desktop and web later) for two-way sync and one-way backup between local storage, WebDAV, filen.io and SFTP, with optional Cryptomator vault encryption.

Status: early development, no tagged release yet. The vault format and backends are tested against the published
specifications, but the app has no stable release and no on-device runtime test suite.

See [docs/plan.md](docs/plan.md) for the architecture, decisions and delivery phases.

## Repository layout

- `crypto-core/` — Rust crate with the Cryptomator vault crypto primitives (JNI bindings for Android/JVM, Wasm bindings for Web)
- `core/` — Kotlin Multiplatform shared module (sync pair model, backend SPI, transfer log)
- `androidApp/` — Android app

## Features

- **Streaming transfers.** Files are copied in 64 KiB chunks with incremental SHA-256 — whole files are never
  held in memory on backends that support streaming (local NIO/SAF, WebDAV downloads, SFTP). Vault and filen
  transfers buffer per file (vault streaming is a follow-up).
- **Staged writes.** Every file is written to a temporary name first and only moved into place after the transfer
  completes; the previous target version is parked until the new one is in place.
- **Exclusion patterns.** Per-pair glob patterns (`*.tmp`, `**/cache/**`, `build/**`) exclude files and folders
  from both syncing and deletion.
- **Subfolder scoping.** Each side can sync a subfolder of the picked/root folder, not just the root.
- **Android background runs.** Scheduled runs use WorkManager; manual runs can use a foreground service with a
  wake lock and progress notification.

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

## Contributing

Bug reports, fixes and reviews are welcome. [CONTRIBUTING.md](CONTRIBUTING.md) covers the toolchain, the checks that
must pass, and what a change is expected to include. For anything larger than a fix, open an issue first.

## Security

Please report vulnerabilities privately through GitHub's **Security → Report a vulnerability** on this repository,
not in a public issue. [SECURITY.md](SECURITY.md) describes what is in scope and the documented limitations that are
already known.

## License

wattsync is released under the [MIT License](LICENSE).

Third-party material keeps its own licence: the Cryptomator SIV test vectors in `crypto-core/tests/vectors/` are MIT,
Copyright (c) 2015-2017 Cryptomator, as noted in that directory, and the runtime dependencies are permissively
licensed, which `cargo deny` enforces on every build.

wattsync is an independent project. Cryptomator, filen and other names are trademarks of their respective owners;
this project is not affiliated with, sponsored by or endorsed by them. Compatibility with the Cryptomator vault
format does not imply any endorsement.
