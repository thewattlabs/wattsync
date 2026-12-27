package wattsync.core.hash

/**
 * The digests this app computes over file content.
 *
 * SHA-256 is the one the transfer log and the sync baseline have always used, and it stays the digest a
 * manifest records for every file. The other two exist because a provider states its own digest and a
 * comparison is only a comparison when both sides are computed the same way: filen publishes a BLAKE3 and
 * a SHA-512 of the plaintext (`FilenBackend` writes both into the file's metadata), so a record that wants
 * to check what the provider says must be able to compute the same two.
 *
 * An implementation answers all three, because a caller that has to branch on which hasher it holds would
 * get the branch wrong at exactly the moment a mismatch matters. BLAKE3 has no JDK equivalent and is not
 * implemented twice: it goes to `crypto-core`, which already computes it for filen.
 */
interface Hasher {

    fun sha256Hex(data: ByteArray): String

    fun sha512Hex(data: ByteArray): String

    fun blake3Hex(data: ByteArray): String

    /**
     * The same digests, computed over a file that arrives a buffer at a time.
     *
     * It exists because a streamed copy never holds the file: the engines feed each buffer to [DigestSink.update] and
     * ask for the answer once. It is a function rather than a property because BLAKE3's state lives in `crypto-core`
     * behind a handle, which is created here and closed by [DigestSink.finishHex], so a sink that is dropped without
     * finishing is a leak the JVM test for open handles catches.
     */
    fun incremental(kind: DigestKind): DigestSink
}

/** The three digests this app computes, named for the sink that computes one of them. */
enum class DigestKind {
    SHA256,
    SHA512,
    BLAKE3,
}

/**
 * One digest, fed as the file arrives.
 *
 * [update] takes a range so a caller can hand over a partially filled buffer — which is what a stream read produces —
 * without copying it first. [finishHex] closes whatever the sink holds and answers once; it is safe to call twice only
 * because the answer is cached, and a sink may not be updated afterwards.
 */
interface DigestSink {

    fun update(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size)

    fun finishHex(): String
}
