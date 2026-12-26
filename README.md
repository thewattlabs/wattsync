# wattsync

wattsync keeps a folder in two places — on your device and on a drive you already use — both in step, without sending
anything to a server of ours. It is an Android app for two-way sync and one-way backup between local storage and WebDAV,
SFTP, SMB, filen.io, MEGA and Proton Drive, optionally through an encrypted Cryptomator vault.

There is no wattsync cloud. A sync pair is a private arrangement between you and the storage you already pay for or run.

## What it can do

- **Two-way sync**: changes made on either side are carried to the other. Five conflict policies decide what happens when
  both sides changed the same file — newest wins, source wins, target wins, keep both, or flag it in the log and leave
  both sides untouched.
- **One-way backup**: the source is copied to the target and never modified. You choose whether deletions travel with it,
  stay behind, or are versioned first.
- **Any two endpoints you like** — local device folder, WebDAV, SFTP, SMB, filen.io, MEGA, Proton Drive — in any
  combination.
- **Cryptomator vaults**: point a side at an existing Cryptomator vault, or let wattsync create one, and it syncs the
  decrypted view while storing ciphertext. Vaults created here open in Cryptomator, and Cryptomator's vaults open here.
- **Scheduled runs** through Android's WorkManager, with the constraints Android offers — connected or unmetered network,
  optionally only while charging — plus a "run now" action whenever you want one. A run you started shows what it is
  copying and can be stopped; a scheduled run that fails, or that stops itself, says so in a notification.
- **Pairs you can change your mind about**: edit a pair in place without losing its saved credentials or its sync state,
  pause its schedule without deleting it, and remove it knowing exactly what goes with it.
- **Check before you commit**: test either side of a pair from the editor, and fetch an SFTP server's host key to compare
  with the one your administrator published, instead of being asked to type 64 hexadecimal characters.
- **A check you choose the depth of**: from a pair's `⋯`, verify what the target holds — a listing comparison, the
  digest the provider itself stores, the ends of each file, or every byte — with what each will read stated before it
  starts. A check reads and reports; it never writes or deletes, and the report separates "differs" from "could not be
  read". A scheduled pair can also check itself: `Check integrity` in the editor offers weekly or monthly, runs under
  the pair's own network and charging rules, and sends one notification when it finds a file that will not restore.
  Nothing is sent when the check finds nothing.
- **A record of what happened**: per-run summaries with conflicts and bytes, a transfer log you can filter to one pair
  and open down to the digests, and a debug log you can turn on when something needs diagnosing.

Pairs are configured per pair rather than globally: mode, conflict policy, deletion policy, encryption per side and the
schedule all belong to that pair. Endpoint presets save a configuration you reuse. The app follows the system's light or
dark setting, and Settings → About shows the version and the third-party notices.

## What it will not do

Moving and deleting files is the part of a sync tool that ruins people's days, so several protections are on by default:

- **A failed scan stops the run.** If a folder cannot be listed, wattsync aborts instead of assuming its contents were
  deleted. An unreadable file is unknown, never absent.
- **Mass deletion is opt-in.** A run that would empty one side, or delete a large share of it, stops and tells you.
- **Overwrites keep the old copy until the new one is in place.** Files are written under a temporary name and moved into
  place; providers that cannot replace atomically keep the previous version parked until the new one exists. filen
  deletions go to the trash, not to permanent delete.
- **One run per pair.** A manual run and a scheduled run cannot interleave.
- **Retries never guess.** A request whose answer was lost is repeated only when repeating it is harmless.
- **A vault open elsewhere is not arbitrated.** Reading a vault in two places at once — a laptop and a phone, say — is
  safe, and so is writing different files. Writing the *same* file on both sides at the same moment is last-writer-wins:
  the vault format carries no version to compare, so wattsync re-reads the file just before replacing it and otherwise
  leaves it to the next run, whose conflict policy applies. It does not lock a vault.

## Privacy and credentials

