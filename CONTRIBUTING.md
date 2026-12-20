# Contributing

Thanks for taking a look at wattsync. Bug reports, fixes and reviews are welcome.

By contributing you agree that your contribution is licensed under the [AGPL-3.0 License](LICENSE).

Automated contributors start with [AGENTS.md](AGENTS.md), which records the invariants this project will not trade
away for a passing build.

## Before you start

- Security issues do **not** belong in issues or pull requests — follow [SECURITY.md](SECURITY.md) instead.
- For anything larger than a fix, open an issue first so the design can be agreed before you write code.
- Never commit real credentials, host keys, tokens, or a vault masterkey. Test fixtures are dummy values generated at
  test runtime.

## Requirements

- JDK 21 (the Gradle toolchain, also used by the Kotlin/JVM tests)
- Rust stable with the four Android targets, `cargo-ndk`, and the Android NDK — the Android build fails without
  them on purpose, since an APK without `libwattsync_crypto.so` would crash as soon as a vault or filen account is
  used
- Android SDK with `platforms;android-37.1`
- The MEGA SDK toolchain, because the app's MEGA adapter is compiled against its bindings: NDK r27b in `MEGA_NDK_ROOT`,
  a bootstrapped vcpkg in `VCPKG_ROOT`, and CMake 3.28 (CMake 4 breaks the SDK's build).
- MEGA needs no application key: MEGA retired them and the pinned SDK no longer sends one, so a debug and a release
  build ask for nothing extra. A MEGA pair authenticates with the account email and password and then with the
  session key the SDK dumps.

## Build and test

```bash
cargo test --manifest-path crypto-core/Cargo.toml --all-features
./gradlew :core:jvmTest :androidApp:testDebugUnitTest :androidApp:lintDebug :androidApp:assembleDebug
```

Checks that must pass before a pull request is reviewable, and that CI enforces:

```bash
cargo fmt --manifest-path crypto-core/Cargo.toml --check
cargo clippy --manifest-path crypto-core/Cargo.toml --all-targets --all-features -- -D warnings
cargo deny --manifest-path crypto-core/Cargo.toml check advisories bans licenses sources
```

`cargo deny` also gates the dependency licences and blocklists; a new dependency that fails it needs a better
argument than an allow-list entry.

## What a good change looks like

- **Safety and crypto changes need tests.** Anything that touches deletion, scanning, overwriting, key derivation or
  wire formats needs a regression test that fails before the fix. `DeletionSafetyTest`, `LogRobustnessTest`,
  `VaultSafetyTest` and `WebDavHardeningTest` are the reference for the level of detail expected.
- **Crypto stays spec-faithful.** `crypto-core` follows the Cryptomator vault format 8 and filen v3 specifications.
  Change behaviour only against the published spec or a vector, and add the vector under `crypto-core/tests/vectors/`.
- **Interop is proven, not assumed.** Vault changes should keep the cryptofs interop tests passing in both
  directions.
- **Fail closed.** When in doubt, abort a run instead of deleting data, and distinguish "absent" from "unknown".
- **Match the surrounding code.** Kotlin official style (4-space indent), `cargo fmt` for Rust, no dead code, no
  commented-out blocks, and no new dependency unless the existing stack cannot do the job.
- **Keep the supply chain pinned.** GitHub Actions use commit SHAs with the version in a trailing comment, and the
  Gradle wrapper's `distributionSha256Sum` moves together with `distributionUrl`. Do not unpin either to fix a build.

## Commits and pull requests

- Keep commits focused and describe the change in the imperative mood: `core: never delete from an incomplete scan`.
- Fill in the pull request template, and list the commands you ran.
- Dependency upgrades that need a newer AGP or `compileSdk` are a deliberate migration, not a version bump: update
  the pins, the Dependabot ignores and the CI setup in the same pull request.

## Reporting a bug

Include the app version or commit, the two sides of the pair (local, WebDAV, SFTP, filen), whether a vault is
involved, and the relevant excerpt of the transfer log. Redact hostnames, usernames and paths you do not want public.
