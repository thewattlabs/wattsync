# wattsync — technical and security specification

This document describes how wattsync is built, why it is built that way, and what it guarantees. It is written for
someone reviewing the code, auditing the security posture or adding a backend. For what the app does for a user, read
[README.md](README.md); for how to contribute, read [CONTRIBUTING.md](CONTRIBUTING.md).

Everything here is a claim about the code in this repository. When a claim stops being true, it is a defect — fix the
document in the same change that fixes the code.

## 1. Product scope

wattsync synchronises folders between two storage endpoints. A **pair** names two endpoints and the rules that govern
that pair; the app runs pairs manually or on a schedule.

- **Modes**: two-way sync, and one-way backup.
- **Per-pair policy**: conflict policy (`NEWEST_WINS`, `SOURCE_WINS`, `TARGET_WINS`, `KEEP_BOTH`, `MANUAL`), deletion
  policy (`PROPAGATE`, `KEEP_ON_TARGET`, `VERSIONED`), encryption per side (plain, or a Cryptomator vault), passphrase
  handling (`CACHED_IN_SECRET_STORE`, `PROMPT_BEFORE_RUN`), an optional schedule, and an opt-in for mass deletion.
- **Shipping target**: Android. The shared module already compiles for the JVM, and desktop and web shells are not
  built.

## 2. Module layout

| Path | Language | Contents |
| --- | --- | --- |
| `crypto-core/` | Rust | Cryptomator vault format 8, filen v3, Proton key hierarchy / SRP / block and manifest crypto, JNI and Wasm bindings |
| `core/` | Kotlin Multiplatform | Sync engines, backend SPI, backends, vault layer, state, transfer log, secrets, HTTP policy |
| `androidApp/` | Kotlin, Compose | UI, pair configuration, scheduling, Keystore wiring, SAF access, MEGA adapter |
| `scripts/` | shell | `build-mega-sdk.sh`, which builds the pinned MEGA SDK for Android |

`core` source sets, and what belongs in each:

| Source set | Contents |
| --- | --- |
| `commonMain` | Everything platform-neutral: engines, SPI, HTTP-speaking backends (WebDAV, filen, MEGA, Proton), the SMB adapter, vault, paths, state, log, policy |
| `jvmSharedMain` | Code both JVM and Android need that depends on JVM-only libraries: SFTP (JSch), SMB (smbj), file-backed state and log, atomic file replace, pair lock, JNI bridges |
| `jvmMain` | JVM-only: `NioLocalBackend`, StAX DAV parser |
| `androidMain` | Android-only: `SafLocalBackend`, XmlPullParser DAV parser, Keystore secret store |
| `commonTest`, `jvmTest` | The contract suite and the integration suite (see §12) |

## 3. Backend SPI

`wattsync.core.spi.Backend` is a path-addressed view of one storage side. Paths are relative to the backend's root,
`/`-separated, never leading `/`.

| Operation | Contract |
| --- | --- |
| `list(path)` | **Recursive**: every descendant, directories included. Throws when the path does not exist or cannot be read. |
| `metadata(path)` | Size, modification time, etag, directory flag. `NotFoundException` when absent. |
| `read` / `write` | Whole-file byte arrays, with the replacement rule below. |
| `delete(path, recursive)` | Deleting an absent path is a no-op; deleting a non-empty directory with `recursive = false` throws. |
| `move`, `createDirectory` | Idempotent enough for the engines' retry and staging logic. |
| `changeFeed` | Optional. `null` means "scan"; a non-null feed must name a cursor and pages. |

Three invariants are load-bearing and are enforced by tests, not documentation:

1. **Absent and unknown are different answers.** A missing path is `NotFoundException`. A path that exists but cannot be
   read throws something else. Anything that turns an unknown into an absence (`catch { emptyList() }`, `?: emptyList()`,
   a `null` treated as "gone") is forbidden — it is the shape that once deleted user data.
2. **`write` replaces.** Writing over an existing file leaves one file with the new content — never a duplicate, never a
   parked leftover. A backend that appends a second entry makes every later scan see two files at one path.
3. **Remote roots are confinement boundaries.** A pair's configured root is the only place the engines may read or
   delete; each backend enforces it.

Helper extensions in the same file implement the two composite operations every backend needs, so that no backend
invents its own version: `writeReplacing` (staged write, then move, with cleanup on failure) and `moveParkingExisting`
(park the previous target, move the new file in, delete the parked copy only after the move succeeded — restoring it if
the move fails).

### Streams, and what one is on each backend

`Backend.streaming` is optional, like `changeFeed`: `null` means the engines read and write whole files instead, and every
backend that declares it is held to three promises the conformance suite checks — an absent path fails `openSource` at
open, an aborted sink leaves nothing, and an `abort` after a successful `close` leaves the file alone.

"Streams" is not one mechanism. What a buffer actually costs differs per backend, and these are the shapes the app ships:

| Backend | `openSource` | `openSink` | Cost a caller must expect |
| --- | --- | --- | --- |
| Local (NIO), SAF | a file handle per buffer | a file handle, truncating | none; the buffer is the only memory |
| WebDAV | a `GET` body channel | a `ByteChannel`-fed `PUT` | one request, not retried at the HTTP level |
| SFTP | JSch's `get` stream, each read one request under the session mutex | a local scratch file, uploaded and renamed on `close` | free local scratch space the size of the file; one request at a time on one channel |
| SMB | one open handle, read at an offset | one open handle, written at an offset, looping over partial writes | every request serialised under the share's mutex |
| filen | one 1 MiB chunk fetched, decrypted, served | one 1 MiB chunk encrypted and sent as it fills | the drive-write lease is held for the sink's lifetime |
| Proton Drive | one 4 MiB block fetched, hash-verified, decrypted | one 4 MiB block encrypted, signed and sent | a refused block fails the file, not the run |
| MEGA | the SDK **downloads the whole file** before the first byte is served | a temporary file that is uploaded on `close` | free temporary space the size of the file; progress arrives at open, not per buffer |
| Vault side | 32 KiB ciphertext chunks decrypted as asked | 32 KiB plaintext chunks sealed as they fill | one chunk's plaintext and ciphertext on the heap |

### Coverage registry

`BackendCoverageRegistry` (in `commonMain`) lists every backend and what measures it. `BackendCoverageTest` reflects
over the JVM classpath and `AndroidBackendCoverageTest` over the app's classpath, so a new backend cannot be added
without either a conformance subclass or a written reason. Exactly one entry is an `OTHER_PLATFORM` gap:
`SafLocalBackend`, which no JVM test can load.

### Change feeds

`ChangeFeed` returns a page of `Change`s (`Created`, `Updated`, `Deleted`, `Moved` with both ends) plus a cursor and a
`complete` flag. `complete = false` means "this page is a window"; `DeletionSafety.requireCompleteChangeCoverage`
refuses to act on deletions from such a page, and a run degrades to a full scan. The engines persist one cursor per
pair and per side and fall back to the scan when a cursor is refused.

