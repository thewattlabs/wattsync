# wattsync

Privacy-friendly folder and file synchronisation, cloud and local drives, Cryptomator compatible.

Multiplatform app (Android now, desktop and web later) for two-way sync and one-way backup between local storage, WebDAV, filen.io, SFTP and MEGA, with optional Cryptomator vault encryption.

Status: early development, no tagged release yet. The vault format and backends are tested against the published
specifications, but the app has no stable release and no on-device runtime test suite.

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
- **Overwrites are staged.** Files are written to a temporary name and moved into place; on SAF and SFTP the
  previous target is parked and only removed once the new version is in place. filen uploads a new version under
  its own id and only then trashes the one it replaced, and its deletions use the account trash, not permanent
  delete.
- **A retry never repeats what it cannot repeat.** Transport failures are retried with backoff, but an operation whose
  answer was lost is repeated only when repeating it is harmless — a move that may already have happened is reported
  rather than re-run into a "not found" — and a server that stops answering hits a deadline instead of holding the run.
- **One run per pair.** A file lock serialises manual and scheduled runs.
- **Secrets** live in the Android Keystore (StrongBox preferred) and are never written to the transfer log; app
  backups and cleartext traffic are disabled, and WebDAV requires `https://` before Basic credentials are sent.

## Building

Requirements:

- JDK 21 (Gradle toolchain, also used by the Kotlin/JVM tests); the Android modules emit Java 17 bytecode
- Rust stable with the Android targets, `cargo-ndk`, and the Android NDK — the build **fails** without them, because an
  APK without `libwattsync_crypto.so` would crash as soon as a vault or filen account is used.
  Pass `-PskipNativeCrypto=true` only when you deliberately want a crypto-less build.
- Android SDK with `platforms;android-37.1`
- The app requires **Android 9 (API 28) or newer**: `libmega.so` is compiled with `-DANDROID_PLATFORM=28`, and
  that is the only floor left. It was 29 while the Proton Drive SDK was linked — that SDK is gone (#117, #120),
  and with it the 29 it demanded.
- The [MEGA SDK](https://github.com/meganz/sdk) toolchain for the MEGA backend: NDK r27b in `MEGA_NDK_ROOT`, a
  bootstrapped [vcpkg](https://github.com/microsoft/vcpkg) in `VCPKG_ROOT`, and CMake 3.28 (CMake 4 breaks the SDK's
  build). `scripts/build-mega-sdk.sh` builds the pinned SDK for `arm64-v8a` and `x86_64` into `androidApp/build/mega`,
  and the build **fails** without it, because the app's MEGA adapter is written against those bindings and does not
  compile without them.
- No MEGA application key. MEGA stopped requiring one (its SDK documentation was corrected in 2023 and the SDK
  stopped sending the parameter in 2025), so nothing is needed at build time for MEGA, in debug or in release. A
  MEGA pair logs in with the account email and password once and then with the session key the SDK dumps, which
  is kept in Keystore instead of the password — which is what MEGA's documentation recommends, and what makes the
  SDK's local node cache worth having.

The Gradle wrapper is pinned by SHA-256, so a build runs the distribution this repository actually reviewed.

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

wattsync is released under the [GNU Affero General Public License v3.0](LICENSE),
Copyright (C) 2026 thewattlabs. Third-party material keeps its own licence; all notices are
collected in [NOTICE](NOTICE). Runtime dependencies are permissively licensed, which `cargo deny`
enforces on every build.

wattsync is an independent project. Cryptomator, filen and other names are trademarks of their respective owners;
this project is not affiliated with, sponsored by or endorsed by them. Compatibility with the Cryptomator vault
format does not imply any endorsement.
