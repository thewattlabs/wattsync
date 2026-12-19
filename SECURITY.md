# Security policy

wattsync moves and deletes files and handles credentials for remote storage, so security reports are welcome and
will be taken seriously.

## Supported versions

There are no tagged releases yet. Only the `main` branch is supported; fixes land there and are not backported.

## Reporting a vulnerability

Use GitHub's private vulnerability reporting on this repository: **Security** → **Report a vulnerability**.
Do not open a public issue, and do not include working exploits or real credentials in any public channel.

Please include the affected component, the version or commit, the impact you expect, and a minimal reproduction if
you have one. We aim to acknowledge a report within a week and to agree on a disclosure timeline with you before
publishing details. Credit is given in the advisory unless you prefer otherwise.

## In scope

- **`crypto-core/`** — Cryptomator vault format 8 (SIV_GCM) implementation: key derivation, masterkey parsing,
  filename encryption, content encryption, and the JNI/Wasm bindings
- **Credential handling** — Android Keystore usage, passphrase and token storage, and anything that could leak
  secrets into the transfer log, an app backup or a crash report
- **Transports** — TLS validation, WebDAV request parsing, SFTP host-key pinning, and the filen.io API client
- **Sync safety** — cases where a run deletes, truncates, or overwrites data that should have been kept

## Known limitations (not vulnerabilities)

These are documented behaviours rather than unknown defects; report them only if the impact is greater than
described:

- Only Cryptomator `SIV_GCM` vaults are supported; legacy `SIV_CTRMAC` vaults are refused
- Legacy filen auth v1, metadata v1 and file encryption v1/v1.5 are refused
- SFTP and filen overwrites are staged rather than atomic at the protocol level, so an interrupted run can leave a
  parked copy or uncompleted remote chunks behind (it cannot lose the previous version)
- Symlinks are skipped, and whole files are held in memory during transfer
- The app has no on-device or emulator runtime test yet, and no live filen account is used in CI

## Hardening you can rely on

- Scans are fail-closed: a failed listing aborts a run, and unreadable files are never treated as deletions
- A deletion valve stops a run that would remove an entire folder or more than 25% of one side (minimum 5 files);
  the per-pair override is off by default
- WebDAV refuses Basic credentials over plain `http://`, and vault KDF parameters from untrusted masterkey files are
  clamped
- `cargo deny`, `cargo clippy -D warnings`, `cargo fmt --check` and Android lint run in CI
- CodeQL code scanning (`.github/workflows/codeql.yml`) analyzes the Rust and GitHub Actions code on every push,
  pull request and a weekly schedule. Java/Kotlin analysis is paused until
  [CodeQL supports Kotlin 2.5.0](https://github.com/github/codeql/issues/23167)
