# AGENTS.md

Instructions for automated contributors. Read this before changing anything. The invariants in §2 are not negotiable: a
change that violates them is wrong even if its tests pass.

## 1. What this is, and where things live

wattsync is an Android app — Kotlin Multiplatform plus a Rust crypto core — that syncs folders between local storage and
WebDAV, SFTP, SMB, filen.io, MEGA and Proton Drive, optionally through Cryptomator vaults. AGPL-3.0.

| Path | Contents |
| --- | --- |
| `crypto-core/` | Rust: vault format 8, filen v3, Proton crypto, JNI and Wasm bindings |
| `core/` | Kotlin Multiplatform: engines, backend SPI, backends, vault layer, state, log, secrets, HTTP policy |
| `androidApp/` | Compose UI, pair configuration, WorkManager scheduling, Keystore and SAF wiring, MEGA adapter |
| `SPECS.md` | Architecture, guarantees, security model, known limitations |
| `DESIGN.md` | Colour and type tokens, surface and interaction patterns, the screen layouts |

`README.md`, `SPECS.md`, `DESIGN.md`, `CONTRIBUTING.md` and this file are the whole documentation set. If you are
looking for more, it does not exist — ask, or write it in the right one.

## 2. The invariants

1. **Unknown is not absent.** A path that cannot be read or listed is unknown; a path that does not exist is
   `NotFoundException`. Never let a failure become an empty list, a `null` or a `false`: `catch { emptyList() }`,
   `catch { return null }` and `?: emptyList()` after a lookup that can fail are the exact shapes that once deleted user
   data. Let the exception through.
2. **Every deletion passes `DeletionSafety`.** Incomplete scans abort the run, incomplete change pages are refused, a
   backup whose source scans empty never empties the target, and a plan that empties a side or takes most of one needs the
   pair's explicit opt-in. A new delete path that bypasses the valve is a defect.
3. **Writes are staged, overwrites keep the old copy.** Write under a temporary name and move; park the existing target
   until the new version is in place. Never delete the previous version before the replacement exists.
4. **Crypto implements published formats, and key material stays where it is.** No invented formats, no constants from
   memory, no tweak to make a test pass; verify against the specification or a vector in `crypto-core/tests/vectors/`.
   No key, passphrase, masterkey or token in code, logs, exception messages, fixtures or commit history. Bindings move
   together: a Rust API change needs its JNI and Wasm surface.
5. **Contracts are enforced by tests, not documents.** `BackendConformance` pins the backend SPI; `BackendCoverageRegistry`
   must list every backend, with a reason when it has no conformance run. A new backend without either is incomplete.
6. **One run per pair.** Anything that touches a pair's state, log or temporary paths runs inside `PairRunLock`.
7. **A verify pass reads and reports.** `VerifyEngine` never writes, moves or deletes, at any depth. A repair — putting
   a mismatched file back — is a separate change that reuses `writeReplacing`/`moveParkingExisting`, and adding a write
   to the check itself is a defect.

## 3. Documentation is part of the change

The documents state behaviour, and behaviour changes with the code. A document that describes something the code no
longer does is a defect, not a chore for later:

| Change | Update |
| --- | --- |
| What a user can do, or what the app requires | `README.md` |
| Architecture, contracts, security properties, limitations | `SPECS.md` |
| Build, test, review or submission process | `CONTRIBUTING.md` |
| How a screen looks, what a token is, which pattern a surface follows | `DESIGN.md` |
| An invariant, a boundary or a rule agents must follow | this file |

Two consequences worth spelling out. **Do not write a reference to a document that does not exist** — comments and KDoc
name files in this repository, and a dangling reference is a lie the reader cannot check. And **when you move or delete a
document, fix every reference to it in the same change** (code comments, workflow comments, templates, `dependabot.yml`).

## 4. How to work

```bash
cargo test --manifest-path crypto-core/Cargo.toml --all-features
cargo fmt --manifest-path crypto-core/Cargo.toml --check
cargo clippy --manifest-path crypto-core/Cargo.toml --all-targets --all-features -- -D warnings
cargo deny --manifest-path crypto-core/Cargo.toml check advisories bans licenses sources
./gradlew :core:jvmTest :androidApp:testDebugUnitTest :androidApp:lintDebug :androidApp:assembleDebug
```

- Run the narrowest relevant test while iterating, then the full set before handing work back. Do not claim a check you
  did not run, and do not describe work as finished while CI is red.
- `crypto-core` needs no Android toolchain; `assembleDebug` needs the NDK, `cargo-ndk` and the MEGA SDK toolchain and
  **fails without them on purpose**. Never relax `verifyNativeCrypto`/`verifyMegaSdk` or `-PskipNativeCrypto` to get a
  green build.
- `:core:jvmTest` is the main suite and starts real servers (MINA SSHD, mock WebDAV, encrypted in-memory filen, recorded
  Proton). Do not replace it with `commonTest` only.
- JDK 21 and `platforms;android-37.1` are the toolchain; `compileSdk` 37.1, `targetSdk` 37, `minSdk` 28.

## 5. Where new code goes

- Platform-neutral logic: `core/src/commonMain`. Code both JVM and Android need that depends on JVM-only libraries
  (JSch, smbj, ktor-okhttp, `java.io`): `core/src/jvmSharedMain`. Genuinely platform-specific (NIO vs SAF, XML parser,
  Keystore): `jvmMain` / `androidMain`.
- A new backend: implement `spi/Backend.kt`, keep the SPI invariants, add a config type, a UI section
  (`AppViewModel`, `PairRunner`), credential scoping in `SecretStore`, a conformance subclass plus a registry entry, and a
  JVM test against a local or mock server. `SPECS.md` §3 is the contract you must satisfy.
- Tests live next to their source set: `core/src/jvmTest`, `core/src/commonTest`, `core/src/androidHostTest`,
  `androidApp/src/test`, `crypto-core/tests`.

## 6. Style

- Kotlin official style, 4-space indent; `cargo fmt` for Rust. Match the file you are editing.
- Document with KDoc/`//!`. A comment earns its place by explaining a *why* the code cannot show — no narration of what
  the next line does, no commented-out code, no dead parameters kept "for later".
- Fail with a message a user can act on, and prefer a typed error over a stringly one.
- Do not edit generated output (`*/build/`, `crypto-core/jniLibs/`, `target/`, lint reports).
- Add a dependency only when the existing stack cannot do the job, and never silence a `cargo deny` finding by widening an
  allow-list. Majors of AGP, Gradle, Ktor, Compose, androidx.lifecycle and `cryptofs` need their own reviewed migration
  with the pins, Dependabot ignores and CI updated together.

## 7. Commits and pull requests

- Commit subject: `area: imperative summary` (`core: never delete from an incomplete scan`); body wrapped at 100 columns
  explaining the why and the user-visible effect. One focused change per commit.
- Stage files by path. Never commit build output, `local.properties`, keystores, reports or anything under
  `crypto-core/target/`.
- Fill in `.github/PULL_REQUEST_TEMPLATE.md`, and list the commands you actually ran.
- Never force-push a shared branch, never rewrite history someone else may have based work on, and never bypass hooks or
  CI checks.
