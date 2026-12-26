package wattsync.core.spi

/**
 * What a provider says the content of a stored file is.
 *
 * The engines can ask what *changed* ([ChangeFeed]) and what a file's *metadata* is ([Backend.metadata]),
 * and until this existed there was no way to ask what the service believes it is holding. That is the
 * question an integrity check has to ask, and on the providers that answer it, it is answered for free:
 * filen writes a BLAKE3 of the plaintext into the file's own metadata and hands it back in every listing,
 * and MEGA's SDK keeps a CRC64 fingerprint per node.
 *
 * Three answers, and they are not interchangeable:
 *
 * - a digest, which [contentDerived] says is a function of the bytes (so comparing it can find damage) or
 *   only a token the server happens to keep (so comparing it finds a change, not a corruption);
 * - `null` from [digest] for one path, which means the provider has nothing for *that* file — not that the
 *   backend has no witness at all;
 * - no witness at all ([Backend.contentWitness] answering `null`), which is a recorded decision in
 *   `BackendCoverageRegistry`, not an omission.
 *
 * A witness is evidence, never proof: a provider that alters the bytes and its own declared digest
 * consistently cannot be caught by a client with no agent on that provider. `SPECS.md` §13 says so, and the
 * report says whether the comparison was ever checked against a digest this app computed itself.
 */
interface ContentWitness {

    /** The digest this provider declares, which is also what a recorded value has to be compared in. */
    val kind: ProviderDigestKind

    /**
     * Whether [kind] is derived from the bytes.
     *
     * WebDAV's `getetag` is the case this exists for: Apache answers an MD5 of the body, other servers
     * answer an inode-mtime-size token, and a report that called both "content" would be lying half the
     * time.
     */
    val contentDerived: Boolean

    /**
     * The digest the provider declares for [entry], or `null` when it has none for that path.
     *
     * Takes the listing's own entry because that is where a listing-backed witness already carries the
     * answer: filen and WebDAV need no request at all. A backend whose digest only arrives with a metadata
     * call overrides this.
     *
     * The answer carries its own kind because one provider may answer more than one: filen publishes a BLAKE3
     * and a SHA-512 per file, and a record has to be compared in the kind it was written in. [kind] is what the
     * witness answers when it has a choice, which is also what the app uses to decide whether a depth is
     * available at all.
     */
    suspend fun digest(entry: FileEntry): ProviderDigest? =
        entry.etag?.takeIf { it.isNotBlank() }?.let { ProviderDigest(kind, it) }
}

/** One digest a provider declares, with the kind it is to be read in. */
data class ProviderDigest(
    val kind: ProviderDigestKind,
    val value: String,
)

/** The digest kinds a provider may declare, named as a record stores them. */
enum class ProviderDigestKind {
    BLAKE3,
    SHA512,
    SHA256,
    MD5,
    CRC64,

    /**
     * An opaque token the service keeps per file. Comparable to itself and to nothing else, and not
     * necessarily a function of the content — see [ContentWitness.contentDerived].
     */
    PROVIDER_ETAG,

    /**
     * A provider's own statement over the digest set of a file, which is Proton's case: a revision declares a digest
     * per block and signs the set. It is a function of the content, but it is not one of ours, so a record stores it
     * whole rather than pretending it can recompute it.
     */
    PROVIDER_MANIFEST,
}
