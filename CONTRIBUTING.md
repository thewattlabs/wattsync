# Contributing

Thanks for looking at wattsync. Bug reports, fixes and reviews are welcome.

By contributing you agree that your contribution is licensed under the [AGPL-3.0 License](LICENSE).

Two documents cover the ground this file does not: [README.md](README.md) for what the app does and what it needs,
[SPECS.md](SPECS.md) for how it is built and what it guarantees. Automated contributors should read
[AGENTS.md](AGENTS.md) first — it lists the invariants this project will not trade for a passing build.

## Before you start

- **Security issues do not belong in issues or pull requests.** Report them privately through GitHub's
  **Security → Report a vulnerability**; [SPECS.md](SPECS.md#14-reporting-a-vulnerability) lists what is in scope.
- For anything larger than a fix, open an issue first so the design can be agreed before you write code.
- Never commit real credentials, host keys, tokens or a vault masterkey. Test fixtures are dummy values generated at test
  runtime, and CI's review will catch what yours does not.

## Setting up

The toolchain is not small, because the app links two native libraries. The full list is in
[README.md](README.md#building-it); in short: JDK 21, the Android SDK with `platforms;android-37.1`, Rust stable with the
Android targets plus `cargo-ndk` and the NDK, and — only if you touch anything MEGA-related — its SDK toolchain (NDK r27b,
vcpkg, CMake 3.28).

`crypto-core` builds and tests without any of that, so start there when your change is in Rust.

## What CI enforces

```bash
cargo fmt --manifest-path crypto-core/Cargo.toml --check
cargo clippy --manifest-path crypto-core/Cargo.toml --all-targets --all-features -- -D warnings
cargo deny --manifest-path crypto-core/Cargo.toml check advisories bans licenses sources
cargo test --manifest-path crypto-core/Cargo.toml --all-features

./gradlew :core:jvmTest :androidApp:testDebugUnitTest :androidApp:lintDebug :androidApp:assembleDebug
```

Two workflows run these. The Rust one also compiles both binding features. The core one assembles the APK and then
inspects it — native ABIs present, `minSdkVersion` 28, JSch and `core`'s Android classes reachable from the dex — because
a dependency that is only on the compile classpath would otherwise fail on a user's device instead of in CI.

`cargo deny` also gates dependency licences and blocklists. A new dependency that fails it needs a better argument than
an allow-list entry.

## What a good change looks like

- **Safety and crypto changes come with a regression test that fails before the fix.** Anything touching deletion,
  scanning, overwriting, key derivation or wire formats. The suites named in [SPECS.md](SPECS.md#12-testing-strategy)
  are the level of detail expected.
- **Stay spec-faithful.** `crypto-core` implements published formats; change behaviour only against the specification or a
  vector, and add the vector under `crypto-core/tests/vectors/`. Interop with Cryptomator's own library is proven in both
  directions and should stay that way.
- **Fail closed.** When in doubt, abort a run rather than delete; distinguish "absent" from "unknown" (see
  [AGENTS.md](AGENTS.md) §2).
- **Keep documents true.** README, SPECS, DESIGN, CONTRIBUTING and AGENTS state behaviour, so a change that alters
  behaviour updates the document that describes it in the same pull request. A slice of [DESIGN.md](DESIGN.md) also
  moves its row in that document's adoption table.
- **Match the surrounding code**: Kotlin official style, `cargo fmt` for Rust, KDoc/`//!` where the why is not obvious, no
  dead code, no dependency without a reason.
- **Keep the supply chain pinned.** GitHub Actions use commit SHAs with the version in a trailing comment; the Gradle
  wrapper's `distributionSha256Sum` moves together with `distributionUrl`. Do not unpin either to fix a build.
- **Toolchain upgrades are migrations, not version bumps.** A major of AGP, Gradle, Ktor, Compose or androidx.lifecycle
  updates the pins, the Dependabot ignores and CI in one reviewed change.

## Commits and pull requests

- Focused commits in the imperative mood: `core: never delete from an incomplete scan`. The body explains why, wrapped at
  100 columns.
- Fill in the pull request template and list the commands you ran. Say what you did not run.
- Keep a pull request to one concern; a fix and an unrelated refactor belong in two.

## Reporting a bug

Include the app version or commit, both sides of the pair (local, WebDAV, SFTP, SMB, filen, MEGA, Proton Drive), whether a
vault is involved, and the relevant excerpt of the transfer log or run history. Turn on the debug log only if you need
it, and redact host names, user names and paths you would rather not publish.