| Backend | Feed |
| --- | --- |
| Proton Drive | Drive's event log per volume; a refused cursor forces a scan |
| WebDAV | `sync-collection` (RFC 6578) where advertised, otherwise conditional `PROPFIND` against recorded collection etags |
| MEGA | Account sequence number `sc`: unchanged means nothing changed; moved means "scan once" |
| Local, SFTP, SMB, filen, vault | None, with the reason recorded in the registry |

A cursor is opaque to the engines: it may be a token, a version or an encoded snapshot of the previous tree, and the
backend decides.

### Content witnesses and range reads

Two optional capabilities make a check possible without reading a file back. `Backend.contentWitness` answers what the
service says a stored file's content is: filen declares the BLAKE3 (or SHA-512) it keeps in the file's own metadata, and
WebDAV declares its `getetag` as a token. A witness that is derived from the bytes (`contentDerived = true`) can be
compared with a recorded digest; a token that is not — WebDAV's `getetag`, which some servers answer as an
inode-mtime-size stamp — is recorded and compared with itself, because "this token moved" is a finding and "this token
is a digest" is not something the app may assume.

| Backend | Witness | From the bytes |
| --- | --- | --- |
| filen | BLAKE3 or SHA-512 from the file's metadata | yes |
| MEGA | Account `fingerprint` (CRC64) asked of the gateway, never of a downloaded file | yes, as a checksum |
| Proton Drive | The active revision's block hashes, joined in block order | yes |
| WebDAV | `getetag` as an opaque token | no |
| SMB, SFTP | None: neither protocol exposes a digest, so a check there reads bytes | — |
| Vault side | None: the only digest available is over ciphertext | — |

