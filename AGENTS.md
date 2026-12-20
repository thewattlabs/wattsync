# AGENTS.md

Instructions for coding agents working in this repository. Read this before changing anything; the invariants under
"Data safety" and "Cryptography" are not negotiable and a change that violates them is wrong even if its tests pass.

## What this is

wattsync is a Kotlin Multiplatform + Rust app for two-way sync and one-way backup between local storage, WebDAV,
SFTP and filen.io, with optional Cryptomator vault encryption. Android is the only shipping target; desktop and web
are planned. Licensed AGPL-3.0. Design and phases live in `docs/plan.md`, licensing decisions and
the clean-room rules for third-party reference material in `docs/licensing.md`.

| Path | Contents |
| --- | --- |
| `crypto-core/` | Rust crate: Cryptomator vault format 8 (SIV_GCM), filen v3 derivations, AES-KW, KDFs, JNI and Wasm bindings |
| `core/` | KMP shared module: sync engines, backend SPI, backends, vault layer, transfer log, secrets |
| `androidApp/` | Compose app: pair configuration, scheduled and manual runs |
| `docs/plan.md` | Architecture decisions and delivery phases |

## Build and test

```bash
cargo test --manifest-path crypto-core/Cargo.toml --all-features
cargo fmt --manifest-path crypto-core/Cargo.toml --check
cargo clippy --manifest-path crypto-core/Cargo.toml --all-targets --all-features -- -D warnings
cargo deny --manifest-path crypto-core/Cargo.toml check advisories bans licenses sources

./gradlew :core:jvmTest :androidApp:testDebugUnitTest :androidApp:lintDebug :androidApp:assembleDebug
```

- JDK 21 and `platforms;android-37.1` are required; both Android modules use `compileSdk`/`targetSdk` 37.1.
  Rust needs the four Android targets, `cargo-ndk` and the Android NDK; `assembleDebug` **fails** without them on
  purpose. Never "fix" that by removing `verifyNativeCrypto` or relaxing `-PskipNativeCrypto`.
- `crypto-core` tests need no Android toolchain, so run them first when touching crypto.
- `:core:jvmTest` is the main suite: it starts a real MINA SSHD server, a mock filen server and a mock WebDAV server,
  and runs cryptofs interop in both directions. It is slow; do not replace it with `commonTest` only.
- Run the narrowest relevant test while iterating, then the full set before handing work back.

## Data safety

These rules exist because earlier versions of this code destroyed user data.

- **Scans are fail-closed.** A listing that fails aborts the run. A path that cannot be read is *unknown*, never
  *absent*. Two shapes are forbidden in any backend, helper or engine, because both turn an unknown into an absence:
  `catch { emptyList() }` (or any `catch` that returns an empty collection, `null` or `false`) and
  `?: return emptyList()` (or `?: emptyMap()`) after a lookup that can fail. Let the exception through instead.
- **Distinguish absent from unknown.** Backends signal a missing path with `NotFoundException` from
  `core/src/commonMain/kotlin/wattsync/core/spi/Backend.kt`. Do not return `null`, `false` and "not found"
  interchangeably.
- **The backend contract is tested, not just documented.** `BackendConformance` in `core/src/commonTest` pins the rules
  above, including a denied path (which must throw something other than `NotFoundException`). Every backend is listed in
  `BackendCoverageRegistry`, and `BackendCoverageTest` fails the build when an implementation on the JVM classpath is
  missing from it. A new backend therefore needs a conformance subclass, or a registry entry that says why it has none.
- **Deletions stay guarded.** `DeletionSafety` gates mass deletion: emptying a side of more than one file, or deleting
  more than 25% of a large side (5-file minimum). The per-pair `allowMassDeletion` override defaults to `false`. Any new
  delete path must go through the same guard.
- **Writes are staged, overwrites park the previous version.** Backends write to a temporary/staged name and park the
  existing target (`moveParkingExisting`) until the new version is in place, so an interrupted run cannot lose the
  previous copy.
- **State and log writes are crash-safe.** Replace files atomically, tolerate a truncated final log record, and never
  "repair" by deleting a log or state file the user still needs.

## Cryptography

- `crypto-core` implements published formats: Cryptomator vault format 8 (`SIV_GCM`) and filen v3. Do not invent
  formats, tweak a derivation to make a test pass, or copy constants from memory. Verify against the specification,
  the vectors in `crypto-core/tests/vectors/`, or the interop tests.
- Key material: derive, use, zeroize. No `println!`, `Debug`, log entry, exception message or test fixture may contain
  a real key, passphrase, masterkey or token. Private keys are generated at test runtime; commit no key material,
  even a "dummy" one that looks real.
