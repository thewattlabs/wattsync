package wattsync.core.proton.drive

import wattsync.core.proton.ProtonContentCipher
import wattsync.core.proton.ProtonContentKey
import wattsync.core.proton.ProtonExtendedAttributes
import wattsync.core.proton.ProtonKeyring

/**
 * A revision's blocks, fetched, checked and decrypted.
 *
 * Proton splits a file into blocks of at most 4 MiB of *plaintext*, encrypts each one as an OpenPGP message under the
 * revision's content key, and records two independent facts about the result: a SHA-256 of each block's ciphertext in
 * the revision body, and the plaintext block layout in the revision's XAttr, which only the file's own key can read.
 * This class checks both and then decrypts, so a block that arrived cut short, a digest that does not match, a file
 * whose declared sizes do not add up, and a block that does not decrypt with the content key it was named with are each
 * refused rather than handed on as a file.
 *
 * Two rules about the numbers, both taken from Proton's own clients rather than from arithmetic that looks tidy:
 * `Revision.Size` and the XAttr's `BlockSizes` are **plaintext** sizes (`go-proton-api`'s `RevisionMetadata.Size`, and
 * the `RevisionAttrs` an upload declares), so a ciphertext block's length is *not* its `BlockSizes` entry and is never
 * compared with it. The encrypted length lives in the link's own `Size`, which this class does not fetch. What can be
 * compared is the file with itself: the block sizes must sum to the size the file declares, the revision must have
 * exactly as many blocks as the XAttr describes, and the plaintext that comes back must be the size it promised.
 *
 * What is not checked here is the revision's manifest signature — the signature over the concatenated block digests that
 * says who uploaded the file — because it needs the signer key and this class is handed blocks rather than a connection.
 * [DriveProtonDriveGateway] verifies it before it asks for a single block, so the digests this class checks each block
 * against are the ones a verified manifest pinned; a caller that uses this class directly is responsible for that check,
 * and the class it belongs to is where the signer lives.
 */
class ProtonDriveContent(
    private val transport: ProtonDriveTransport,
    private val keyring: ProtonKeyring,
    private val cipher: ProtonContentCipher,
) {

    /**
     * One revision's file, verified and decrypted, in block order.
     *
     * [contentKey] is the revision's own session key, unwrapped from the content-key packet with the node key; [expected]
     * is the revision's decrypted XAttr — the only description of the file that Proton could not have written on the
     * service's behalf. Every block is checked against the digest the *revision* declares, the layout is checked against
     * the XAttr, and only then is each block decrypted, so nothing is decrypted before it is known to be the block
     * Proton named.
     */
    suspend fun read(
        shareId: String,
        fileLinkId: String,
        revisionId: String,
        contentKey: ProtonContentKey,
        expected: ProtonExtendedAttributes,
    ): ProtonDecryptedContent =
        read(transport.revision(shareId, fileLinkId, revisionId), contentKey, expected)

    /**
     * The same read, over a revision the caller already fetched.
     *
     * A download has to look at the revision twice — once for its XAttr, which only the file's own key can read, and once
     * for its blocks — so the caller that fetched it hands it over rather than making this class ask again for a body it
     * was just given.
     */
    suspend fun read(
        revision: ProtonRevisionDto,
        contentKey: ProtonContentKey,
        expected: ProtonExtendedAttributes,
    ): ProtonDecryptedContent {
        val blocks = revision.blocks.sortedBy { it.index }
        requireLayout(blocks.map { it.index }, expected)

        val pieces = blocks.map { block ->
            val bytes = transport.block(block)
            if (!keyring.verifyBlock(block.hash, bytes)) {
                throw ProtonDriveError.CorruptBlock(
                    block.index,
                    "block ${block.index} of ${revision.revisionId} does not hash to the digest its revision declares: " +
                        "${bytes.size} bytes arrived and they are not what Proton sent",
                )
            }
            cipher.decryptBlock(contentKey, bytes)
        }

        val total = pieces.sumOf { it.size }
        if (total.toLong() != expected.sizeBytes) {
            throw ProtonDriveError.Malformed(
                "the revision decrypted to $total bytes and its XAttr declares ${expected.sizeBytes}",
            )
        }
        return ProtonDecryptedContent(pieces, expected)
    }

    /**
     * Whether the revision can describe the file the XAttr describes.
     *
     * Checked before a single block is fetched, because a file whose own numbers disagree will not be fixed by
     * downloading it: an empty or truncated answer would look like a shorter file rather than like a refusal.
     */
    private fun requireLayout(indices: List<Int>, expected: ProtonExtendedAttributes) {
        val declared = expected.blockSizes
        if (indices != indices.indices.toList()) {
            throw ProtonDriveError.Malformed(
                "the revision's blocks are not numbered 0..${indices.size - 1}: $indices",
            )
        }
        if (indices.size != declared.size) {
            throw ProtonDriveError.Malformed(
                "the file declares ${declared.size} blocks and the revision carries ${indices.size}",
            )
        }
        val total = declared.sum()
        if (total != expected.sizeBytes) {
            throw ProtonDriveError.Malformed(
                "the file declares ${expected.sizeBytes} bytes but its blocks add up to $total",
            )
        }
    }
}

/**
 * One revision's decrypted file, block by block.
 *
 * The blocks are kept apart as well as joined: Proton quantifies a block's *plaintext* in the XAttr, so a caller that
 * wants to write the file out in the same shape — an upload, or a byte-range fetch — needs the boundaries that arrived
 * rather than only the concatenation.
 */
class ProtonDecryptedContent internal constructor(
    val blocks: List<ByteArray>,
    expected: ProtonExtendedAttributes,
) {
    /** What the file says its plaintext blocks are, in order, from the decrypted XAttr. */
    val blockSizes: List<Long> = expected.blockSizes

    /** The plaintext size the file declares, which [plaintext] is checked against. */
    val sizeBytes: Long = expected.sizeBytes

    /** The file itself, block after block. */
    val plaintext: ByteArray = ByteArray(blocks.sumOf { it.size }).also { joined ->
        var at = 0
        for (block in blocks) {
            block.copyInto(joined, at)
            at += block.size
        }
    }
}