A witness costs a pass over the bytes only when this app can recompute it: filen's BLAKE3 and its SHA-512 are computed
while the file is read for the digest it already needs, and a token (`getetag`), a checksum the app does not implement
(MEGA's CRC64) or a provider's signed manifest (Proton Drive) is stored as the provider's own answer and never recomputed.
So the backends whose witness is not a digest pay nothing for having one.

`Backend.readRange` answers `length` bytes from an offset, or `null` when the protocol has no such concept — WebDAV with
a `Range` header, SFTP with a read at an offset, and SMB with an SMB2 read at an offset on an open handle. `null`, a
short answer and a refusal are three different things: `null` means "this provider cannot", a short answer is the truth
about a file that ended, and a refusal is a failure of the check. Both capabilities default to "this backend declines",
and `BackendCoverageRegistry` records every backend's witness or the reason it has none.

## 4. Engines

**`BackupEngine`** (one-way). Hashes the source, compares against the transfer log, uploads what differs. Deletion
follows the pair's policy: `PROPAGATE` deletes on the target, `KEEP_ON_TARGET` never deletes, `VERSIONED` copies the
previous target into `.wattsync-versions/` before replacing it.

What every engine transfers through is `Transfer.kt`: `digestOf` hashes a file into an incremental sink and keeps the
head and tail slices in a ring, and `copyInto` pipes the source into the staged target through `STREAM_BUFFER_BYTES`
(64 KiB) buffers while feeding the same digest. A backend that declines `Backend.streaming` is read and written whole
through the fallback, so correctness never depends on the transport — only the ceiling does. A backup is two passes over
that path: the digest pass decides, and only a file whose digest or size differs from the last successful upload is
copied, which costs one extra read of the files that changed (the modification-time pre-filter that removes even that is
#245). Nothing stages through a scratch file the size of the file: the target's staging path *is* the scratch. The
ceiling is a test rather than a sentence — `:core:heapCeilingTest` copies and fully checks 2 GiB in a 256 MiB heap, and
keeps a versioned copy of a target larger than the heap under `VERSIONED`, which is the last path that used to read a file
whole.

**`TwoWaySyncEngine`** (state-based). Keeps a per-path baseline of size, modification time and hash
(`SyncStateStore`), computes each side's change set (created / modified / deleted / unchanged), and applies the pair's
conflict and deletion policies. Delete propagation only happens against a baseline, never on a first run. A move within
the root is a rename; a move out of it is a deletion for that pair.

**`VerifyEngine`** (read-only). Compares a side against the digest manifest at one of four depths, and never writes,
moves or deletes at any of them (`AGENTS.md` §2.7). `STRUCTURE` compares the listing's size and modification time;
`WITNESS` compares the digest the provider itself declares with the one recorded, which costs no content bytes; `SAMPLE`
reads the first and last 4 KiB and compares them with the head and tail digests recorded from the bytes a run wrote;
`FULL` reads every byte and hashes it, which is the only depth that proves a target can be restored, and a check compares
the whole file: the size the listing reports is compared with the record before any chunk is read, and a listing that
reports no size is settled by asking for one byte past the record's own end, so a file that grew cannot match on the
prefix a record happens to name. A budget stops a
`FULL` pass, between files and — when one file is larger than the whole budget — inside one, and a cursor carries where
it stopped: the path, and the offset reached when it was a file's middle. A whole-file digest has no half to continue
from, so a pass also records a digest per 4 MiB chunk beside it (`DigestRecord.chunkBytes`, `chunkSha256`, collected
while the bytes are written or first checked). That is what makes the offset a boundary a pass can resume at: a stop is
taken *between* chunks, never inside one, and the next pass reads the chunks after the boundary and nothing before it,
each of which was proven when it was written — one extra read of the one file that was interrupted no longer happens.
The bytes a stopped pass did not finish are still never counted as covered, and the log says which chunks the resumed
pass read. A record with no chunk digests, or a backend that declines `readRange`, has no boundary to resume at: that
pass reads the file whole, finishes it regardless of the budget, and says in the log that it restarted, and the summary
states how many files each way (`describe()` ends "N compared chunk by chunk, M whole"). The extra hashing is measured
rather than asserted — `ChunkDigestsCostTest` copies 64 MiB through the same buffers with and without chunk digests and
found 36 ms against 69 ms, **1.9×**, which is one more pass over SHA-256 and no extra read, no buffer held, and the
chunk hasher finished and replaced at each boundary. Every outcome is reported separately — matched,
size-changed, time-changed, missing, unrecorded, mismatched, unknown — because a file that could not be read is not a
file that is absent, and a file the manifest never saw is not a file that matched.

**`DeletionSafety`** holds the valves every delete path must pass through:

- an incomplete scan aborts the run (`requireCompleteScan`);
- an incomplete or out-of-root change page is refused (`requireCompleteChangeCoverage`);
- a backup whose source scans empty never empties the target (`requireNonEmptyBackupSource`);
- a plan that empties a side, or deletes more than 25% of a large one (5-file minimum), needs the per-pair opt-in;
  emptying a side needs it at any count.

**`PairRunLock`** serialises runs per pair with a file lock, so the manual action and the scheduled worker cannot share
state, log or temporary paths concurrently. **`PairHistory.clear`** refuses to clear history while a run holds the lock.

**Paths.** `Paths` normalises and validates; `SyncPaths` owns the reserved names — the `.wattsync-tmp-` marker as both
prefix and suffix, `.wattsync-staged`, `.wattsync-parked` and `.wattsync-versions/` — and `isSystemPath` keeps an orphaned
scratch file from being synced as a user file.

## 5. Durable state

| State | Where | Guarantee |
| --- | --- | --- |
| Transfer log | `FileTransferLogStore`, JSON lines per pair | Append is flushed and fsynced; a truncated final record is tolerated; the log is compacted rather than grown forever |
| Run history | `FileRunRecordStore` | Same append discipline |
| Sync baseline | `FileSyncStateStore` | Replaced with an atomic move, never delete-then-rename |
| Change cursors | `FileChangeCursorStore` | Atomic replace |
| Backend presets | `FileBackendPresetStore` | Atomic replace |
| Digest manifest | `FileDigestManifestStore` | Atomic replace; one record per path and side, holding the digest a run wrote, so a check has an expectation that survives log compaction and *Clear history* |
| Debug log | `FileDebugLog` | Off by default; rotated at 4 MB with three kept files; never contains credentials |

`AtomicFile` (in `jvmSharedMain`) is the one implementation of "write a file without leaving a half-written one", used
by all of the above. Nothing "repairs" state by deleting a file the user still needs.

## 6. Cryptomator vaults

Implemented in `crypto-core`, following the published Cryptomator vault format 8 (`SIV_GCM`).

- **Masterkey**: JWE with the KEK derived from the passphrase (scrypt or Argon2id), keys wrapped with AES-KW, with a
  version MAC. KDF parameters from an untrusted file are clamped (`vault/masterkey.rs`): scrypt cost in range, block
  size bounded, total memory bounded.
- **Names**: RFC 5297 AES-SIV, deterministic, with the directory id as associated data; directory ids are
  `base32(sha1(siv))`; `dir.c9r`, `name.c9s`, `contents.c9r` node types; long names shortened per the format.
- **Content**: 68-byte header plus chunked AES-256-GCM, 32 KiB chunks, AAD binding the chunk number and header nonce.
  `crypto-core` exposes the format at that granularity — a header, then a chunk at a time — so `VaultBackend` streams a
  pair over a vault without holding a file: a read opens the decryptor from the header and serves one decrypted chunk at
  a time, and a write seals each chunk as its buffer fills and emits the header first, so a file the streamed path wrote
  is one `cryptofs` reads and a `cryptofs` file is one the streamed path reads. The one-shot functions remain and are the
  oracle: `crypto-core`'s tests assert a streamed write equals them byte for byte under the same nonces, at an empty
  file, exactly one chunk, and three chunks plus seventeen bytes. A chunk that is out of order or lost bytes fails its
  tag rather than reassembling into a shorter file, which is the format's own property and now the stream's.
  Content keys are random per file, so incremental logic compares plaintext hashes: the transfer log records the
  plaintext digest only, and every engine leaves the ciphertext-digest column `null`. A ciphertext digest would change
  on every re-upload of identical content and would say nothing about what a restore reads back, and comparing it
  across a vault and a plaintext side is not a comparison at all.
- **Vault config**: JWT signed with HS256 over the raw 64-byte vault key.
- **Refusals**: a format version this build does not implement is refused rather than guessed at; legacy `SIV_CTRMAC`
  vaults are refused.
- **Creation safety**: `VaultManager.create` refuses when a masterkey, a `d/` directory holding ciphertext, or a masterkey
  already exists, and it orders its writes so that being killed part-way cannot leave a vault the app can neither open
  nor create. Everything is written under a staging name first; `vault.cryptomator` is promoted next, and the masterkey
  **last**, because its presence is what `resolve` reads as "a vault is here". A `vault.cryptomator` with no masterkey
  cannot be opened by anyone — its JWT is signed with a key nobody holds — so the next create replaces it. A create
  killed after the masterkey is promoted leaves only the root directory unwritten, and the next run writes it.
- **Repair**: an unfinished create is completed on a run's write path, never on a browse. `VaultBackend` marks a
  directory whose `dir.c9r` exists but whose `d/` directory does not as a `VaultContentDirectoryMissingException` naming
  the directory: it is reported rather than listed as empty, because a directory that cannot be read is unknown.
- **Concurrency**: two clients may hold one vault. The format tolerates it because there is no shared index to disagree
  about — a directory is a storage directory of one object per child, and a name encrypts to the same bytes for everyone
  holding the key — so concurrent reads are always safe and concurrent writes to different files are safe. Creating a
  directory is two writes, so a client writes `dir.c9r` only when none exists and then reads back whatever won, adopting
  the winner's id rather than writing its children into a directory nothing points at.
- **The key**: `Vault` holds the raw key, hands it to no one, and wipes it when the backend is closed. `VaultCrypto` is
  stateless — every call takes the key — so there is no session to leak and no lock state to get stuck in.
- **Interop**: JVM tests cross-check both directions against `org.cryptomator:cryptofs` — vaults created by Cryptomator
  unlock and read in wattsync, and the reverse, including shortened names and multi-chunk files.

`VaultBackend` is a decorator: it presents a decrypted view of any backend and is where encryption lives, so the engines
never know whether a side is encrypted.

## 7. Provider-specific properties

**WebDAV.** PROPFIND/MKCOL/PUT/GET/DELETE/MOVE over Ktor; XML parsed by an expect/actual `DavParser` with DTDs and
external entities disabled (StAX on JVM, XmlPullParser on Android) because the default JVM configuration made XXE
reproducible. Response bodies are parsed only for successful statuses. Basic credentials are refused over plain
`http://` unless `allowInsecureConnection` is set explicitly, and the app's UI only accepts `https://`. `MOVE` is the
one method whose repeat is gated (§9): it is retried after a status the server answered and after a failure that
provably happened before the request left the machine — a refused or unresolvable connection, a connect timeout, a
failed TLS handshake — while a lost answer is reported as `WebDavOutcomeUnknown` instead of being re-run into a "not
found" for a rename that succeeded. `DELETE` and `MKCOL` keep the blanket retry: a repeated `DELETE` answers the `404`
that is already a no-op and a repeated `MKCOL` the `405` that is already tolerated.

**SFTP.** JSch, password or PEM key, with a **mandatory** pinned SHA-256 host-key fingerprint (64 hex characters over the
SSH wire encoding) verified before authentication; configured-root confinement; symlinks not followed. A write stages
into a sibling `<name>.wattsync-tmp-<random>` and renames into place; a rename over an existing target parks the old
version first, because SFTP version 3 has no portable overwriting rename. `SftpConfig.callTimeoutMillis` is enforced by
disconnecting the session from a watchdog, because JSch answers a timed-out read with a keep-alive and would otherwise
wait forever on a wedged server. Reads stream through the channel's own `get`, each buffer one request taken under the
session's mutex; a failed read is reported rather than repeated, since an open stream has an offset a replay cannot be
told from. Writes stream into a scratch file in the JVM's temporary directory and upload it as one `put` at close,
because JSch's transfer is pull-based — memory stays at the buffer size and the staged rename is unchanged.

**SMB.** smbj 0.15.0 (Apache-2.0, SMB 2.0.2 – 3.1.1, no native code; SMB1 is not in its dialect set, so the protocol
cannot fall back to it). The share is the first segment of the pair's location, `/photos/2024` meaning share `photos`,
confined folder `2024`, and the adapter confines every path to it. Credentials are NTLM password, optionally with a
workgroup or domain; no Kerberos, no guest or anonymous logon, no DFS referrals, no share discovery. Two per-pair switches
carry the security decision: a signed logon, **on by default** because NTLM without signing is relayable by a host on the
path, and SMB3 encryption, which requires signing. A pair that turns signing off is confined to SMB 2.0.2 and 2.1,
because SMB3 has no unsigned mode — smbj refuses that configuration outright. `bcprov-jdk18on` is registered explicitly:
NTLM needs MD4, which Android's platform crypto does not expose. Writes are staged and the previous version parked, since
an SMB2 create-with-overwrite truncates in place; the parked copy is put back before anything else when a crash left
"target absent, parked present". `SmbConfig` carries SFTP's three timeouts, and `SmbjGateway` enforces the call deadline by
closing the connection — smbj blocks the calling thread, so nothing else would wake it. Names an SMB server cannot store
(reserved characters, a trailing dot or space, the Windows device names, an over-long component) are refused before the
request. Statuses are mapped once, in the transport: absent is `NotFoundException`, a sharing violation, access denial, a
delete pending or a non-empty folder are reported with what a person can do about them, and a lost session is transport.
Streams are one open handle per file, read and written at an offset, each buffer one request under the share's mutex, so
a streamed copy costs one open rather than one per buffer; a sink writes the path it is given and `abort` closes the
handle and removes what was written.

**filen.io.** Native v3 API: auth v2 (PBKDF2-HMAC-SHA512) and v3 (Argon2id), master-key history, v3 DEK and RSA-derived
HMAC name hashes, metadata v2/v3 and data v2/v3, 1 MiB chunks, trash-based deletion, and every mutation under the
account's `/v3/user/lock` `drive-write` lease. A write over an existing file uploads the new version under a fresh id and
only then trashes the previous one. A folder that is shared or public-linked is refused, because filen keeps a share's
per-recipient item list as a separate encrypted copy this app does not rewrite. Legacy auth v1, metadata v1 and file
encryption v1/v1.5 are refused. filen crypto is verified against vectors that the official Go SDK reproduces. A streamed
read is one 1 MiB chunk at a time — fetched, decrypted and served, never the file — and a streamed write encrypts and
uploads each 1 MiB as it arrives, computing the plaintext SHA-512 and BLAKE3 the file's metadata publishes as the bytes
pass. The `drive-write` lease is held for the sink's lifetime rather than the call's, because a streamed upload is one
long write to every other client of the account. `/upload/done` is what creates the item, so a stream that fails partway
leaves no file in the tree and the chunks already accepted unreferenced on the server — the next run uploads the file
again from its first chunk, and nothing is parked or repaired.

**MEGA.** The official BSD-2-Clause C++ SDK, pinned and built by `scripts/build-mega-sdk.sh` into
`androidApp/build/mega`, driven through `MegaApiJava`. Its download and upload both go through a temporary file rather
than a socket, and that is what its streaming is: a disk passthrough. A read runs the transfer into a staged file and
serves the bytes from it a buffer at a time; a write fills a staged file as the caller's buffers arrive and closing it is
what uploads, so an abandoned write deletes the staging and puts nothing in the account. The heap holds one buffer
instead of the file; what a streamed MEGA transfer needs is free temporary space the size of the file, which is the
trade `BackendCoverageRegistry` names. `MegaBackend` is written against the small `MegaGateway` node
interface, so path rules are measured in conformance without the SDK. Login uses the account password once and then the
session key the SDK dumps, which is stored in Keystore. Folders other accounts share in are reachable read-only through
`in-shares/<owner>/<folder>` and are never written. The change feed compares the account sequence number `sc`, which the
SDK delivers in the response to its node fetch — so the feed saves the tree walk, not the fetch.

**Proton Drive.** SRP login (server proof verified before a session is accepted, auth versions below 3 refused), the key
hierarchy held inside the Rust crate and addressed by opaque handles, revision manifests verified against the uploader's
address key before a block is fetched, and each block checked against its declared digest before decryption. Session
tokens live in the `SecretStore` under the pair's own key, and the session type is a class rather than a data class so
they cannot reach a log line. The build presents an honest identity
(`x-pm-appversion` from `versionName` and the commit), because Proton requires it. A check asks for the active
revision's block hashes through `ProtonDriveGateway.contentDigest`, which resolves the link and its revision and reads
the manifest the download path already verifies — so the witness is the same value a restore would check, and no block
is fetched to produce it. Streams are Proton's own 4 MiB blocks: a read verifies the manifest at open and then fetches,
checks against the declared digest and decrypts one block at a time, and a write encrypts and uploads each block as it
fills, asking for that block's place when it has one to send — so a whole-file write asks once for every block and a
streamed one asks per block, which is the difference the conformance suite measures. The manifest digests, the plaintext
SHA-1 and the size the attributes seal are computed from the bytes as they pass, and the node key a draft opens is
released when it commits or is abandoned. Every place request carries the block's armored signature and its verifier
token: the API marks both deprecated, and sending them costs nothing here because both keys are already open, so a
service that checks them and one that ignores them see the same write. A write that fails or is abandoned deletes its
draft revision — and for a file it created, the node with it — so nothing is listed and the blocks it had already
uploaded are ones the next run simply uploads again.

Which generation of the API each call speaks is not a matter of taste: everything that writes (file and folder creation,
a draft revision, its block places, its commit, a move, the trash and the draft deletes), every revision read and
everything that walks the tree is on `/drive/v2/volumes/{volumeID}/…`, which is the family the reference client
`ProtonDriveApps/sdk` calls for those. A walk there is two calls, because the newer children endpoint answers **ids** and
nothing else: `GET …/folders/{linkID}/children` pages by anchor — the last id of the page, so a folder that changes mid
walk cannot make a node arrive twice or be skipped by a shift in numbering — and `POST …/links` answers the bodies of a
batch of those ids in one request. A link's body arrives in three parts there rather than one, and `ProtonLinkDetailsDto`
is the single place they are joined back into the shape the rest of this client works with.

The event log is the same trade twice. A page is `GET /drive/v2/volumes/{volumeID}/events/{eventID}`, the "light" log:
an event names the link it touched and says whether that link is shared or trashed, and carries nothing about the node
itself — no name, no size, no kind. So a page is read as two calls, one for the events and one for the bodies of every
link they name, and a change is placed against the body the service answers *now*: a metadata event whose body agrees
with the path the index remembers is a size or a timestamp moving, and one whose body names another path is a move
(a rename and a move between folders arrive as the same event). An event whose body the service will not answer — a node
deleted between the page and the fetch — makes the page a window rather than a statement, exactly as an unplaceable
event did before.

Two calls stay on the older paths, each for a reason written down rather than for want of time: the share body
(`/drive/shares/{shareID}`) and the newest-cursor call (`/drive/volumes/{volumeID}/events/latest`), because the
reference client still asks for both that way — the cursor alone is a cheaper question than a page, which is why the
client asks it that way even with the newer page beside it. A block's own bytes come from the storage host's URL and
never touch this API at all.

## 8. Secrets

`SecretStore` is an SPI with two implementations: `InMemorySecretStore` (tests, and the web shell to
come) and `AndroidKeystoreSecretStore`.

- A single AES-256-GCM key lives in the Android Keystore, **StrongBox when the device has it, TEE otherwise**. It is
  device-bound, not exportable, excluded from backups and — deliberately — **not bound to user authentication**, because
  scheduled runs must work unattended. Each entry is `iv || ciphertext`, base64, in private `SharedPreferences`.
- An entry that no longer decrypts is dropped rather than reused, so a restored or migrated install cannot resurrect a
  credential that belongs to another key.
- Entries are scoped per **pair, side and kind**: `PASSWORD`, `SESSION`, `PRIVATE_KEY`, `PRIVATE_KEY_PASSPHRASE`, plus
  vault passphrases. Two pairs pointing at the same host do not share a credential.
- Credentials never enter the transfer log, the run records or the debug log. filen 2FA codes are accepted for a manual
  run and never stored.

Android hardening that goes with it: `android:allowBackup="false"`, `dataExtractionRules`, `usesCleartextTraffic="false"`,
and a non-exported `FileProvider` for sharing the debug log.

## 9. Network policy

`wattsync.core.net.HttpPolicy` centralises what every HTTP backend must do rather than each inventing it:
`RetryPolicy` (bounded attempts, exponential backoff with a ceiling, jitter, `Retry-After` honoured, and a classifier
that decides which failures are retryable), and `ConcurrencyLimiter` for fan-out. Transport failures are retried; an
operation whose acknowledgement was lost is retried only where repetition is harmless — a move that may already have
happened is reported instead of being re-run into a "not found".

The app builds one `HttpClient` (OkHttp, via Ktor) with `followRedirects = false` so a server cannot redirect a request
elsewhere, `expectSuccess = false`, and explicit connect (30 s), socket (120 s) and request (30 min, for large uploads)
timeouts.

## 10. Supply chain

- **Gradle wrapper** pinned with `distributionSha256Sum`; `validateDistributionUrl` alone only checks the URL, so the
  sum moves together with `distributionUrl`.
- **GitHub Actions** pinned to commit SHAs with the readable version in a trailing comment.
- **Dependabot** proposes updates weekly for Gradle, Cargo and Actions. Majors that change behaviour are held back and
  need a reviewed migration: AGP 10, Gradle 10, Ktor 4, Compose 2, androidx.lifecycle 3, and `cryptofs` 2.10+ (which
  needs a newer test runtime than the Java 21 toolchain provides).
- **Rust dependencies** are gated by `cargo deny` in CI: advisories, licences, bans and sources. `Cargo.lock` is
  committed.
- **Licences**: wattsync is AGPL-3.0; every bundled third-party component (notably the MEGA SDK) keeps its own licence
  and its notices are in [NOTICE](NOTICE).
- The toolchain pins are Kotlin 2.5.0, AGP 9.5.3, Gradle 9.9.4, `compileSdk` 37.1 with `targetSdk` 37, and `minSdk` 28
  (the floor `libmega.so` is compiled for), with Java 17 bytecode from a JDK 21 toolchain.

## 11. Build and CI

Two workflows, both on `ubuntu-latest`, both read-only on repository contents:

**`crypto-core`** — `cargo fmt --check`, `cargo clippy --all-features --all-targets -D warnings`, `cargo check
--all-features` (which compiles both binding features), `cargo test --all-features`, and `cargo deny`.

**`core`** — installs JDK 21, the Android SDK/NDK, `cargo-ndk`, the MEGA SDK toolchain (CMake 3.28, NDK r27b, vcpkg,
cached) and runs `:core:jvmTest :androidApp:testDebugUnitTest :androidApp:lintDebug :androidApp:assembleDebug`. It then
**inspects the packaged APK** and fails when: any of the four `libwattsync_crypto.so` ABIs is missing; `libmega.so` is
missing for `arm64-v8a` or `x86_64`; a Proton native library is packaged again; `minSdkVersion` is not 28; or the dex
does not contain `com/jcraft/jsch/JSch` and `core`'s Android classes. That last check exists because a dependency that is
only on the compile classpath fails here rather than on a user's device.

`-PskipNativeCrypto=true` produces an explicitly crypto-less build. `verifyMegaSdk` fails the build when the MEGA library
or the SWIG bindings are absent, so "the app silently lost MEGA support" is not a state CI can reach.

There is no CodeQL workflow in the tree at the moment; GitHub issue #26 tracks restoring it, blocked on a CodeQL release
that accepts Kotlin 2.5.

## 12. Testing strategy

| Suite | What it proves |
| --- | --- |
| `crypto-core` unit tests + `tests/primitives.rs` | Every primitive against published vectors: RFC 5297 SIV, vault format 8, filen v3, Proton keys/SRP/blocks/manifests |
| `BackendConformance` (`commonTest`) | The whole `Backend` SPI against each backend, including a **denied** path that must throw something other than `NotFoundException` |
| `VerifyEngineTest` (`:core:jvmTest`) | Each depth against a damaged, truncated, missing, unrecorded and unreadable file; that a pass issues no write, move or delete; that a failed listing fails the pass; that a budget stops between files and inside one; that a witness answers with no content read |
| `VerifyChunkedTest`, `VerifyResumeTest` (`:core:jvmTest`) | That a `FULL` pass over 20 MiB with a 6 MiB budget stops at a chunk boundary and the next one reads only the chunks after it — asserted by the ranges the backend was asked for, not by a timing; that a changed file fails at the first chunk that differs and the row names it; that a record without chunk digests, and a backend without range reads, are checked whole and say so; that a manifest written before the columns decodes with them absent and a record written now round-trips them |
| `ChunkDigestsCostTest` (`:core:jvmTest`) | What a digest per chunk costs over 64 MiB: 1.9× the digest CPU of the whole-file pass, printed on every run |
| `DigestRecordsTest`, `TransferRobustnessTest` (`:core:jvmTest`) | That a record rewritten without reading the file keeps the evidence it had and never states a chunk size without digests or a blank slice as a digest; that a copy stops within one buffer when cancelled, reports its own failure rather than the cleanup's, and hashes nothing for a witness it cannot compare |
| `SmbWriteTest` (`:core:jvmTest`) | That a share accepting a buffer in part still receives all of it, and that one which accepts nothing is a failure rather than a short file |
| `HeapCeilingTest` (`:core:heapCeilingTest`) | 2 GiB copied and fully checked in a 256 MiB heap, and a `VERSIONED` run keeping a version of a file larger than the heap |
| `:core:jvmTest` | Engines and their decision matrices, deletion safety, log and state robustness, vault interop both directions, and integration against real servers: a loopback MINA SSHD instance, an encrypted in-memory filen server, a mock WebDAV server, a recorded Proton server, the MEGA in-memory gateway, the SMB adapter against an in-memory share, and the smbj transport itself against a loopback Samba share the job starts on an unprivileged port — `WATTSYNC_SMB_TEST_REQUIRED` makes a missing server a failure there, so the transport cannot pass by skipping |
| `:androidApp:testDebugUnitTest` | Pure-Kotlin app logic: settings parsing, formatting, preset mapping, endpoint/port/interval validation, change-feed lookup, run-progress counting, the counts a transfer and a check each report, the status phrase a check gets, editor round-tripping, stored-pair serialization, Android backend coverage, the scheduled check's plan and its four outcomes |
| `:androidApp:compileDebugAndroidTestKotlin` | The instrumentation tests compile. They drive the add-pair flow on a device and are not run in CI |
| `:androidApp:lintDebug` | Android lint, including the sources of the modules the app depends on |

The gap is stated rather than implied: the only on-device test is the add-pair flow, which compiles in CI and runs
nowhere, no live filen or MEGA or Proton account is used in CI, and the MEGA and Proton adapters have only ever run
against recordings and in-memory gateways.

## 13. Known limitations

These are documented behaviours, not unknown defects.

**Compatibility and scope**

- Only Cryptomator `SIV_GCM` vaults; legacy `SIV_CTRMAC` is refused. Legacy filen formats (auth v1, metadata v1, file
  encryption v1/v1.5) are refused.
- Two clients on one vault is supported but not arbitrated: the same file written on both sides is last-writer-wins, and
  the format carries no version to detect it with — a content key and header nonce are random per write. A write is
  guarded by re-reading the target immediately before it replaces anything, which narrows the window and cannot close
  it. A passphrase changed somewhere else (Cryptomator rewrites `masterkey.cryptomator`) leaves the stored copy stale,
  which is reported as such rather than as a wrong passphrase.
- `d/` directories that nothing points at — from a lost directory-creation race, or a delete racing a write into the
  deleted tree — are reported in the debug log and left in place. Nothing sweeps them: a directory can be unreachable
  for a moment while another client is still writing it.
- SFTP's sink stages into a local scratch file and uploads it through a remote temporary that is renamed over the target
  on `close`, so an SFTP write needs free local space the size of the file and a remote rename; its stream safety rests on
  one request at a time on one channel, which is what the session mutex gives it.
- A file is streamed where the transport allows it, and held whole where it does not. The two passes a backup makes are
  separate decisions: the digest pass always streams when the side it reads can (`Backend.streaming`), and the copy
  streams only when *both* ends can — so a local-to-local copy never buffers.
  `BackendCoverageRegistry` names which backend streams and which does not, and what it streams over. Local storage,
  SAF, WebDAV, SFTP, SMB, filen, Proton Drive, MEGA and the vault stream in both directions; SFTP's sink stages into a local scratch file
  because JSch's `put` pulls from a stream rather than accepting a pushed one, SMB reads and writes one handle at an
  offset under the share's mutex, filen's unit is the 1 MiB chunk it already transfers, and Proton Drive's is the 4 MiB
  block it already encrypts and fetches, MEGA's is a disk passthrough — the SDK stages through a temporary file, so the
  bytes are on disk rather than on the heap, and what a MEGA transfer needs is free temporary space the size of the file
  — and the vault's is its own 32 KiB chunk.
- A backup skips a file whose size and modification time still match the ones recorded beside its last successful
  upload, without reading it. That is the incremental trade `rsync` makes by default, and it is the one this app states
  rather than hides: a file rewritten in place to the same size with its modification time restored is not noticed by
  the pre-filter. Everything the pre-filter cannot answer falls back to the digest, and a check at `STRUCTURE` or deeper
  is the answer for anyone who needs the bytes compared. The skip says which of the two it was
  (`unchanged since the last upload`, or `the digest matched the last upload`) in the log's own row.
- A check never holds the file: `FULL` hashes it as it goes past, and keeps the head and tail slices in a ring rather
  than the content.
- Progress inside one file is reported only where the file is streamed: the pair detail names the file in flight with its
  size, and — when the run knows how far it has read — how much of it has moved, with the band showing that fraction
  instead of its sweep. A whole-file read has nothing to say between "started" and "finished", and says nothing.
- Symlinks are skipped.
- SMB shares are case-insensitive in practice: `A.txt` and `a.txt` are one file, and a rename that changes only the case
  reads as a delete plus a create. A name a Windows server cannot store — `\ / : * ? " < > |`, a trailing dot or space,
  `CON`, `PRN`, `AUX`, `NUL`, `COM1-9`, `LPT1-9`, a component past 255 characters — is refused with a message rather than
  written mangled. Windows servers still cap a path at 260 characters by default; the adapter enforces the protocol's
  limit, not that one, so a share without `longpath` reports it when the request arrives.
- SMB has no change feed: a run scans, and the registry says why. `CHANGE_NOTIFY` and SMB3 directory leases are live
  watches bound to a session, which a scheduled run does not have.
- An SMB overwrite is staged, not atomic: an interrupted run can leave a parked copy, which the next write repairs, but
  cannot lose the previous version. A file held open by another client fails with a sharing violation naming the path
  rather than waiting for it. Symlinks and reparse points are refused or skipped, never followed.
- The SMB transport is exercised in CI against a loopback Samba server, not against Windows. A Windows server's own
  behaviour — a path past 260 characters on a share without `longpath`, a junction rather than a symlink, a file held
  open by another program — is not covered by that fixture, and neither is a NAS's own choice of dialect; those are
  checked by hand against a real share.
- Runs are serialised per pair, not globally: two different pairs can run at the same time.

**Provider limits**

- SFTP and filen overwrites are staged rather than atomic at the protocol level: an interrupted run can leave a parked
  copy or unacknowledged remote chunks, but cannot lose the previous version. Nothing resumes an interrupted filen
  upload across runs.
- filen: a folder shared during a run is refused from the next run, because the share probe runs once per folder per run;
  2FA is manual only, so a scheduled run needs an account without interactive 2FA.
- MEGA: the change feed needs `fetchNodes` first, cannot report *what* changed, and is not offered to a pair rooted
  inside an in-share. Nothing has been verified against a real MEGA account.
- Proton Drive: a revision carrying a thumbnail, or uploaded by another member of a shared volume, is refused because the
  manifest cannot be verified for it; per-block detached signatures are deliberately not verified, since Proton's own
  client stopped trusting them and the revision manifest is the integrity root.

**The app surface**

- A run's live state lives in the process (`RunActivity`), not on disk: a scheduled run is visible — pill, band, counts,
  the file in flight — only while the app process is alive to see it. A run that starts and ends with the app closed
  leaves its run record and its log, which is what a reader finds afterwards.
- A manual run is not protected by a foreground service. It reports progress and can be stopped, but backgrounding the
  app during a long transfer leaves it killable by the system; the run then ends mid-file and the next run continues
  from what is on disk. Scheduled runs do not have this problem, because WorkManager owns them.
- A scheduled run is visible in the app while it runs — `Running` or `Checking`, with live counts — but the app does
  not offer to stop it: only `WorkManager` can cancel its own work, so the button says what is happening and is disabled
  rather than pretending it can.
- A successful scheduled run is silent on purpose. Only failures and runs that stop themselves notify; a notification
  every night is a notification people turn off, and the one that matters goes with it. A scheduled integrity check is
  the documented exception: a pass that found differences announces them, because the finding is a file that will not
  restore and nobody saw the run. A clean check stays silent.
- An integrity check has no schedule of its own. It runs inside the pair's schedule, under the pair's network and
  charging rules, so a pair that is not scheduled cannot check itself: the editor says so instead of offering a period
  that would never fire.
- `MANUAL` conflict resolution records the conflict and leaves both files alone. The app shows the count and the log,
  and does not offer a resolution screen, so choosing it means reading the log and fixing the file yourself.
- The deletion valve's description in the editor restates `DeletionSafety.requirePlausiblePlan` in the user's words.
  Changing the thresholds means changing `editor_allow_mass_deletion_help` with them; a test cannot compare prose with
  code, so that pair is kept true by review.

**Integrity checks**

- What each depth does *not* prove is stated where a user chooses it: `STRUCTURE` compares a size and a timestamp, which a
  corrupted file keeps; `SAMPLE` reads the ends, so damage in the middle passes; `WITNESS` compares a digest the provider
  itself reports, so a provider that alters the stored bytes *and* its own declared digest consistently cannot be caught
  by a client with no agent on it, and the record says whether the comparison was ever cross-checked against a digest
  this app computed. Only `FULL` proves the bytes on the target hash to what was sent; it hashes a file as it goes past,
  so what it costs is one 64 KiB buffer plus whatever the transport stages, which `§7` names per provider.
- A first `FULL` pass over paths the manifest has never seen *adopts* what it finds: the record says what the target holds
  now and `crossChecked = false`, because adopting is not the same as verifying.
- SFTP, SMB and local storage declare no witness, and filen, MEGA and Proton cannot read a partial file, so a pair on
  those backends offers the depths its sides can honour and the sheet shows the rest as unavailable with the reason.
  MEGA's witness is the account's CRC64 — a checksum that catches corruption and says nothing about tampering — and
  Proton's is the revision manifest, which is the uploader's own statement about the blocks. Neither is compared with a
  digest this app computed: `ownDigest` has no counterpart for `PROVIDER_MANIFEST`, so the record keeps
  `crossChecked = false` rather than claiming a cross-check that never happened. A check at `WITNESS` on those two
  providers proves the file still matches what the provider said when it was written, and no more.
- The check is per pair and per run: it takes the pair's lock, so a scheduled backup and a manual check never interleave,
  and nothing sweeps across pairs. A scheduled check that finds the pair busy reports success for that period and tries
  again at the next one, rather than queueing behind an unknown-length transfer.

**Observability**

- The optional debug log is off by default. It records file paths, server host names and error messages — never
  credentials — stays in app-private storage unless shared, and rotates at 4 MB with three files kept.

## 14. Reporting a vulnerability

Report privately through GitHub's **Security → Report a vulnerability** on this repository. Do not open a public issue
and do not include real credentials or working exploits in any public channel. Please include the component, the commit,
the impact you expect and a minimal reproduction.

In scope: the Rust crypto core and its bindings, credential handling and Keystore use, transports (TLS validation, WebDAV
parsing, SFTP host-key pinning, provider clients), and any case where a run deletes, truncates or overwrites data it
should have kept. The limitations in §13 are known and documented; report them only if the impact is greater than
described.

There are no tagged releases. Only `main` is supported, and fixes land there without backporting.

## 15. The app surface

The Android app is a thin shell over `core`: it owns no sync logic, and everything it decides is either a choice
`core` models or a choice it must not make on the user's behalf. This section describes what the app *does*;
[DESIGN.md](DESIGN.md) describes how it looks and which interaction patterns it follows, and records in its §8 how far
the code has caught up with that target.

**Navigation.** Three destinations — `Sync`, `Activity`, `Settings` — and everything else is a full-screen push. A pair's
detail, its read-only file browser, the pair editor and each Settings subpage (`Presets`, `Debug log`, `About`) are
pushes with a back arrow. `Log` and `Activity` were two views of the same history, so the transfer log is now the `Files`
segment of `Activity`, and `Files` is one pair's contents rather than a peer of the pairs, so `Browse files` lives in that
pair's `⋯`. Add-pair is the `+` in Sync's top bar; there is no floating action button. Destination, open detail, open
files side and Settings subpage are all held in `rememberSaveable`, so rotation keeps them; the editor's *form* lives in
`AppViewModel.PairEditorState` for the same reason, because a half-filled form discarded by a rotation is a silent loss.
Back closes the innermost push, and inside the file browser it goes up one level before it closes the browser.

**Feedback.** Every result and failure is a `UiMessage` carrying a `UiText` — a resource id plus arguments, or the raw
string a backend produced. The view model therefore holds no English, and the snackbar resolves the same resources the
screens do. The single global status line that used to sit above every screen is gone: a message is shown once, can be
dismissed, and can carry one action (`OPEN_LOG`, `OPEN_DEBUG_LOG`, `OPEN_PAIRS`), which selects the `Files` segment,
opens the `Debug log` subpage, or returns to Sync respectively.

**Run lifecycle.** A manual run is a `Job` the user can stop. Progress is counted from the transfer log as the run
writes it — copies, deletions, failures, conflicts and the path in flight — because a run discovers its work as it goes
and has no honest total to divide by before it starts. A check counts its own two numbers instead, files examined and
files that differ, and the run's kind travels with the counters (`RunProgress.mode`), so a pass never reports a copy
count it did not make and its band advances as files are settled. The counts, the run and the file in flight live in
`RunActivity`, keyed by pair, which is what makes them say the same thing whether a screen or `WorkManager` started the
run; the path line names the file being read or written *before* it is read, with the size the listing already knew, so
a long copy on one large file does not look like a stall on the previous one. While that file is in flight and the run
knows how far it has read, the band shows that fraction rather than its sweep (`RunProgress.fileFraction`), so a single
large transfer is a determinate bar; the moment the file settles, the band goes back to the run's own progress. The `Files` segment of `Activity` grows as
the run writes: each appended entry is handed to the screens as it is persisted, so the list is not a timer's guess at
the log. Only one run is in progress at a time; the other pairs say so
rather than going quietly dead. A scheduled run's outcomes are reported by `SyncWorker`: a missing credential, a
deletion-guard refusal and a validation refusal stop the pair and notify immediately, because none of them is fixed by
retrying; anything else is retried five times and notified when the attempts are spent.

**Scheduled checks.** A pair that runs on a schedule can also check itself: the editor's `Advanced` section offers
`Check integrity: Never / Weekly / Monthly`, stored as `Schedule.verifyIntervalDays` and off by default. The check is a
second periodic request with its own unique work name, the pair's own network and charging constraints, and it is
cancelled with the pair. `VerifyWorker` runs it at the pair's stored `verifyDepth`, or at the depth the sheet would have
offered first, so a scheduled pass never runs at a depth the pair cannot honour. Its outcomes are the four that matter: a
pair that was busy reports success for that period, a missing credential or a validation refusal notifies once and stops,
a pass that found differences notifies once naming the pair and the count, a clean pass says nothing, and anything else
is retried five times. The check runs inside the schedule rather than beside it, and the editor says so when the
schedule is off, because an interval nothing fires on is a promise the app cannot keep.

**Pair lifecycle.** A pair can be created, edited, paused and removed. Editing keeps the pair's `id`, so its Keystore
secrets and sync state keep applying to it. Pausing keeps the schedule and the credentials and only stops
`WorkManager`, which is why resuming needs nothing re-entered. Removing clears the schedule, the secrets, the run
history, the transfer log, the sync state and the change cursors together, so no history is left behind with no screen
that could clear it — and it asks first, naming each of those.

**Notifications.** One channel, `runs`, created at startup; `POST_NOTIFICATIONS` is declared and requested when a
schedule is first turned on, not at launch. The same channel carries a finished check's finding, because it is the same
kind of message: something the app did while nobody was looking. Tapping a notification opens Sync with that pair's detail already
pushed, which is where the failure it is about can be read.

**Presentation.** Every enum the user sees is mapped to a phrase (`SyncMode`, `ConflictPolicy`, `DeletionPolicy`,
`RunStatus`, `TransferDirection`, `TransferResult`, `DebugLevel`), and a pair's status has its own value
(`StatusPhrase`) in which a check in progress is `Checking` rather than `Running`: the pill is where a person finds out
what the app is doing to their files, and a check reads them without writing anything. A finished check says what it
checked and how many files differ, in `Activity` as well as on the pair, from one function that knows the two kinds., times are rendered in the device's locale and zone
with a relative form for recent ones, and a local folder shows the display name `DocumentFile` reports rather than the
`content://` tree URI the storage layer stores. A pair's status is one of six phrases chosen in one place
(`pairStatusPhrase`), and its pill always carries the word: the dot and the tint are a second channel, never the only
one. A pair card is the state and nothing else — name and pill, where it syncs, when it last did — and its actions live
on the pair's own screen. `Activity` opens with one stat strip in which only the failure count carries colour, then
`Runs` and `Files` as two segments that keep their own scroll position; a log entry is one line, and its digests are mono
chips that appear when the row is expanded.

**Editor contract.** The form states what the engine will do, which is stricter than it used to be: the mass-deletion
switch describes the ≥5-and-a-quarter rule *and* the empties-the-side rule; the interval floor is reported as an error
instead of silently rewriting the value; `MANUAL` carries a warning that the app will not resolve it; a schedule on a
backend that asks for a one-time code is refused, because a scheduled run has nobody to answer; charge-only scheduling
is reachable; and each side names whether its backend has a change feed, read from `BackendCoverageRegistry`.

Those statements now live inside one collapsed `Advanced` section, together with the direction, the conflict and
deletion policies, the vault flags and the saved-credential switch, so the default view stays short. Two rules make the
form honest about what it knows: a label sits above its field, and nothing is invalid before the user has touched it —
errors appear when a field loses focus, never on open, one per field and in the danger tone. The sticky `Save` bar is
disabled until the form is valid and prints the first reason it is not, so a disabled button is never a mystery.

**Connection test and host keys.** An endpoint can be tested before saving: the app opens it, lists the root and closes
it, reporting the backend's own error on failure, and for a vault side it reports a wrong passphrase as such. SFTP's
mandatory host-key pinning is fetched through `SftpHostKeyProbe`, which connects as a throwaway user, captures the key
presented during key exchange and hashes it with the same `SftpConfig.fingerprintSha256` the pin checks use. The app
shows the value for comparison and says plainly that a key fetched over an untrusted network proves only what that
network showed.

**Files.** Read-only by design — browsing never writes, and never creates a vault — reached from a pair's `⋯` and
carrying a pair switcher for the case where the reader wants another one. It has breadcrumbs on `surface`, rows with a
type glyph, a debounced search that cancels its predecessor, a details sheet for files with their size and modified
time, an empty state that names the folder, and skeleton rows on the first load only. Closing a session is handed to a
process-lived scope rather than blocking the main thread.

**Text, semantics and icons.** Every user-facing string is in `res/values/strings.xml` with plurals, icons are vector
drawables with `contentDescription`, and checkbox and switch rows are `toggleable` so the label is the target and the
state is announced. Key controls carry `testTag`s, which the instrumentation test and any future accessibility test use.

**Theme and About.** The palette, the type scale, the three shapes and the one animation duration are the fixed tokens of
[DESIGN.md](DESIGN.md) §3, held in `androidApp/src/main/kotlin/wattsync/app/ui/Theme.kt`: light and dark schemes follow
the system setting, and dynamic colour is deliberately *off*, because the contrast pairs and the stepped band are the
identity and a wallpaper-sampled palette would falsify the ratios the document promises. `accentText`, `codeBg` and the
band are exposed as extension colours because Material 3 has no role for them. `ThemeContrastTest` asserts the ratios in
the JVM suite, so a token edited into an unreadable pair fails a test rather than shipping. Settings is a list of rows,
and About is its own screen: the band under the app name, then the version, the licence and the third-party notices, read
from the `NOTICE` file the build copies into assets, so there is one copy of what the licences require and it cannot
drift. A build whose notices are missing says so in a warning banner rather than inside the legal text.
