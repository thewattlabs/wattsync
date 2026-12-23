# Proton Drive: the checks that need a real account

`BackendType.PROTON_DRIVE` stays closed by the gate in #103, and part of that gate is this file: the list of
things a recorded server cannot answer, so that "verified" and "verified live" stay different words. Each check
below says what to do, what to look at, and what passing means.

Nothing in this tree constructs the Proton backend yet — the gate is what would let it, and it is not satisfied —
so this is a walk to take on the day it opens, not a script. The section at the end lists what cannot be checked
at all yet because it is not built.

## Before the walk

- Use a real account, and a folder made for this. The checks create, rename and delete files.
- Nothing from the walk belongs in a commit, a PR, an issue or a log: no password, no access or refresh token, no
  address key, no share or node key, no passphrase. `ProtonSessionSecrecyTest` and `ProtonSessionStoreTest` exist
  to keep that true in code, and they say nothing about a screenshot.
- Have Proton's own client open on the same account. Most checks are "does our answer agree with theirs", and the
  other client is the answer.
- Watch the requests. Either client logs them, or a proxy in front of the app does; what matters is counting them,
  because two of the checks are about how *few* we make.

## The checks

**P1 — SRP login against production.** Sign in with a real password.
Pass: a session is issued, and the server proof is verified before any request is made with it. A server whose
proof does not match must be refused with `INVALID_SERVER_PROOF` rather than accepted. The modulus arrives inside
an OpenPGP clear-signed frame; a modulus that fails the group checks in `crypto-core/src/srp.rs` must be refused
with `INVALID_GROUP` even though it decodes.

**P2 — The second factor.** Sign in with an account that has 2FA.
Pass: the login is prompted for a code, the code is accepted, and the code is *not* kept anywhere — the next run
asks again. A wrong code is refused with `REJECTED` and one attempt, not a loop. Scheduled runs on such an account
cannot sign in, and should say so rather than fail silently at 03:00.

**P3 — Session renewal over a long session.** Leave the app open past the access token's life, then make a request.
Pass: one renewal, the request is replayed once, and the transfer continues. A renewal Proton refuses falls back to
one fresh login; when that fails too, the answer is `null`, the stored session is cleared, and the next run signs
in from scratch. Two concurrent transfers hitting the same expiry must mint one login and **one** renewal, not two —
Proton rotates a refresh token when it is used, so a second exchange with the same one can end the session
outright. `SrpProtonSessionSourceTest` measures both without a server; this is where they are measured with one.

**P4 — The key hierarchy against a real tree.** List a folder that Proton's own client shows as containing nested
folders and files, some with non-ASCII names.
Pass: the names match the other client exactly, including extensions, and every level unlocks — account key,
address key, share key, link key, node key. An undecryptable name must surface as an error naming the node, never
as a file silently missing from the listing: a skipped node is a deletion waiting to happen on the other side.

**P5 — Paging at real sizes.** List a folder with more children than one page holds. `ProtonDriveTransport` asks
for 100 links a page (`DEFAULT_PAGE_SIZE`), which is a size we chose, not one Proton documents; this check is where
a page size the service dislikes shows up.
Pass: every child appears once, in page order, and the walk stops at the first page that is not full. A tree that
changed during the walk can repeat a link across two pages; it must still appear once.

**P6 — Drive events.** Bootstrap a pair, run once, change something in the other client, run again.
Pass: the first run scans and keeps the cursor `latest` named; the second run makes **no listing request at all**
and applies exactly the changes the other client made — a create as `Created`, a rename as `Moved` with both ends,
an edit as `Updated`, a delete as `Deleted`. A cursor Proton has aged out must arrive as `CursorInvalid`, which
turns into one reconciliation scan and a fresh cursor, never into "nothing changed".

**P7 — Rate limits.** Run a pair with many small files.
Pass: we stay off the limiter in ordinary use — the concurrency cap is what this check is really about. If a `429`
does arrive, the request waits the `Retry-After` Proton named rather than our backoff, and the run continues.
Repeated `429`s that exhaust the attempts must end as `RateLimited`, not as a silent gap in the sync.

