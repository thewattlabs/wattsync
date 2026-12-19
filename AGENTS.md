# AGENTS.md

Instructions for coding agents working in this repository. Read this before changing anything; the invariants under
"Data safety" and "Cryptography" are not negotiable and a change that violates them is wrong even if its tests pass.

## What this is

wattsync is a Kotlin Multiplatform + Rust app for two-way sync and one-way backup between local storage, WebDAV,
SFTP and filen.io, with optional Cryptomator vault encryption. Android is the only shipping target; desktop and web
are planned. Licensed MIT. Design and phases live in `docs/plan.md`.

| Path | Contents |
| --- | --- |
| `crypto-core/` | Rust crate: Cryptomator vault format 8 (SIV_GCM), filen v3 derivations, AES-KW, KDFs, JNI and Wasm bindings |
| `core/` | KMP shared module: sync engines, backend SPI, backends, vault layer, transfer log, secrets, streaming, exclusions |
| `androidApp/` | Compose app: pair configuration, scheduled and manual runs, foreground service |
| `docs/plan.md` | Architecture decisions and delivery phases |

Key files added in PR2: `core/spi/StreamCopy.kt` (streamCopy/hashFile/copyStaged), `core/spi/SubfolderBackend.kt`
(subfolder scoping decorator), `core/spi/StagedWrites.kt` (parked-copy recovery), `core/sync/ExclusionMatcher.kt`
(glob patterns), `core/browse/FolderBrowser.kt` (subfolder picker), `core/spi/StreamAdapters.kt` (JVM/Android
stream wrappers), `androidApp/SyncForegroundService.kt`, `androidApp/SyncNotifications.kt`.

## Build and test

```bash
cargo test --manifest-path crypto-core/Cargo.toml --all-features
cargo fmt --manifest-path crypto-core/Cargo.toml --check
cargo clippy --manifest-path crypto-core/Cargo.toml --all-targets --all-features -- -D warnings
cargo deny --manifest-path crypto-core/Cargo.toml check advisories bans licenses sources

./gradlew :core:jvmTest :androidApp:testDebugUnitTest :androidApp:lintDebug :androidApp:assembleDebug
```

- JDK 21 and `compileSdk 36` are required. Rust needs the four Android targets, `cargo-ndk` and the Android NDK;
  `assembleDebug` **fails** without them on purpose. Never "fix" that by removing `verifyNativeCrypto` or relaxing
  `-PskipNativeCrypto`.
- `crypto-core` tests need no Android toolchain, so run them first when touching crypto.
- `:core:jvmTest` is the main suite: it starts a real MINA SSHD server, a mock filen server and a mock WebDAV server,
  and runs cryptofs interop in both directions. It is slow; do not replace it with `commonTest` only.
- Run the narrowest relevant test while iterating, then the full set before handing work back.

## Data safety

These rules exist because earlier versions of this code destroyed user data.

- **Scans are fail-closed.** A listing that fails aborts the run. A path that cannot be read is *unknown*, never
  *absent*. Never introduce a `catch` that turns an error into an empty collection or an empty listing.
- **Distinguish absent from unknown.** Backends signal a missing path with `NotFoundException` from
  `core/src/commonMain/kotlin/wattsync/core/spi/Backend.kt`. Do not return `null`, `false` and "not found"
  interchangeably.
- **Deletions stay guarded.** `DeletionSafety` gates mass deletion (whole folder, or more than 25% of a side with a
  5-file minimum). The per-pair `allowMassDeletion` override defaults to `false`. Any new delete path must go through
  the same guard.
- **Writes are staged, overwrites park the previous version.** Backends write to a temporary/staged name and park the
  existing target (`moveParkingExisting`) until the new version is in place, so an interrupted run cannot lose the
  previous copy. `recoverStagedWrites` restores a parked copy whose real name is missing before any scan result is
  used; a run must never interpret such a file as deleted.
- **Transfers stream in chunks.** Engines copy files via `streamCopy` (64 KiB chunks, incremental SHA-256), never by
  holding whole files in memory. Backends that cannot stream yet fall back to the buffering default on
  `openInputStream`/`openOutputStream`; new backends should override both for true streaming, and pass the source
  size so an upload can announce its length. A copy inside one backend goes through `Backend.duplicate`: never open
  a read and a write on the same backend instance at once, because SFTP cannot carry two transfers on one
  connection. Encryption streams chunk by chunk too: `vault::file` exposes a header plus per-chunk calls, and filen
  hashes a file with `DataHasher` (JNI handle, Wasm object) so metadata digests never require the whole file.
- **Exclusions are honoured on both sides.** `ExclusionMatcher` filters scan results in both engines; excluded paths
  are never synced, overwritten or deleted. Any new scan path must apply the same filter. Patterns follow
  `.gitignore`: a bare name matches at any depth, a slash anchors to the pair root, matching is case-sensitive.
- **Backups are incremental.** An unchanged file is detected from the recorded size and one streaming read of the
  source before anything is uploaded; do not reintroduce a transfer that is uploaded and then discarded.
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
  (`wasm_bindings.rs`) surface, and JNI must throw with a real message rather than returning a bare null. Stateful
  helpers exist in both surfaces: JNI keeps a handle registry, Wasm a `#[wasm_bindgen]` object.
- RNG, timing and error handling in crypto code are deliberate; do not simplify them.

## Dependency policy

- Adding a dependency needs a reason the existing stack cannot satisfy. `cargo deny` gates licences, advisories and
  bans — do not silence a finding by editing `deny.toml` allow-lists unless the licence genuinely permits the use.
- Versions are pinned per module. Compose >= 1.11, `lifecycle` >= 2.11 and ktor >= 3.6 require AGP 9.1+ and
  `compileSdk 37`; those are held back and ignored in `.github/dependabot.yml`. Bumping them is the AGP 9 + KMP
  Android plugin migration: do it as its own change with the pins, Dependabot ignores and CI in sync.
- `Cargo.lock` is committed; keep it updated with the manifest.

## Where new code goes

- A new `Backend` method needs a default implementation (see `duplicate`, `openInputStream`, `openOutputStream`) so
  existing backends keep compiling, plus an override where the default is wrong for that transport.
- Platform-neutral logic: `core/src/commonMain`. Code that both JVM and Android need and that depends on
  JVM-only libraries (JSch, ktor-okhttp, `java.io`): `core/src/jvmSharedMain`. Genuinely platform-specific (NIO vs
  SAF, `DavParser`): `jvmMain` / `androidMain`.
- A new storage backend implements `core/src/commonMain/kotlin/wattsync/core/spi/Backend.kt`, adds a config type, a
  UI section in `androidApp` (`AppViewModel`, `MainActivity`, `PairRunner`), credential scoping in `SecretStore`,
  and a JVM test with a local or mock server. Override `openInputStream`/`openOutputStream` for streaming; the
  default buffers whole files in memory.
- Tests belong next to their source set: `core/src/jvmTest`, `core/src/commonTest`, `crypto-core/tests`.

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