Your credentials are stored in the Android Keystore — a device-bound AES-256 key, StrongBox where the device has it —
scoped per pair and side, and never written to the transfer log, the run history or the debug log. Android backups and
cleartext traffic are disabled for the app. WebDAV refuses to send credentials over plain `http://`; the app only accepts
`https://`. SFTP requires a pinned host key. SMB requires a signed logon unless the pair turns that off on purpose,
because NTLM without signing can be relayed by a host on the path; SMB1 is not implemented at all. There is no analytics
and no crash reporting; every network call the app makes is one a pair asked for.

The optional debug log is off by default. When you turn it on it records file paths, server host names and error
messages — useful, and private to your device unless you share it.

## Requirements

- Android 9 (API 28) or newer.
- For a MEGA pair: a MEGA account. Login uses the account password once, then the session key MEGA's SDK issues, which is
  kept in the Keystore.
- For a Proton Drive pair: a Proton account, with two-factor authentication handled at login.
- For an SMB pair: a share and an account on the server that offers it. The app types the host itself — it does not scan
  the network for shares — and the share is the first part of the location, `/photos/2024` meaning share `photos`, folder
  `2024`.

## Status

Early development. There is no tagged release. Cryptomator vaults and the API clients are tested against published
specifications, provider reference implementations and recorded servers; the SMB backend is measured against an
in-memory share and, in CI, against a loopback Samba server ([SPECS.md](SPECS.md#12-testing-strategy)); the MEGA and Proton Drive adapters have not been
exercised against real accounts, and no live filen account is used in testing. The app's own screens are covered by unit
tests and by one on-device flow that drives the pair editor; everything else on the device — notifications, the
foreground behaviour of a long run, TalkBack — is verified by hand. Treat it accordingly: keep backups, start with a
folder you could afford to lose.

What is known to be missing or limited is listed in [SPECS.md](SPECS.md#13-known-limitations).

## Building it

Building the app is a developer task rather than a user one, and it needs a full native toolchain:

- JDK 21 and the Android SDK with `platforms;android-37.1`
- Rust stable with the Android targets and `cargo-ndk`, plus the Android NDK — the build **fails** without them, because
  an APK without the native crypto library would crash as soon as a vault or filen account is used
- For MEGA: NDK r27b in `MEGA_NDK_ROOT`, a bootstrapped [vcpkg](https://github.com/microsoft/vcpkg) in `VCPKG_ROOT`, and
  CMake 3.28. `scripts/build-mega-sdk.sh` builds the pinned SDK into `androidApp/build/mega`, and the build fails without
  it rather than shipping an app that cannot log in to MEGA

```bash
cargo test --manifest-path crypto-core/Cargo.toml --all-features
./gradlew :core:jvmTest :androidApp:testDebugUnitTest :androidApp:lintDebug :androidApp:assembleDebug
```

[CONTRIBUTING.md](CONTRIBUTING.md) covers the rest: which checks CI enforces, how a change is expected to look, and how to
report a bug.

## Documentation

| Document | For |
| --- | --- |
| [SPECS.md](SPECS.md) | How it is built, what it guarantees, and the security model |
| [DESIGN.md](DESIGN.md) | How the app looks, and the patterns its screens follow |
| [CONTRIBUTING.md](CONTRIBUTING.md) | Building, testing and submitting a change |
| [AGENTS.md](AGENTS.md) | The invariants automated contributors must not break |

## Reporting a security problem

Please report vulnerabilities privately through GitHub's **Security → Report a vulnerability** on this repository, not in
a public issue. [SPECS.md](SPECS.md#14-reporting-a-vulnerability) describes what is in scope and which limitations are
already known.

## License

wattsync is released under the [GNU Affero General Public License v3.0](LICENSE), Copyright (C) 2026 thewattlabs.
Third-party components keep their own licences, collected in [NOTICE](NOTICE); runtime dependencies are permissively
licensed, and CI enforces it.

wattsync is an independent project, not affiliated with, sponsored by or endorsed by Cryptomator, filen, MEGA, Proton or
any other provider named here. Those names are trademarks of their respective owners, and compatibility with a format or
an API says nothing about endorsement.
