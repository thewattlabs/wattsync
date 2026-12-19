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
  parked copy or uncompleted remote chunks behind. A parked copy is restored at the start of the next run; the
  previous version is never lost to an interrupted overwrite
- Semantics of the exclusion patterns are `.gitignore`-like but not identical: matching is case-sensitive, there is
  no negation (`!pattern`), and an exclusion protects a path from deletion without pruning it from the remote
- Symlinks are skipped. A transfer whose total size is unknown to the caller is buffered in memory before it is
  written, because the filen metadata has to carry the size and chunk count
- A WebDAV upload is one PUT: a server that requires a known `Content-Length` gets it, but a server that rejects
  streamed request bodies will refuse the transfer
- An SFTP connection carries one transfer at a time; a copy inside one SFTP backend uses a second connection
- The app has no on-device or emulator runtime test yet, and no live filen account is used in CI

## Hardening you can rely on

- Scans are fail-closed: a failed listing aborts a run, unreadable files are never treated as deletions, and a
  listing entry that falls outside a configured subfolder aborts the run instead of quietly disappearing
- A deletion valve stops a run that would remove an entire folder or more than 25% of one side (minimum 5 files);
  the per-pair override is off by default
- WebDAV refuses Basic credentials over plain `http://`, and vault KDF parameters from untrusted masterkey files are
  clamped
- `cargo deny`, `cargo clippy -D warnings`, `cargo fmt --check` and Android lint run in CI
