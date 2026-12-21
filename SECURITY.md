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
- A filen folder that is shared or public-linked is refused as a sync target: keeping a share's per-recipient item
  list in step needs a rewrite of that list, which wattsync does not do, so writing there would leave the folder
  inconsistent for everyone it is shared with. The check runs once per folder per run
- A filen run holds the account's `drive-write` lock, and refuses the run when another client keeps holding it;
  requests are retried on transport failures and 429/5xx answers, and an upload re-sends only the chunks the server
  did not acknowledge, within the run. There is no upload resume across runs
- Symlinks are skipped, and whole files are held in memory during transfer
- The app has no on-device or emulator runtime test yet, and no live filen account is used in CI
- The optional debug log is off by default and never writes credentials, but it does record file paths,
  server host names and error messages. It stays in the app's private storage unless you use its Share action, and
  it rotates at 4 MB with three kept files
- Proton Drive and BitLocker-protected volumes are not supported: the former has experimental code in the tree that no
  pair can select, BitLocker has no MS-FVE key chain at all. MEGA is selectable through the official SDK but has never
  been run against a real account here, so its logins, transfers and two-factor path are unverified. Folders other
  users share into the account are readable through read-only `in-shares/<owner>/<folder>` mounts and never writable
  (#46). Reporting that a backend does not work is not a vulnerability in itself

## Hardening you can rely on

- Scans are fail-closed: a failed listing aborts a run, and unreadable files are never treated as deletions
- A deletion valve stops a run that would remove an entire folder or more than 25% of one side (minimum 5 files);
  the per-pair override is off by default
- WebDAV refuses Basic credentials over plain `http://`, and vault KDF parameters from untrusted masterkey files are
  clamped
- The Gradle distribution is pinned by SHA-256 in `gradle-wrapper.properties`, and every GitHub Action is pinned to a
  commit SHA, so a retagged action or a redirected distribution cannot change what a build runs
- The HTTP/TLS transport and the UI stack accept patch and minor updates automatically, but their major versions are
  held back in `.github/dependabot.yml` and need a reviewed change, since a major can alter TLS or redirect behaviour
- `androidApp` compiles with the Kotlin version pinned at the root, not with the Kotlin Gradle plugin AGP bundles
- CI verifies the packaged APK contains `com/jcraft/jsch` and `core`'s Android classes alongside all four native
  ABIs, so a dependency that is only on the compile classpath fails the build instead of failing on a user's device
- `cargo deny`, `cargo clippy -D warnings`, `cargo fmt --check` and Android lint run in CI, and lint also analyses the
  sources of the modules the app depends on