- KDF parameters that come from an untrusted file stay clamped (`vault/masterkey.rs`). Untrusted lengths are checked
  before allocation (`der.rs`).
- Bindings must agree: a change to the Rust API needs the matching JNI (`jni_bindings.rs`) and Wasm
  (`wasm_bindings.rs`) surface, and JNI must throw with a real message rather than returning a bare null.
- RNG, timing and error handling in crypto code are deliberate; do not simplify them.

## Dependency policy

- Adding a dependency needs a reason the existing stack cannot satisfy. `cargo deny` gates licences, advisories and
  bans — do not silence a finding by editing `deny.toml` allow-lists unless the licence genuinely permits the use.
- Versions are pinned per module. AGP 10+ and Gradle 10+ will require another deliberate migration; those are
  ignored in `.github/dependabot.yml`.
  Future major toolchain upgrades (AGP, Gradle, compileSdk) must be done as their own change with the pins,
  Dependabot ignores and CI in sync.
- Majors of the HTTP/TLS transport (`io.ktor` 4) and the UI stack (`org.jetbrains.compose` 2, `androidx.lifecycle` 3)
  are ignored as well. A minor or patch in those is routine; a major changes transport or layout behaviour and needs
  its own reviewed change, because `SECURITY.md` treats the transport as in scope.
- The root `plugins` block pins the Kotlin Gradle plugin, and AGP's built-in Kotlin compiles `androidApp` with that
  same plugin from the build classpath (AGP's own bundled KGP is only a minimum). A change to the Kotlin pin is a
  Kotlin upgrade for both modules; never add `org.jetbrains.kotlin.android`, which AGP 9 rejects.
- GitHub Actions are pinned to commit SHAs with the readable version in a trailing comment. Dependabot still
  proposes updates; retagging an action under the same version must not silently change what CI runs.
- `gradle-wrapper.properties` pins the distribution with `distributionSha256Sum`. `validateDistributionUrl` only
  checks the URL, so bump the sum together with `distributionUrl` (from
  `https://services.gradle.org/distributions/gradle-<version>-bin.zip.sha256`).
- `Cargo.lock` is committed; keep it updated with the manifest.

## Toolchains

- `core`'s `jvm()` target uses the JDK 21 toolchain and emits Java 17 bytecode for the Android target.
- `androidApp` compiles to Java 17 through `compileOptions` against the JDK the build runs on (CI installs 21). It
  deliberately has no `jvmToolchain`, which AGP's built-in Kotlin would wire into a Java/Kotlin target mismatch.

## Where new code goes

- Platform-neutral logic: `core/src/commonMain`. Code that both JVM and Android need and that depends on
  JVM-only libraries (JSch, ktor-okhttp, `java.io`): `core/src/jvmSharedMain`. Genuinely platform-specific (NIO vs
  SAF, `DavParser`): `jvmMain` / `androidMain`.
- A new storage backend implements `core/src/commonMain/kotlin/wattsync/core/spi/Backend.kt`, adds a config type, a
  UI section in `androidApp` (`AppViewModel`, `MainActivity`, `PairRunner`), credential scoping in `SecretStore`,
  and a JVM test with a local or mock server.
- Tests belong next to their source set: `core/src/jvmTest`, `core/src/commonTest`,
  `core/src/androidHostTest` (enabled by `withHostTest {}` in `core`), `androidApp/src/test`,
  `crypto-core/tests`.

## Style

- Kotlin official style, 4-space indent; `cargo fmt` for Rust. Match the file you are editing.
- No comments unless they explain a non-obvious *why*; no commented-out code, no dead code, no unused parameters left
  "for later".
- Fail with a message a user can act on. Prefer a typed error over a stringly one.
- Do not edit generated output (`*/build/`, `crypto-core/jniLibs/`, lint reports).

## Keep the docs true

The following state behaviour that changes with the code. Update them in the same change:

- `README.md` — safety model and build requirements
- `SECURITY.md` — in-scope areas and the known-limitations list
- `docs/plan.md` — decisions, phases and current status
- `CONTRIBUTING.md` — the checks and conventions CI enforces

## Commits and pull requests

- Commit message: `area: imperative subject` (`core: never delete from an incomplete scan`), one focused change per
  commit, body wrapped at 100 columns explaining the why and the user-visible effect.
- Stage files by path; never commit build output, `local.properties`, keystores or reports.
- Fill in `.github/PULL_REQUEST_TEMPLATE.md` and list the commands you actually ran. Do not claim a check you did not
  run, and do not report work as finished while CI is red or a push failed.
- Never force-push a shared branch, never rewrite history someone else may have based work on, and never bypass git
  hooks (`--no-verify`) or CI checks.