**P8 — Identification and endpoints.** Make one request without `x-pm-appversion`, and one with a made-up value.
Pass: Proton answers `5001` (a required header is missing) for the first, and refuses the second. Every request the
shipped build makes goes to a documented host — no third-party proxy, no alternative endpoint — because that is
one of the operational rules the gate is about.

**P9 — The rule against polling.** Leave the app idle, then check what went out over the wire.
Pass: nothing at all while idle. Every Proton request must belong to a run a person or a schedule started. A
periodic request, a background traversal or a timer inside the feed is a gate failure even if it "works".

**P10 — One enumeration per run.** Count the requests of a single run over a tree of a few folders.
Pass: each folder is enumerated once per run and the tree is not walked again for each call. Drive's cost is the
recursive traversal, so more than one enumeration per folder per run is a finding even when the answers are right.

**P12 — A block fetch, its digest and its decryption.** Fetch a small file from production and compare it with what
another Proton client shows for the same file.
Pass: the SHA-256 of the bytes as they arrive is the `Hash` the revision declares, the block count matches the XAttr,
the sizes add up, and the decrypted bytes are the file the other client shows — including a file large enough to need
more than one block, and one uploaded by an older client (a v1 protected-data packet) and by the current one (v2/AEAD),
because both generations have to read the same way. A block that was tampered with on the way is the negative case: it
must be refused at the packet's own integrity check, not decrypted into something plausible.

**P11 — The announced crypto migration.** Proton has announced a crypto migration for end-2026/early-2027.
Pass, after it lands: a key or packet shape this client cannot read is a typed refusal that names it — never a
silent fallback, and never a file that decrypts to something that is not what the other client shows. Until then
the check is that an unexpected shape is *already* refused rather than guessed at, which
`something_that_is_not_an_armored_key_is_refused` and friends measure on fixtures.

**P13 — The manifest signature.** Download a file from production that another Proton client uploaded, and one that
carries a preview.
Pass: the revision's `ManifestSignature` verifies over the digests the revision declares, so a download establishes not
only that the bytes match their digests but who uploaded them; a revision whose signature does not verify, or that names
none at all, is refused before a byte is fetched; and a revision with a `Thumbnail` is refused rather than verified over
the data blocks alone, because Proton's current client covers the thumbnail's digest too and the v1 body this client
reads does not say where it sits. A file with a preview that downloads anyway would be the failure.

**P14 — A file wattsync wrote, opened by Proton's own client.** In the folder made for the walk, write a small file, a
file large enough to need more than one block (over 4 MiB) and an empty one; then write over the first file and read both
back.
Pass: the other client shows the same names, contents and real modification times, and the empty file is a file of zero
bytes rather than a truncated one. Writing over an existing file leaves **one** version of it, with the previous revision
still in its history rather than a second link at the same name, and a download of what was written verifies the manifest
this client signed. A file the other client refuses to open, a name that appears twice, or an earlier revision that no
longer opens is the failure. What this adds over `DriveProtonDriveGatewayTest` is only the service: the digests, the
manifest signature and the `XAttr` are measured there against the same code a download runs, so the open question a live
account answers is whether Proton accepts them.

**P15 — A move, and a removal that lands in the trash.** Move a file from the walk's folder into another folder and into
a name that already exists, then remove a file and a non-empty folder.
Pass: the other client finds the moved file at its new path with its content intact and no error about a key it cannot
open — which is what a name and passphrase re-encrypted to the wrong folder looks like from the outside — the file it
replaced is in the trash rather than beside it, and the removed file and folder are in the trash and restorable. A moved
file the other client cannot open, a duplicate name left behind, or a removal that deleted instead of trashing is the
failure. `DriveProtonDriveGatewayTest` measures the same three outcomes against the recorded server, including that the
re-encrypted passphrase opens the moved node through its *new* folder and no longer through the old one; what only a live
account can say is whether Proton accepts the request that carries them.

## What cannot be checked yet, because it is not built

