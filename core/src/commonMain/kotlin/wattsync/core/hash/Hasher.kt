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
}
