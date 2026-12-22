package wattsync.core.proton.drive

import wattsync.core.proton.ProtonExtendedAttributes
import wattsync.core.proton.ProtonKeyring

/**
 * A revision's blocks, fetched and checked, and where that pipeline stops.
 *
 * Proton splits a file into blocks of at most 4 MiB of *plaintext*, encrypts each one with the revision's content key,
 * and records two independent facts about the result: a SHA-256 of each block's ciphertext in the revision body, and the
 * plaintext block layout in the revision's XAttr, which only the file's own key can read. This class compares them, which
 * is the whole of what can be done before a block cipher exists here: a block that arrived cut short, a digest that does
 * not match, and a file whose declared sizes do not add up are each refused rather than handed on to be decrypted into
 * garbage. Decryption itself is #114's block crypto, whose nonce and associated-data layout appears in no client this tree
 * could read, so what comes back is verified *ciphertext* and the caller is expected to know that.
 *
 * Two rules about the numbers, both taken from Proton's own clients rather than from arithmetic that looks tidy:
 * `Revision.Size` and the XAttr's `BlockSizes` are **plaintext** sizes (`go-proton-api`'s `RevisionMetadata.Size`, and
 * the `RevisionAttrs` an upload declares), so a ciphertext block's length is *not* its `BlockSizes` entry and is never
 * compared with it. The encrypted length lives in the link's own `Size`, which this class does not fetch. What can be
 * compared is the file with itself: the block sizes must sum to the size the file declares, and the revision must have
 * exactly as many blocks as the XAttr describes.
 */
class ProtonDriveContent(
    private val transport: ProtonDriveTransport,
    private val keyring: ProtonKeyring,
) {

    /**
     * One revision's blocks, verified, in index order.
     *
     * [expected] is the revision's decrypted XAttr — the only description of the file that Proton could not have written
     * on the service's behalf. Every block is checked against the digest the *revision* declares and the layout is
     * checked against the XAttr, so the two have to agree before anything is handed back.
     */
    suspend fun read(
        shareId: String,
        fileLinkId: String,
        revisionId: String,
        expected: ProtonExtendedAttributes,
    ): ProtonEncryptedContent {
        val revision = transport.revision(shareId, fileLinkId, revisionId)
        val blocks = revision.blocks.sortedBy { it.index }
        requireLayout(blocks.map { it.index }, expected)

        val pieces = blocks.map { block ->
            val bytes = transport.block(block)
            if (!keyring.verifyBlock(block.hash, bytes)) {
                throw ProtonDriveError.CorruptBlock(
                    block.index,
                    "block ${block.index} of $revisionId does not hash to the digest its revision declares: " +
                        "${bytes.size} bytes arrived and they are not what Proton sent",
                )
            }
            bytes
        }
        return ProtonEncryptedContent(pieces, expected)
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
 * One revision's verified ciphertext, block by block.
 *
 * The blocks are kept apart rather than as one array because a decryptor needs their boundaries as they *arrived*: Proton
 * quantifies a block's plaintext in the XAttr, not its ciphertext, so the only place the encrypted offsets exist is here.
 */
class ProtonEncryptedContent internal constructor(
    val blocks: List<ByteArray>,
    expected: ProtonExtendedAttributes,
) {
    /** What the file says its plaintext blocks will be, in order, from the decrypted XAttr. */
    val blockSizes: List<Long> = expected.blockSizes

    /** The plaintext size the file declares. */
    val sizeBytes: Long = expected.sizeBytes

    /** The verified ciphertext, block after block, which is not a file until #114 decrypts it. */
    val encrypted: ByteArray = ByteArray(blocks.sumOf { it.size }).also { joined ->
        var at = 0
        for (block in blocks) {
            block.copyInto(joined, at)
            at += block.size
        }
    }
}