- **A revision with a thumbnail.** A download verifies the revision's `ManifestSignature` before it fetches a byte, which
  makes the author of a file part of what a download establishes. The one shape it refuses rather than verifies is a
  revision whose `Thumbnail` is set: the current Drive SDK covers the thumbnail's digest in the manifest it verifies, and
  the v1 body this client reads reports that digest in a field of its own with nothing saying where it sits in the
  concatenation. A file with a preview is therefore refused (`ProtonDriveError.ManifestUnverified`) rather than checked
  against a guess. The endpoint that orders it is the fix, and it is #115's follow-up.
- **A file uploaded by somebody else on a shared volume.** The manifest is verified against the address key of the
  session, which is the key that signs everything this account uploads. Proton's own client falls back to the node key and
  otherwise resolves the `SignatureEmail` address's public keys; this client refuses instead, because the gateway has no
  resolver wired in yet (`/core/v4/keys?Email=` exists in the crate). Nothing is downloaded on the strength of it.
- **Real modification times in a listing.** `metadata`/`list` still answer no modification time, because the real one is
  in a revision's XAttr and reading it costs a revision request per file. A download reads it for the file it downloads.
- **Sharing.** Sending and receiving shares, invitations and share links are not implemented. Reading another
  address's public keys is (`/core/v4/keys?Email=`), and that is all.

Until the checks above are walked, Proton stays **experimental**: it is selectable — #103's gate opened once the
conformance run, the vectors, the compliance rules and the incremental feed were all in place — but every one of them is
verified against recorded servers only, so a user who selects it is the first to exercise a real account.

## What the recorded server already covers, so the walk does not repeat it

`MockProtonAuthServer` and `MockProtonDriveServer` serve recorded bodies over a loopback socket, and the tests
around them are the reason the checks above are only about what a fixture cannot say:

- `ProtonAuthClientTest`, `ProtonCoreClientTest`, `ProtonAccountKeysTest` and `ProtonAccountKeysJniTest` — the auth
  and core wire, including the answers Proton gives for a bad password, a bad server proof and a token signed over
  something else.
- `ProtonDriveTransportTest` — identity and session on every request, paging with a repeated link, a `429` waited
  out for the server's own two seconds, an expired session refused rather than retried, and the answer-to-kind
  translation.
- `ProtonDriveSourceTest`, `ProtonDriveFeedTest` — the tree decrypted from the fixtures, and the event log turned
  into `Change`s with a stale cursor thrown rather than answered empty.
- `DriveProtonDriveGatewayTest` — the whole stack at once (backend, resolver, index, source, transport, native
  keyring) with only the service faked: the read half end to end, and the write half measured by reading back what it
  sent — the name under the parent's key, the manifest over the digests the upload declared, the `XAttr` under the created
  node's key, the block opening with the content key the create advertised, and a moved node opening through the folder
  it moved into and not through the one it left. Plus the three shapes of manifest a download refuses (digests the
  signature does not cover, no signature at all, a revision with a thumbnail), a per-link trash refusal that records
  nothing, and the refusals that are left.
- `ProtonDriveGatewayConformanceTest` — the whole `Backend` contract over the gateway that will talk to the account,
  against the same server in its remembering mode: a write is a create (or a new revision), a block upload and a commit,
  and the read that follows is the download path end to end, so the three write rules and the read half are measured
  through `Backend` rather than only through the gateway's own calls. What it cannot drive is the change feed — the
  gateway records its own writes in the path index as it makes them, so an event about a node this run just changed has
  no path to land at — which is why those four cases are skipped there and measured in `ProtonDriveFeedTest` instead.
- `ProtonDriveIncrementalRunTest` — the sync run that decides from Drive's event log: a create, a new revision, a trash
  and a rename each propagate with no folder enumeration on the Proton side, a cursor too old to resume costs one
  reconciliation scan and is incremental again after it, and a page that cannot place an event is refused rather than
  acted on. What a live account would add is only whether Proton's own log reports those four the way the recorded and
  derived pages do.
- `MockProtonDriveServerTest` — the server itself: `x-pm-appversion` insisted on, a block served with the digest it
  declares, and the failure switches behaving.
- `crypto-core`'s tests and the vectors under `crypto-core/tests/vectors/proton/` — every derivation against values
  Proton's own code produced.
